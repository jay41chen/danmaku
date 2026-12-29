# Danmaku

English · [繁體中文](README.zh-TW.md)

Real-time *danmaku* (bullet comments) for live rooms: messages typed by viewers fly across everyone's
screen in real time. A Go backend built to scale horizontally, a React web client and a native Android
client (Kotlin, Jetpack Compose).

**Live demo**: <https://jay41chen.github.io/danmaku/> (the backend is on a free tier that sleeps when idle, so the first visit can take 30–60 s to wake it).

**Android APK**: [latest release](https://github.com/jay41chen/danmaku/releases/latest) on GitHub Releases (Android 8.0+).

![Android (left) and web (right) in the same room: a message sent from each side appears in both lists and flies across both danmaku bands](docs/media/demo.gif)

**Shadow ban**: a banned user's messages are hidden from everyone else, but they still see their own, even after leaving and re-entering the room ([ADR 0039](docs/design/0039-history-get-optional-auth.md)).

![Android (left) is banned in the room and web (right) is another user: the Android message flies only on Android, is still there after re-entering the room, and never appears on the web side](docs/media/shadow-ban.gif)

I built this to learn backend engineering after years of mobile development (Kotlin / Flutter). The focus
is on the parts tutorials skip: what breaks when there is more than one server, when Redis stalls, when a
client is slow, or when old and new code run at the same time. The non-trivial decisions are written up in
[`docs/design/`](docs/design/README.md).

## Features

- **Rooms** with owners, addressed by an unguessable public id; soft delete; per-user room quota
- **Real-time broadcast** over WebSocket across multiple servers (Redis Pub/Sub, one channel per room)
- **Accounts**: register / login, JWT access tokens, rotating refresh tokens with theft detection
- Anonymous viewers can watch; logging in over the open WebSocket upgrades the connection
- **Recovery**: clients catch up on the latest messages after reconnecting; a server that stops receiving from Redis detects it and recovers by itself
- **Viewer count** per room across servers: several tabs count as one person; viewers on a dead server
  expire on their own. The home page lists the most-watched rooms first
- **Abuse protection**: rate limits per user, per IP and per username (login); timing-safe login against
  account enumeration; Unicode-aware input validation
- **Operability**: structured JSON logs with request IDs (also across WebSocket), Prometheus metrics
  and alerts, panic recovery, graceful shutdown, migrations applied on startup
- **Web client**: room list with the most-watched rooms, live messages with a flying danmaku layer,
  moderation for owners and moderators (ban, appoint moderators), a wake-up screen while the free host starts
- **Android client**: guest browsing, login with automatic token refresh, several signed-in accounts with switching, room list and room creation, a room
  page with history (scroll up for older messages), sending and live messages; the connection is open only in the foreground, reconnects
  with backoff and catches up on missed messages

## Design highlights

### Live delivery and Redis

| Problem | Decision | Write-up |
|---|---|---|
| With one global channel, every server received every room's traffic, so adding servers didn't help | One Redis channel per room; each server subscribes only to rooms its own viewers are in, with a 30 s debounce against 0↔1 flapping; `join_ok` waits for Redis to confirm the subscription so no message falls in the gap | [0001](docs/design/0001-per-room-pubsub.md) |
| When Redis stalled, every join/leave on the server froze for 5–15 s, and one timeout could reset the connection for all rooms | Reconciliation loop: events only mark rooms dirty in memory; one worker compares desired vs actual state and talks to Redis outside the lock | [0002](docs/design/0002-reconciliation-loop.md) |
| One slow phone could stall broadcasts to every room for 10 s | Per-connection outbox and writer goroutine; a full outbox disconnects that client, which then reconnects and catches up | [0003](docs/design/0003-slow-client-outbox.md) |
| A viewer count across servers has to dedupe people with several tabs and survive a server dying without cleaning up | One Redis sorted set per room with a member per connection; entries expire unless renewed, using Redis time; a single worker per server reconciles the Hub against what it last wrote, so an old snapshot can't overwrite a new one; failed writes favor a brief undercount over a 30 s ghost | [0010](docs/design/0010-room-presence.md) |
| A Pub/Sub connection can go half-open and silently stop delivering to every room on a server, while pings and HTTP keep working | Each server publishes a heartbeat to itself and expects it back on that connection; two misses rebuild the connection and tell clients to fetch again. Measured with a proxy that stops forwarding without closing: recovered in 35–44 s | [0011](docs/design/0011-message-delivery-recovery.md) |
| Sorting rooms by viewers needs the counts stored somewhere, and a room nobody watches any more must drop off without anyone noticing it went quiet | One Redis sorted set of counts, written after each count; a room stays on it only while its presence key exists, which disappears on its own both when the last viewer leaves and when the server holding the last viewers dies, so readers clean up lazily. Top N only: a cursor over numbers that keep changing would skip or repeat rooms | [0015](docs/design/0015-popular-rooms-ranking.md) |
| A client that stays connected but stops reading; on macOS, thousands of writes stuck in the kernel had crashed a server | A separate compose project for fault experiments, with stuck clients inside the Docker network. One stuck client is closed by the 75 s pong timeout. With 3,000, the first outbox kick came only after the kernel's TCP memory (shared with the test clients in the same VM) passed its high limit (timing only, not a measured cause), and all were closed within 44 s. The Linux server peaked at 22 threads (two single runs in Docker Desktop's VM) | [0017](docs/design/0017-stuck-clients-fault-env.md) |
| When Redis restarted, go-redis reconnected by itself and every message during the outage was lost without anyone being told (52 for a 10 s stop, 303 for 60 s) | Delivery is best-effort, since danmaku are reactions to the moment. A subscribe confirmation for an already-subscribed room now counts as a reconnect and triggers `resync`, and clients wait a random 0–2 s before fetching. A 60 s stop recovered the newest 99; a 10 s stop recovered all or all but the last 1–3, because publishing recovered up to about 0.6 s after subscribing (it varied across three single runs) | [0018](docs/design/0018-redis-restart-best-effort-resync.md) |
| When a server was killed, connects to its IP hung; nginx waited 60 s, longer than the client's 10 s, so it never noticed and kept routing there. Reconnects took up to 25.7 s, 35 POSTs failed, and one viewer's history fetch timed out and was never retried, losing 105 messages | nginx gives up on a connect after 2 s, sends the same request to the other server (safe even for POST, since nothing was sent) and stops using the dead one for 10 s; the client retries a failed history fetch up to 3 times. After the change (one run): reconnects in 0.6–0.9 s, all 18 missed messages recovered, all 600 POSTs succeeded | [0019](docs/design/0019-server-kill-fast-connect-failover.md) |
| Only one server loses Redis (packets dropped, no RST) while Redis itself is fine. Its HTTP looks healthy so traffic keeps coming, but the rate limiter hangs POSTs and its subscription is cut. Over 60 s, 128 POSTs ran until the client gave up; that server's viewers missed even the other server's messages and lost 1140 for good; the other server's viewers lost 13 messages that were never broadcast, and nothing told them | Context deadlines now reach Redis' socket; the rate limiter gets 200 ms per call and the presence worker 1 s, after which they give up (the limiter fails open). After the fix (one run): every POST got 201, the slowest in about 0.9 s; presence logs an error within 2.6 s instead of hanging for 55 s. The cost: the failure moved from posters to viewers, messages stored but never broadcast went from 13 to 154, and the other server's viewers miss them silently. Then deferred `resync`: a server whose publish failed remembers the room (a dirty flag in memory) and, on the next successful publish, sends one `resync` through Redis. Rerun: the other server's viewers now all get a `resync` about 1 s after recovery and recover 46 each; the rest is outside the latest-100 history window, accepted for best-effort danmaku. Last, why 55 s: go-redis retries every dial 5 times, so how long a call without a deadline hangs depends on the pool (measured 20 s to over 100 s). Our own client defaults (1 s read, 1 s dial, one dial per attempt) cap it at about 4 s, and the last request paths without a deadline got their own (`GET /rooms?sort=viewers`: 81 s → 0.5 s) | [0020](docs/design/0020-redis-blackhole-gray-failure.md) |
| After Redis recovers, every viewer re-fetches history at once, and each got 3 `resync`s (its server's reconnect plus a deferred one from each server), so about 2 fetches per viewer. On one laptop, 5,000 viewers slowed (GET p99 351 ms) and 10,000 timed out (6,195 GETs) | Measured before changing anything. The client now waits a fixed 2.5 s before its random 0–2 s delay, so the resyncs coalesce: exactly 1 fetch per viewer, GET p99 21 ms at 5,000 and no failures at 10,000. No cache or singleflight. The pgx pool was never sized (default 8); 16 beat both 8 and 32 (more concurrent queries on saturated CPU made every query slower), so the size is set per deployment in `DATABASE_URL`. Intermittent overloads were traced to the test laptop (4 fast cores), not GC, new connections or heat. Under overload the rate limiter fails open | [0021](docs/design/0021-resync-get-spike-and-pool-size.md) |
| `server.Shutdown` doesn't close hijacked WebSocket connections, so on every deploy clients saw an abnormal close (`1006`); sending `1001` and closing right away still left `wasClean = false` | After `Shutdown`, send every client `1001 Going Away` in parallel without closing, wait for each connection's handler to finish, and force-close whatever is left when the shutdown deadline hits; connections are counted before the upgrade so `Shutdown` guarantees none is missed. Then wait for the background worker to remove this server's viewers from Redis, otherwise each deploy counted guests twice for up to 30 s; if the process is killed instead, the entries expire | [0024](docs/design/0024-websocket-graceful-shutdown.md) |
| With Redis replies only 300 ms late, no broadcast arrived, although `PUBLISH` may take 500 ms: when the rate limit check gave up after 200 ms, go-redis closed the connection, and reconnecting used up the time | The caller still leaves at its own deadline, but the command finishes in the background, so the connection survives. At most 1 s, because after that go-redis sends the same command twice. Every message now arrives up to 450 ms | [0046](docs/design/0046-slow-redis-commands-finish-in-background.md) |

### Login, moderation and rate limits

| Problem | Decision | Write-up |
|---|---|---|
| "Revoke all sessions" after token theft could be bypassed on purpose | Per-user `valid_after` timestamp instead of listing token states; locks, TOCTOU and `clock_timestamp()` handled explicitly | [0004](docs/design/0004-refresh-token-revocation.md) |
| Zero-width, bidi-override and Zalgo text in messages and room names | PRECIS (RFC 8264) to reject invalid text without rewriting it; layout isolation on the client | [0006](docs/design/0006-input-validation.md) |
| Room owners couldn't stop a troll, and the old plan's site-wide, in-memory ban didn't fit per-room roles | Room-level shadow bans filtered at read time, so a mistaken ban is fully reversible; one `room_roles` row per person; hierarchy rules in one fail-closed pure function; checks ordered so a viewer can't probe users; no API response tells a banned user. Verified across two servers with real Redis and in a browser | [0012](docs/design/0012-room-moderation.md) |
| Limiter errors let every request through, so when the server is overloaded the rate limit switches itself off, and an attacker who floods cheap endpoints can then guess passwords freely; login and register run bcrypt, so letting them through adds more load | Each rule decides: login and register fail closed with 503 `auth_unavailable` and no `Retry-After` (the server doesn't know when it will recover); refresh and posting stay open, so signed-in users keep working through a Redis outage. A counter for every limiter error, allowed or not | [0022](docs/design/0022-auth-limiter-fails-closed.md) |
| A shadow-banned user who reloaded, switched devices or re-entered a room lost all their own past messages and noticed the ban at once: the history `GET` was public and didn't know who was asking | The `GET` takes an optional token: no header is a guest, a bad or expired token gets `401` (clients refresh and resend instead of silently falling back to the guest view). The viewer's own messages are never filtered, with the condition inside the `NOT EXISTS` subquery so it can't reach other rooms. Token responses are `private, no-store` and all responses carry `Vary: Authorization`, so a shared cache never serves one viewer's view to others (RFC 9111 §3.5). The web client refetches history when the identity confirmed by WS `auth_ok` differs from the last fetch, covering reloads where `/refresh` hadn't returned yet and logging in inside the room | [0039](docs/design/0039-history-get-optional-auth.md) |
| Per-IP limits on register, login and refresh could be avoided two ways: connect to a server directly and forge the IP header, or rotate real IPv6 addresses. The access log also did not show which IP the server used | A header is trusted only if the proxy overwrites it **and** nothing can bypass the proxy, so Compose publishes everything except nginx on `127.0.0.1` only. IPv6 is limited per /64; a shorter prefix would let one household lock out others. A middleware computes the IP once for both the limits and the access log, which keeps the full address | [0043](docs/design/0043-client-ip-trust-and-ipv6-prefix.md) |
| One client could take all 100 WebSocket slots of a server or flood any unlimited endpoint, and a full server just dropped the connection, which looks like a network failure (1006) | Each server counts per IP in its own memory: 10 WebSockets and a token bucket of 20 requests/s with bursts of 100. In memory, because the limits protect that process, and a Redis count of open connections would keep ghosts after a crash. Rejected sockets are upgraded first and then closed with `1013` (full) or `1008` (too many from this IP), because browsers hide the reason of a failed handshake. Clients wait for `Retry-After` plus jitter, and a token refresh that only ever got 429 no longer logs the user out | [0044](docs/design/0044-per-ip-limits-in-server-memory.md) |
| Registration only knew a small embedded list of common passwords, so `P@ssw0rd2024`, seen more than 21,000 times in leaked data, was accepted | Registration asks Have I Been Pwned, sending only the first 5 characters of the SHA-1 hash and comparing the rest locally. The lookup may take 1 second; if it fails, registration goes through with a WARN, the opposite of the register rate limit, because the embedded list still works and an attacker gains nothing by breaking the lookup | [0048](docs/design/0048-leaked-password-check-fails-open.md) |
| Anyone who knows a username could lock its owner out: 10 junk passwords use up the account's login quota for 15 minutes, for free | When the quota is used up, one solved Cloudflare Turnstile captcha buys exactly one more password attempt, at most 10 per 15 minutes, so the account keeps a hard cap. If Cloudflare does not answer, the old 429 stays. The Android app runs the check in a WebView with a page bundled in the app | [0049](docs/design/0049-captcha-buys-one-login-attempt.md) |

### Database and API

| Problem | Decision | Write-up |
|---|---|---|
| Adding a `NOT NULL` column would break the old version still running during deploy | Expand / contract across two deploys | [0005](docs/design/0005-expand-contract-migration.md) |
| Offset pagination repeats or skips rooms when the list changes, and gets slower the deeper you page | Keyset pagination on `(created_at, public_id)` with a partial index; fetch `limit+1` to detect the next page; an opaque page token that the server parses strictly (unknown fields, trailing data, version, id format → 400) | [0008](docs/design/0008-cursor-pagination.md) |
| A send can be stored and broadcast and then lose its response; OkHttp silently retries a sent POST on a connection reset, and after a timeout the user pressed send again, so messages were posted twice | The client sends an `Idempotency-Key` (UUID). The server keeps keys per `(user, key)` in a separate table written in the **same transaction** as the message (`ON CONFLICT DO NOTHING`; on conflict roll back and return the original, no broadcast), checks the key before rate limiting, and deletes keys after 24 hours. Android keeps unsent messages in a data-layer outbox that owns the key: failed ones stay in the list for resend (same key) or delete, delivery runs in the application scope so leaving the room does not cancel it, records are tied to the sending account, and the WS broadcast carries the key so the pending row is replaced exactly. The web composer reuses the key while the unsent text is unchanged | [0037](docs/design/0037-post-idempotency-key-and-android-outbox.md) |
| A plain `CREATE INDEX` blocks every write to the table while it builds, longer as `messages` grows, so danmaku would stall during a deploy; but `CONCURRENTLY` can't run in a transaction, and golang-migrate sends a whole file at once | Only tables that are large and written constantly (today `messages`) use `CONCURRENTLY`, one statement per migration file and no `IF NOT EXISTS` in the up file (only that rule needs its own test: a multi-statement file already fails the integration tests that run the migrations). Measured locally on 2M rows: the plain build made an `INSERT` wait 3.12 s, `CONCURRENTLY` didn't; two statements in one file run as an implicit transaction and fail. A failed build leaves an INVALID index and a dirty version: fix the cause, drop the index, set the version back (a record change, not the down file) and rerun | [0040](docs/design/0040-concurrent-index-migrations.md) |
| The history API returned only the newest 100 messages: a reconnecting client couldn't fetch the gap it missed, and nothing older was reachable | Message-id cursors: `?after=<id>` returns the 100 right after it, `?before=<id>` the 100 right before it, always oldest first and still a bare array (a `Has-More` header says whether there is another page, so clients don't depend on the page size). Not time: the time would come from the app server's clock while `created_at` comes from the database, and it would need a tiebreaker and a new index. The cursor must be a message in this room or the request gets `400`, so a cursor left over from the previous room fails loudly; production never deletes messages, so the check has no race. The existing `(room_id, id)` index is enough (measured on 2M rows). Accepted limit: id order isn't commit order, so `after` can miss a near-simultaneous post that commits later | [0041](docs/design/0041-history-id-cursor.md) |

### Architecture, testing and operations

| Problem | Decision | Write-up |
|---|---|---|
| Anyone could make Prometheus run out of memory by requesting random URLs | Metric labels are restricted to known values (route pattern, standard methods), with a test that runs requests through the real middleware chain | [0007](docs/design/0007-metrics-cardinality.md) |
| One 13-method store interface: every handler depended on methods it never called, test fakes compiled while missing methods, and handlers imported the Postgres package just for its errors | Each handler declares a small interface with only the methods it calls (Go interfaces are satisfied implicitly); domain errors live in a dependency-free `model`; Postgres and Redis code in separate packages, so only `main.go` knows the backends | [0009](docs/design/0009-consumer-side-interfaces.md) |
| Business rules were spread across handlers and the store; the HTTP and WebSocket paths each called the store directly for "room exists" / "who is this user", and a timing-protection test had to go through HTTP | One use case per domain with no HTTP, SQL or WebSocket format; handlers keep transport work (client IP, connection state, read-loop timeouts). Behavior preserved by unchanged handler assertions, characterization tests run on the old code first, and mutation testing | [0013](docs/design/0013-use-case-layer.md) |
| Chat systems often make writes asynchronous, at the cost of messages that are broadcast but never stored | Measured first: at 100 msg/s `POST` p99 was about 6 ms, writes stayed under 3 ms and did not slow down up to 2,500 viewers × 100 msg/s, and the CPU went to fan-out. Kept synchronous writes. At 5,000 × 100 the test Mac stalled first (the evidence points to kernel network memory running out), and one server crashed from stuck writes using up its threads | [0014](docs/design/0014-load-baseline-keep-sync-writes.md) |
| Tests ran only in a local hook, and integration tests skip when their database variables are missing, so a misconfigured CI would be green while testing nothing | CI with real Postgres and Redis; a missing test variable fails when `CI` is set and skips locally. The first run caught a test package that only passed because another package had migrated the local database first. The image went from 1.87 GB (toolchain, root) to 39.8 MB (static binary on distroless, non-root) | [0016](docs/design/0016-minimal-ci.md) |
| `recover` only works on the goroutine that panicked, so the HTTP middleware didn't cover the WebSocket write/ping loops or the server-wide workers, and one panic would drop every connection; a panic in the read loop also skipped its cleanup and left a ghost connection in the room | Per goroutine kind: always-needed cleanup is a `defer` and the panic goes on to the middleware (which no longer writes a 500 after a WebSocket upgrade); a per-connection loop closes just that connection; server-wide workers restart at once and the process exits on the 3rd panic in a minute, because a worker that quietly stops leaves a server that looks healthy but forwards nothing; the Redis consumer and the subscribe worker keep part of their state in the goroutine, so they exit on the first panic instead. A counter per worker | [0023](docs/design/0023-goroutine-panic-policy.md) |
| When a client gave up on a request (for example, Android cancelling the history GET while switching rooms), the server logged ERROR and recorded a 500, and the rate limiter counted the cancel as a Redis failure, so 5xx counts and limiter errors were inflated | A request counts as canceled by the client only when its context is done **and** the error wraps `context.Canceled` (either alone would hide a real error or blame the client for our own cancel). A shared handler helper then logs INFO and records 499, nginx's log-only "Client Closed Request"; everything else stays ERROR + 500. The rate limiter skips its error counter for such a cancel and returns it for every rule, so a canceled login is 499, not 503. Checked locally with a table lock and `curl --max-time 1`: INFO + 499, nothing inserted | [0042](docs/design/0042-client-canceled-requests-499.md) |
| Nothing could read the metrics in production (one public port, no private traffic), and with about 20 Redis commands in 5 minutes at night, a single slow one decides p99 | Each server pushes its metrics to Grafana Cloud every 60 s, once at startup and once more on shutdown. Alerts look at the share of commands that are slow (over 100 ms) or failing: more than 10% over 5 minutes, per server. In a local test they fired 48 s after Redis broke | [0047](docs/design/0047-push-metrics-and-ratio-alerts.md) |

### Android

| Problem | Decision | Write-up |
|---|---|---|
| On Android, several requests can hit an expired access token at once, and reusing a rotated refresh token logs the user out everywhere; OkHttp interceptors are synchronous while the token store is `suspend` | Two interceptors (proactive refresh within 60 s of expiry, one retry on 401) share a singleton with one Mutex that refreshes once and lets the rest reuse the new token; `/refresh` and `/logout` use a separate client with its own OkHttp `Dispatcher`, because a shared one let blocked calls take every per-host slot and `/refresh` never ran. Logout clears locally before calling the server. Login is a nested graph in the single NavHost and the stored session drives navigation, after an earlier version left the previous user's credentials in the login form | [0025](docs/design/0025-android-auth-refresh-and-session-navigation.md) |
| On Android, every API call was wrapped in a `safeApiCall(errorJson) { }` helper that ran outside Retrofit, so each class that called an API needed a `Json` just to parse error bodies, and forgetting the wrapper still compiled | A hand-written Retrofit `CallAdapter` lets APIs declare `suspend fun x(): ApiResult<T>`: every outcome (status codes, network errors, malformed JSON) becomes a `Failure` and is handed back as a successful response, because `await()` throws on anything else; only cancellation still throws. 204 maps to `Success(Unit)` only when the declared type is `Unit`, and an exception while mapping becomes a `Failure`, since Retrofit would otherwise swallow it and leave the call hanging | [0026](docs/design/0026-android-apiresult-call-adapter.md) |
| On Android, Navigation 2 kept the session rules in graph nesting: rotating on a room screen sent the user back to Home, and double-tapping the back arrow emptied the back stack and crashed | Navigation 3 with one back stack owned by the app; every change (tap, system back, session change from the background) is an event to a pure `reduce(stack, event)`, the only writer of the stack. Screens only get `onEvent`. `Back` never pops the last entry and a room opens only from Home, so double taps do nothing; a session change is an idempotent check that replaces the whole area, which clears the old screens' ViewModels | [0027](docs/design/0027-android-navigation3-and-nav-reducer.md) |
| On Android, the realtime connection must close when nobody needs it (including on logout) while keeping reconnect, `auth` and `resync` in one place; a custom Hilt `UserComponent` would need an `EntryPoints` bridge to reach ViewModels and would not exist for guests | One `@Singleton` realtime manager wraps the WebSocket in a cold `callbackFlow` and shares it with `shareIn(…, WhileSubscribed)`, so the socket is open only while a screen subscribes. It starts as a guest and follows the current token: `auth` when one appears or changes, reconnect as a guest when it disappears. An account switch is just a changed token (the server swaps the user on the same connection), so no custom Hilt component is needed | [0028](docs/design/0028-android-realtime-manager.md) |
| On Android, guests can read rooms, but the app had separate logged-out and logged-in areas and Home called `/me` itself, so a guest saw an error; later features (multi-account, sending messages) also need the current user | Every launch starts on Home; Login is a normal pushed page with a `redirectTo`, opened only by actions that need a login, and logout drops only the pages that need one. The current user lives in a `@Singleton` repository as a Flow derived from the session: `distinctUntilChanged` (token refresh re-emits), `flatMapLatest` (logout cancels an in-flight `/me`), `shareIn(Lazily, replay = 1)` (no refetch or flicker after the app returns from the background); retry re-triggers the pipeline only from `Failed` | [0029](docs/design/0029-android-guest-mode-and-current-user.md) |
| On Android, the room's message list has to merge history, the user's own sends, realtime messages, removal of a banned user's messages and refetches, without mixing rooms or revealing a shadow ban to the banned user | The list is a cold flow per collector (gone when the room is left), built by a pure reducer over events: history is a snapshot, sends and realtime messages are increments merged by id, `user_hidden` removes. Own sends stay local events (a banned user gets no echo). Frames are tagged by the room confirmed in `join_ok` / `leave_ok`; the client ignores `user_hidden` for its own id (a downgraded connection receives it). The viewer's id comes from a use case with `flatMapLatest`, not from one repository injecting another | [0030](docs/design/0030-android-room-message-pipeline.md) (ordering and refetch superseded by [0032](docs/design/0032-android-room-message-catch-up.md)) |
| On Android, the realtime socket stayed open in the background, ended silently on failure, could not notice a dead connection, assumed every `join` arrived (the server then silently dropped frames above 5 per second), could refresh tokens in an endless loop, and reconnected on every room switch | The socket is open only in the foreground (closed 5 s after the app goes to the background) and reconnects forever with equal-jitter backoff, reset on `join_ok`; OkHttp pings every 25 s. One level-triggered loop sends the missing `auth` / `leave` / `join`, waits up to 5 s for the server's answer, then backs off, rolls back to the room the server confirmed and resends. At most one token refresh per connection until `auth_ok`. The socket stays 5 s after leaving a room, so a quick switch is `leave` + `join` on the same socket | [0031](docs/design/0031-android-realtime-connection-lifetime.md) |
| On Android, keeping the message list correct depended on event order: a refetch held up later frames, the first fetch could undo a ban that arrived during it, `resync` was ignored, and a failed history fetch was never retried | The reducer remembers hidden users and buffers messages that arrive before the first list, so order no longer matters. Entering, `join_ok` and `resync` only send a request; one `collectLatest` per collector fetches, so a newer request cancels an older one. `resync` fetches 2.5–4.5 s after the last one; network errors and 503 are retried up to 3 times with backoff, and only the final result is shown. A refetch is the server's answer within its own id range: displayed messages inside it but missing from it are dropped (except the viewer's own), which repairs a missed `user_hidden` | [0032](docs/design/0032-android-room-message-catch-up.md) |
| On Android, several accounts can be signed in at once, but a request or refresh that started for one account could finish after the user switched: a `401` on A's request was retried with B's token and the server ran it as B; writing back a refreshed token could restore a logged-out account; and reading the token file could crash the app | One list of accounts, most recently used first; the first is current, so a switch is one atomic write. Every request carries a tag with its account, and a refresh is per account (missing → nothing, already refreshed → reuse, rejected → remove only that one). The list lives in memory and the disk is only a backup: an unreadable file means a guest, a failed write doesn't fail the login. Leaving Login is now a command from the Login page, so an "add account" page survives rotation | [0033](docs/design/0033-android-multi-account.md) |
| On Android, live messages should fly across a band of lanes like on the web, but the message list is one accumulated state: a one-shot "launch this" stored in it was re-emitted whenever a reducer branch returned the previous state, so a message could fly twice, and removal of a hidden user's items was inferred from the list | The reducer returns the new state plus this event's effects (`Launch` only for a new id added to the list, `RemoveUser` on `user_hidden`); effects are never stored in the state, so returning the previous state can't repeat them. The ViewModel collects effects before `combine` (a `StateFlow` reader would conflate them) into one queue updated atomically, and the stage acknowledges each item with `onLaunched(id)` instead of consuming a `Channel`. Each item is a `Text` with its own `Animatable`, moved with `graphicsLayer` so a frame doesn't recompose; lanes follow the web rules, the lane count follows the window height (not the keyboard), and queued items older than 3 s are dropped | [0034](docs/design/0034-android-flying-danmaku.md) |
| On Android, the usual alternative to one composable per flying item is drawing them all in one `Canvas` from a shared frame time, but copying the launch rules into a second stage would let them drift, and the lane math and drawn positions must use the same clock | The launch rules (stale, hidden, already flying, lane choice) moved into a plain class both stages call with their own time: `uptimeMillis` for the `Text` stage, the frame time for the `Canvas` stage. The `Canvas` stage computes each x from pure functions, removes finished items in the frame callback (not in draw), and runs its frame loop only while something is flying (`derivedStateOf` as the effect key). A constant switches renderers; the `Text` one stays the default because no measurement showed a difference | [0035](docs/design/0035-android-canvas-danmaku-renderer.md) |
| On Android, the Room ViewModel had two `MutableStateFlow`s, a `Job` guarding double sends and a send check that assembled a temporary UI state from several sources, with the rules spread over five methods | Only this screen moved to MVI: one state and a pure reducer `(state, message) → (state, commands)`; UI actions, external flows and async results (a send finishing) are all messages, and commands (send, reload) are run by `dispatch` after `StateFlow.update`, which may re-run its lambda, so the lambda only computes. Guards live in the reducer (`isSending` set in the same step), so no `Job` is needed. The state stayed flat so the 41 existing ViewModel tests passed unchanged | [0036](docs/design/0036-android-room-mvi-reducer.md) |
| Names had drifted from behaviour on Android: a state type named like an entity (`CurrentUser` with a `Loaded` case meaning "logged in"), a result type with only failures left, and "pending" and "retry" each meaning two different things | Project naming rules: sealed states end in `State`/`Status`, one-shot results are `XxxResult` with a `Failure` parent and an `Other` catch-all, failure-only types are `XxxError`; one action keeps one word from UI to repository (`reload` for the page, `resend` for a message); one word means one thing. Applied as pure renames in batches with unchanged test counts | [0038](docs/design/0038-android-naming-conventions.md) |
| On Android, loading older messages while live ones keep arriving could leave a permanent gap (the id sent by the screen was out of date once the cap had dropped messages), or request the same page forever when all its authors were hidden | The list's reducer, not the screen, decides where the next page starts: the smallest id received before filtering. It also remembers which page it is waiting for, so loading always ends, and a page that no longer connects to the list is dropped and requested again. The cap is raised when the request starts, not when the page arrives | [0045](docs/design/0045-android-list-owns-older-page-cursor.md) |
| On Android, some architecture rules existed only in documents: screens shared a module with the DI wiring and could import the server's JSON classes, and `loginUseCase.run { }` compiled without logging in | Each rule is checked by the strictest tool that can express it: a separate `:ui` module that depends on `:domain` only, `internal` in `:data`, and four custom Android Lint rules for the rest | [0050](docs/design/0050-android-architecture-rules-enforced-by-tools.md) |

