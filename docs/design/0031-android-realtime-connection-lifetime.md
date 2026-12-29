# 0031 — Android: the realtime socket follows the app's foreground, reconnects forever with backoff, resends `join` until the server answers, and survives a quick room switch

**Status**: Accepted (2026-12-10). Builds on [0028](0028-android-realtime-manager.md), which left the
`WhileSubscribed` grace period and reconnect handling to B3. The message-list side of B3 (catching up after gaps) is
in [0032](0032-android-room-message-catch-up.md).

## Context

After B2 the `@Singleton` realtime manager (0028) opened the socket while a room screen subscribed and closed it when
the last one left. Everything else was missing:

- **Background.** The room screen's ViewModel collects with `SharingStarted.Lazily` (0030), so it keeps collecting in
  the background. The socket stayed open the whole time, which wastes battery and data. When the OS froze the app,
  the server's pong timeout dropped the connection, and the screen looked live while receiving nothing.
- **Failures.** A dropped socket or a server close ended the upstream silently. Nothing reconnected until every
  subscriber left and a room was entered again.
- **Dead connections.** There was no heartbeat, so a half-open TCP connection was not detected.
- **Lost frames.** The server dropped frames above 5 per second per connection without replying (since 2026-12-29 it
  closes the connection instead, [0044](0044-per-ip-limits-in-server-memory.md)). `join` failures (`join_unavailable`, `ws_room_not_found`,
  `ws_already_in_room`) left `requestedRoom` set, so the client believed it had joined. A dropped `leave` followed by
  a `join` produced `ws_already_in_room` forever.
- **Auth loop.** When `auth` was rejected, the client refreshed the token and sent `auth` again. If the server kept
  rejecting while `/refresh` kept succeeding, this looped without limit and rotated the refresh token every round.
- **Room switch.** With `WhileSubscribed()` and no grace period, leaving room A and entering room B a moment later
  closed the socket and opened a new one (TLS, upgrade, `auth`) instead of sending `leave` + `join`, the switch 0028
  was designed for.

Facts that shaped the decisions:

- **Foreground signal.** The official process lifecycle is `ProcessLifecycleOwner` (`lifecycle-process`). It reports
  `ON_STOP` about 0.7 s after the last activity stops, so rotation does not look like going to the background.
- **Heartbeat.** OkHttp's `pingInterval` sends WebSocket ping control frames and fails the socket when a pong does
  not arrive before the next ping. gorilla/websocket answers pings by default (v1.5.3 `conn.go:1158-1170`), and
  control frames are not counted by the server's 5-frames-per-second limit, which applies in `ReadLoop` to data
  frames only (`server/internal/ws/client.go`). The server pings every 25 s (`wsPingPeriod`).
- **Server `join`.** A failed `join` leaves the connection in no room. `join` while already in a room returns
  `ws_already_in_room`; `leave` while in no room returns `ws_not_in_room`. Neither `ws_room_not_found` nor the other
  errors carry the room name.
- **Web client.** It reconnects with equal jitter (1 s base, 30 s cap, never gives up), resets the backoff on
  `join_ok`, and resends `join` on the same connection after `JOIN_TIMEOUT_MS` = 5 s (`client/src/realtime/connection.ts`).

## Decision

| Concern | Rule |
|---|---|
| Foreground | `foregroundSource.isForeground.debounce { if (it) 0 else backgroundGraceMillis }.distinctUntilChanged().flatMapLatest { if (it) connection() else emptyFlow() }`. Going to the background closes the socket after 5 s (plus the 0.7 s `ON_STOP` delay); returning connects at once. `distinctUntilChanged` sits after `debounce`, so a short trip to the background does not reopen the socket. `AppForegroundSource` is a data-layer interface; the app module implements it with `ProcessLifecycleOwner`. |
| Room subscriptions in the background | Unchanged. The returning socket starts from an empty sent state, so it sends `auth` and `join` again, and the `join_ok` refetch (0032) fills the gap. |
| Reconnect | `connection()` = `oneSocket().retryWhen { … }`, never giving up while in the foreground. Waits come from `config.backoff(n)`: equal jitter, 1 s base, 32 s cap. The failure counter is local to each `connection()` call and resets on `join_ok`, not on socket open, because the server upgrades the socket before checking the connection limit. A server close frame is turned into an exception so it reconnects too. |
| Logout | `ReconnectAsGuest` reconnects at once, without backoff, and does not count as a failure. |
| Unexpected exceptions | Retried like any failure, never crash. Causes other than `IOException` and the server-close exception are logged with `Log.e`, so a bug is not retried silently. `retryWhen` first calls `ensureActive()`, so a logout that races with the last collector leaving does not open an extra socket. |
| Heartbeat | `pingInterval(25 s)` on the WebSocket's OkHttp client, matching the server's ping period. |
| Keeping the room in sync | `keepInSync`: `desiredState().distinctUntilChanged().collectLatest { while (true) { … } }`. Each round sends the frames missing between the desired state and what was sent (`auth` / `leave` / `join`). If no room is wanted, the round ends. Otherwise it waits until the server answers (`join_ok` for this room, or `ws_room_not_found`) or `joinTimeoutMillis` (5 s) passes. No answer: back off with `config.backoff(failTimes)`, set `requestedRoom` back to the room the server confirmed, and loop, so the next round resends `leave` and/or `join` from the real state. The counter is local to the round, so a new desired room starts from attempt 0. |
| `join` errors | `ws_room_not_found` stops the retries for that room. `join_unavailable` and `ws_already_in_room` are not special-cased: they wait for the timeout like no answer at all. |
| Roll back to the confirmed room, not `null` | `reconcile` only sends `leave` when `requestedRoom` is not `null`. If the server never received an earlier `leave`, rolling back to `null` would resend only `join` and get `ws_already_in_room` forever. Rolling back to the confirmed room sends `leave` first. |
| Auth refresh cap | At most one token refresh per connection until `auth_ok` arrives. A failed refresh (for example, offline) gives the quota back: the token is unchanged, so no new `auth` is sent and the loop cannot restart. |
| Room-switch grace | `shareIn(scope, SharingStarted.WhileSubscribed(config.roomSwitchGraceMillis), replay = 0)`, 5 s in production. Entering another room within 5 s of leaving one sends `leave` + `join` on the same socket. This is a separate value from `backgroundGraceMillis`: in the background the room screen still collects, so the subscriber count never reaches 0 and only the foreground gate closes the socket. |