## Architecture

```mermaid
flowchart LR
    sender["Web / Android"] -- "POST /rooms/{id}/messages" --> A["Server A"]
    A -- INSERT --> pg[("PostgreSQL")]
    A -- "PUBLISH room:{id}" --> ps[["Redis Pub/Sub<br/>one channel per room"]]
    ps -- "only servers with viewers<br/>in that room subscribe" --> B["Server B"]
    B -- "WebSocket<br/>join room · receive messages" --> viewer["Web / Android"]
```

- A load balancer sits in front: Nginx (`least_conn`) locally, the host's in production. The servers keep no
  state that can't be rebuilt (tokens are checked with a shared secret, refresh tokens live in PostgreSQL,
  per-action rate-limit counters and fan-out in Redis), so **no sticky sessions** are needed. The general per-IP
  request and connection limits are counted in each server's memory ([0044](docs/design/0044-per-ip-limits-in-server-memory.md)).
- Messages are written through HTTP; the WebSocket is used only for receiving, joining rooms and auth.
- Verified with two local servers behind Nginx and with 2 replicas on Railway. Production now runs one
  instance on Render's free tier.

Each server subscribes only to rooms that have viewers on it: `SUBSCRIBE` when the first viewer joins, and
`UNSUBSCRIBE` only **30 seconds** after the last one leaves (if someone comes back in that window, no new
subscribe is needed, so a quiet room flickering between 0 and 1 viewers doesn't keep sending commands). So
when debugging with `redis-cli PUBSUB CHANNELS 'room:*'`, a channel stays for about 30 seconds after its
room empties; that is not a subscription leak.

### Inside the server

How a request flows (arrows are **calls**):

```mermaid
flowchart TD
    req(["HTTP request / WebSocket frame"]) --> handler
    handler["<b>handler</b><br/>decode · client IP · status code · WebSocket connections"]
    handler -- "calls roleUseCase, authUseCase, …<br/><i>interfaces declared in handler</i>" --> usecase
    usecase["<b>usecase</b><br/>rules: 400 before 429 · rate-limit rules · timing protection"]
    usecase -- "calls roomStore, authLimiter, …<br/><i>interfaces declared in usecase</i>" --> stores
    usecase -- "calls roomNotifier, messageNotifier<br/><i>interfaces declared in usecase</i>" --> notifier
    usecase -- "calls leakedPasswordChecker, captchaVerifier<br/><i>interfaces declared in usecase</i>" --> external
    stores["<b>pgstore / redisstore</b><br/>SQL · Redis"]
    external["<b>hibp / turnstile</b><br/>leaked passwords · captcha (outside services)"]
    notifier["<b>handler.RoomNotifier</b><br/>WebSocket message format · PUBLISH"]
```

The same packages mapped onto Clean Architecture's rings. Here arrows mean **"knows about"**: which
side has to know the other's contract. They all point inward. That is why the storage, below the use
cases in the first diagram, sits *outside* them here: the use case defines what it needs, and storage
plugs into it. In Go only `usecase → model` is an actual import; the other arrows are satisfied through
interfaces (last bullet below).

```mermaid
flowchart LR
    subgraph FD["Frameworks & drivers (I/O)"]
        libs["net/http · gorilla/websocket · pgx · go-redis"]
        subgraph IA["Interface adapters"]
            handler["<b>handler + ws</b><br/>HTTP / WebSocket in"]
            notifier["<b>handler.RoomNotifier</b><br/>broadcast out"]
            stores["<b>pgstore / redisstore</b><br/>storage out"]
            external["<b>hibp / turnstile</b><br/>outside services out"]
            subgraph UC["Use cases"]
                usecase["<b>usecase</b>"]
                subgraph EN["Entities"]
                    model["<b>model</b>"]
                end
            end
        end
    end
    handler -- calls --> usecase
    notifier -. "implements a port of" .-> usecase
    stores -. "implements ports of" .-> usecase
    external -. "implements ports of" .-> usecase
    usecase -- uses --> model
```

- **Entities: `model`.** Data types, domain errors (`ErrRoomNotFound`, …) and small rules
  (`ValidPublicID`). Imports only the standard library.
- **Use cases: `usecase`.** Business rules, one struct per domain (rooms, roles, messages, auth), with
  no HTTP, SQL or WebSocket format. Each use case declares its **ports**, the interfaces for what it
  needs from outside (`roomStore`, `authLimiter`, `roomNotifier`, …). It also uses pure helper packages
  with no I/O: `auth` (bcrypt, JWT), `textrule`, `ratelimit`. See [ADR 0013](docs/design/0013-use-case-layer.md).
- **Interface adapters.** *In*: `handler` (with its HTTP helpers `httpx` and `middleware`) turns HTTP / WebSocket into use case calls and results into
  responses; it also owns WebSocket connection state (the Hub in `ws`, per-room subscriptions), which is
  transport work, not business rules. *Out*: `pgstore`, `redisstore`, `handler.RoomNotifier`, `hibp`
  (Have I Been Pwned) and `turnstile` (Cloudflare's captcha check) implement the use cases' ports. Transport-side needs of the handler itself (`wsPubSub`, `healthChecker`, …) are
  small interfaces that the stores satisfy directly.
- **Frameworks & drivers.** Only the adapters touch the I/O libraries (net/http, gorilla/websocket,
  pgx, go-redis). Metrics are the exception: `internal/prometheus` is a process-global facade that any
  layer may call.
- **`cmd/server`** (`main.go`) sits outside the rings: the composition root, the only code that sees
  every concrete type and the only place that knows the backends are Postgres and Redis.
- In most languages an adapter has to import the use case to implement its port. Go interfaces are
  satisfied implicitly, so neither `handler` nor the stores import `usecase` (outside tests). See
  [ADR 0009](docs/design/0009-consumer-side-interfaces.md).
- Other packages: `config`, `logging`, `randx`, `supervise` (a panicking background worker is restarted or ends the process).

### Web client

- The logic lives in plain TypeScript modules with no React: a session state machine
  (`auth/session.ts`: login, refresh, logout), the WebSocket connection (`realtime/connection.ts`: keeps the
  socket's identity and room in line with the session, retries a `join` that gets no answer, fetches history
  after `join_ok` / `resync` with retries) and small stores for messages, room status and the viewer's role.
  Which lane a danmaku flies in is a pure function (`realtime/danmaku.ts`).
- Components read the stores through `useSyncExternalStore` and call the modules; they keep no connection
  state of their own.
- `api/client.ts` wraps `fetch`: adds the access token, refreshes and retries once on `401`, and gives each
  attempt a 10 s timeout.
- Tabs share one stored session: logging out or switching accounts in one tab carries over to the others.
- When login answers `captcha_required`, the form runs Turnstile and resends the login once with the token.

### Android client

Arrows mean "depends on"; Hilt wires `:data`'s implementations into `:domain`'s interfaces.

```mermaid
flowchart LR
    subgraph app[":app (start-up + wiring)"]
        boot["DanmakuApp · MainActivity<br/>Hilt modules"]
    end
    subgraph uimod[":ui"]
        ui["Compose screens<br/>Navigation 3 + nav reducer"]
        vm["ViewModels<br/>UI state as StateFlow"]
    end
    subgraph domain[":domain (plain Kotlin)"]
        uc["use cases"]
        port["repository interfaces · models"]
    end
    subgraph data[":data"]
        repo["repositories"]
        net["Retrofit + OkHttp<br/>ApiResult adapter · token refresh"]
        rt["RealtimeManager<br/>one shared WebSocket"]
        ds["DataStore<br/>tokens"]
    end
    boot --> ui
    boot --> data
    ui --> vm --> uc --> port
    repo -. implements .-> port
    repo --> net
    repo --> rt
    repo --> ds
```

- **`:ui`** holds every screen and ViewModel and depends only on `:domain`, so the compiler stops the UI from
  reaching `:data`. **`:app`** only starts the app and wires it: it also depends on `:data` because Hilt has to
  see the implementations.
- **`:lint`** holds the project's own Android Lint rules (a use case has a single public `execute` and is never
  `run`, a ViewModel is entered only through `onIntent`, `@Serializable` classes in `:data` stay
  `internal`/`private`); `./gradlew lint` runs them, and so do the pre-push hook and CI.
- **`:domain`** has the models, repository interfaces and one use case per action, with no Android
  dependency. ViewModels only call use cases. A repository never injects another one: when a feature needs
  two (the room's messages need the viewer's id), a use case combines them and passes values down.
- **`:data`** turns every API outcome into an `ApiResult` inside Retrofit ([0026](docs/design/0026-android-apiresult-call-adapter.md))
  and refreshes tokens in OkHttp interceptors ([0025](docs/design/0025-android-auth-refresh-and-session-navigation.md)).
- **State flows from the stored session.** The current user, navigation and the realtime connection all
  follow it ([0027](docs/design/0027-android-navigation3-and-nav-reducer.md),
  [0028](docs/design/0028-android-realtime-manager.md), [0029](docs/design/0029-android-guest-mode-and-current-user.md)).
  The socket is open only while a screen collects it and the app is in the foreground ([0031](docs/design/0031-android-realtime-connection-lifetime.md)).
- **The room's message list** comes from a pure reducer over events (history, own sends, realtime messages,
  `user_hidden`), so the order they arrive in doesn't matter ([0030](docs/design/0030-android-room-message-pipeline.md),
  [0032](docs/design/0032-android-room-message-catch-up.md)).
- **Sending a message** goes through an outbox in `:data`: `MessageOutbox` accepts it and keeps its state, and
  `MessageDeliverer` posts it with its `Idempotency-Key` ([0037](docs/design/0037-post-idempotency-key-and-android-outbox.md)).
- **The login captcha** is a page bundled in the app and run in a WebView, so it doesn't depend on the website being up
  ([0049](docs/design/0049-captcha-buys-one-login-attempt.md)).

## How it was built

- Every change goes through design → implementation → independent review. Fixes are checked with
  **mutation testing**: deliberately break the code and confirm some test fails.
- Integration tests run against real PostgreSQL and Redis, with `-race`, locally before each push and in
  GitHub Actions on a fresh database without the test cache, where a missing test variable fails instead
  of skipping.
- Failure modes were reproduced locally before being fixed: pausing Redis (`CLIENT PAUSE`), dropping
  packets or delaying replies through a proxy, killing the Pub/Sub connection, and clients that never read.
- The Android client's logic is covered by JVM unit tests (fakes, `kotlinx-coroutines-test`, MockWebServer);
  each feature is also checked end to end on an emulator against a running server.

## Tech stack

- **Backend**: Go (`net/http`, gorilla/websocket, pgx, go-redis), golang-migrate, JWT (HS256), bcrypt
- **Frontend**: React + TypeScript + Vite
- **Android**: Kotlin, Coroutines + Flow, Jetpack Compose, Hilt, Retrofit + OkHttp, kotlinx.serialization, DataStore, Navigation 3, Paging 3
- **Data**: PostgreSQL 17, Redis 7 (Pub/Sub, rate limiting)
- **Infra**: Docker Compose, Nginx; Render free tier (backend) + Neon (PostgreSQL) + GitHub Pages (web); GitHub Actions (server and Android CI, web deploy, signed APKs)
- **Observability**: slog JSON logs; Prometheus + Grafana, Promtail + Loki (local); OpenTelemetry (OTLP) push to
  Grafana Cloud (production)