## Alternatives considered

- **`WhileSubscribed(5_000)` in the room ViewModel** instead of the foreground gate. The list would be dropped after 5 s
  in the background and the screen would flash Loading on return. The ViewModel keeps `Lazily`; the data layer decides
  when the socket is open.
- **Hand-written `ActivityLifecycleCallbacks`** for the foreground signal. `ProcessLifecycleOwner` is the official
  source and already handles rotation with its 0.7 s delay.
- **Applying the background grace with a `delay` inside the `false` branch of `flatMapLatest`.** The new value cancels
  the previous inner flow first, so the socket would already be closed when the delay starts.
- **Counting failures with `retryWhen`'s own `attempt`.** It never resets and would count logouts.
- **Reconnecting the whole socket when a `join` fails** instead of resending on the same connection. Less code, but
  every retry would repeat the upgrade and `auth`, which hits the database on the server.
- **Handling each `join` error code separately, event-driven,** with two coroutines writing the sent state. One
  level-triggered rule (compare with what the server confirmed, then resend) covers dropped frames, timeouts and
  errors together.
- **A self-triggering `collectLatest` loop** that writes its own input to start the next round. The retry was hidden
  in a side effect, needed two guards, and did not reset the counter on a room switch. The explicit `while` reads in
  the order the rule is stated.
- **A fixed `delay` before checking whether the server answered.** It ignores an early `join_ok`; waiting with
  `withTimeoutOrNull { combine(confirmedRoom, rejectedRoom) { … }.first { it } }` leaves as soon as the answer arrives.
- **Keying the refresh quota by token, or sending the result back to the frame handler through a channel,** to keep a
  single writer for the flag. Keying by token removes the cap when the server keeps rejecting; the channel adds
  plumbing. An `AtomicBoolean` per connection is written by the frame handler and the refresh coroutine.
- **Crashing on unexpected exceptions.** A realtime bug would take down the whole app; logging and retrying keeps the
  rest usable.
- **No room-switch grace** (closing at once). Every quick switch pays a full reconnect.

## Consequences

- **Deliberate differences from the web client:** reconnect cap 32 s (web 30 s); `join_unavailable` waits for the 5 s
  timeout before backing off, where the web client backs off at once, so a Redis failure makes Android about 5 s
  slower.
- **A socket in no room.** After leaving a room the socket stays open up to 5 s. A logout or a socket failure during
  that grace opens a new socket that is in no room until the grace ends.
- **Late `ws_room_not_found`.** The error carries no room name. If it arrives after the client has asked for another
  room, it is attributed to that room, which then stops retrying until the next reconnect. Rare, accepted.
- **Viewer count.** If a `leave` is dropped and the next room is not found, the server still counts the connection in
  the old room. Very rare, accepted.
- **Background close timing.** Expected about 5.7 s after the Home key; one emulator run measured 7.8 s. Not
  investigated; check on a real device.
- **Server log noise.** A `join` on an already-open socket is answered in tens of milliseconds, so the room's first
  history `GET` is often cancelled by the `join_ok` refetch (0032). The server logs the cancelled request as ERROR and
  500. Recorded in the ROADMAP backlog: map client cancellation to 499.
- **Tests.** Real-socket tests with MockWebServer cover backoff (including the counter reset on `join_ok`), the
  foreground gate, `join` resend, rollback and `ws_room_not_found`, the refresh cap and its quota return, and the
  room-switch grace. Each was checked with mutations.
- **Emulator end-to-end against a local server:** a short trip to the background keeps the socket; a long one closes
  it and the app reconnects and rejoins on return; the app reconnects by itself after a server restart; leaving a
  room closes the socket after the grace; switching rooms or re-entering the same room within 5 s keeps the same
  socket, and live messages arrive.