## Status and roadmap

Started 2026-10-08.

- **Server**: the first round of milestones (M1–M10) was finished on 2026-11-24, and it has run on Render's free
  tier since 2026-12-01. The second round (data and API, security, and reliability) was finished on 2026-12-29:
  - Done: index migrations that don't block writes, message history paged by id, a client IP that can't be forged,
    per-IP request and connection limits, metrics and alerts for Redis and the background workers,
    account security (logout across tabs, leaked-password check, a captcha instead of a lockout),
    `499` for requests the client gave up on, waiting for dependencies at startup, a clean shutdown.
- **Web**: built alongside the server milestones. Backlog: remove a banned user's messages when the
  `user_hidden` frame was missed (the Android rule), and a test runner.
- **Android**: the features above are done, and signed APKs are on GitHub Releases. Backlog: an outbox that survives
  a restart, and sending several messages at the same time.

Dates and details are in [ROADMAP.md](ROADMAP.md#現況) (in Chinese).

## Getting started

Prerequisites: Go 1.27+, Node.js 18+, Docker.

### Multi-instance (Docker Compose)

```bash
docker compose up --build
```

This starts PostgreSQL, Redis, two Go servers, Nginx, Loki + Promtail + Grafana and Prometheus.

| Service | URL |
|---|---|
| Nginx (entry point) | `http://localhost:5390` |
| Server-1 / Server-2 (direct) | `http://localhost:5388` / `http://localhost:5389` |
| Grafana | `http://localhost:5392` (admin / admin) |
| Prometheus | `http://localhost:5393` |

```bash
cd client
VITE_WS_URL=ws://localhost:5390/ws VITE_API_URL=http://localhost:5390 npm run dev
```

### Single server

```bash
docker run -d --name danmaku-db -p 127.0.0.1:3192:5432 -e POSTGRES_USER=danmaku -e POSTGRES_PASSWORD=danmaku -e POSTGRES_DB=danmaku -v danmaku_pgdata:/var/lib/postgresql/data postgres:17
docker run -d --name danmaku-redis -p 127.0.0.1:2907:6379 --tmpfs /data redis:7 --save ""

cd server && JWT_SECRET="$(openssl rand -base64 48)" go run ./cmd/server   # migrations run on startup
cd client && npm install && npm run dev                                    # http://localhost:5173/danmaku/
```

`JWT_SECRET` is required (at least 32 bytes). See [Environment Variables](README.zh-TW.md#environment-variables).

### Git hooks

Run once per clone. Pre-commit checks `gofmt`, `go vet`, the server's import rules (`brew install golangci-lint`, rules in `server/.golangci.yml`) and the client lint; pre-push runs the server tests, the
client build and the Android lint, each only if its folder (`server/`, `client/`, `android/`) changed. Tests use a separate database and a gitignored
`server/.env.test` (copied from `.env.test.example`), so set those up too:

```bash
git config core.hooksPath .githooks
docker exec danmaku-db createdb -U danmaku danmaku_test
cp server/.env.test.example server/.env.test
```

Run tests with `server/test.sh`: it loads `.env.test` and runs `go test -race -p 1` (default `./...`; any arguments
pass through, e.g. `server/test.sh ./internal/pgstore -run X -count=1`). Plain `go test` without these variables
skips the integration tests.

### Load test tool

`server/cmd/loadtest` checks locally whether writes are the first bottleneck. The baseline (writes are not; see
[ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)) is from one Mac and is for comparisons, not capacity.
On this Mac 250 k frames/s was fine; at 500 k every connection on the machine stalled. It only accepts localhost, the `danmaku_test` database and Redis db 15,
sends at a fixed rate with latency timed from the scheduled send, and marks a step invalid when the machine is busy.
Usage is in the [Chinese README](README.zh-TW.md).

## API overview

| Method | Path | Auth | |
|---|---|---|---|
| `POST` | `/register`, `/login` | | `/login` returns an access token + a refresh token |
| `POST` | `/refresh`, `/logout` | | rotate / revoke a refresh token |
| `GET` | `/me` | ✓ | current user |
| `POST` | `/rooms` | ✓ | create a room |
| `GET` | `/rooms/{public_id}` | | room info |
| `GET` | `/rooms` | | list rooms, newest first (cursor pagination: `limit`, `page_token`); `?sort=viewers` returns the most-watched rooms with `viewer_count`, no pagination (`page_token` → `400`), `503` if the ranking can't be read |
| `GET` | `/me/rooms` | ✓ | list my rooms (same pagination) |
| `GET` | `/rooms/{public_id}/me` | ✓ | my role in this room |
| `GET` | `/rooms/{public_id}/roles` | ✓ | moderators and bans, for the owner and moderators (same pagination) |
| `PUT`, `DELETE` | `/rooms/{public_id}/roles/{user_id}` | ✓ | make a moderator or ban (`{"role": ...}`); remove |
| `GET` | `/rooms/{public_id}/messages` | | latest messages |
| `POST` | `/rooms/{public_id}/messages` | ✓ | post a message (rate limited; optional `Idempotency-Key` makes retries safe) |
| `GET` | `/ws` | | WebSocket: `join` / `leave` / `auth` / `ping` frames; receives `message` |
| `GET` | `/healthcheck` | | health |
| `GET` | `/metrics` (on `METRICS_PORT` only) | | Prometheus; not served on the public API port |

HTTP errors return `{"error": {"code": "...", "message": "..."}}` with `Cache-Control: no-store`. The exception is
the mux's built-in plain-text `404` and `405` for an unknown path or wrong method.

Full reference (status codes, WebSocket protocol and error codes, migrations, deployment, environment
variables) is in the [Chinese README](README.zh-TW.md#api).
