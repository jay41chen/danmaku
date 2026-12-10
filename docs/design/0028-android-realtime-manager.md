# 0028 — Android: one app-scoped realtime manager owns the WebSocket, connected only while someone subscribes, with its identity following the current token

**Status**: Accepted (2026-12-06). Covers where the realtime connection lives. The "Account-bound state" rule is
amended by [0029](0029-android-guest-mode-and-current-user.md): the current user is held in a `@Singleton` as a
session-driven Flow. Amended 2026-12-07 (see the last section): the manager's account-bound state follows the session
as well, no custom Hilt component, and the server check on switching users within one connection is done. How ViewModels consume room events
(left to B2 in the table below) is settled in [0030](0030-android-room-message-pipeline.md): `roomEvents(publicId)`, with
frames tagged by the room confirmed in `join_ok` / `leave_ok`. The grace period and reconnect handling left to B3 are
decided in [0031](0031-android-realtime-connection-lifetime.md) (see the amendment at the end).

## Context

The Android client is about to add realtime danmaku over `/ws`. The connection needs an owner that guarantees it is
closed when nobody needs it, including on logout, and that keeps reconnect, `auth` and `resync` handling in one place.

Facts that shaped the decision:

- **Server protocol.** Anonymous connections may `join` a room. An in-connection `auth` frame upgrades the
  connection's identity. On access-token expiry the server downgrades the connection to anonymous and sends `expired`
  (`server/internal/ws/hub.go`, `scheduleExpiryLocked`). A connection is in at most one room at a time and can switch
  rooms with `leave` + `join` (`server/internal/handler/ws_session.go`). There is no logout frame. All broadcast
  frames are room-scoped; nothing is sent to a connection that has not joined a room.
- **Web client.** It keeps one app-wide socket whose identity follows the session (level-triggered): `auth` after
  login, close and reconnect as a guest on logout (`client/src/realtime/connection.ts`).
- **Android app.** One room screen is shown at a time. Guest mode (G) and multi-account switching (U) are planned, so
  "logout" will no longer mean "every screen is gone".
- **Android data layer guidance.** A class whose responsibility matters to the whole app can be scoped to the
  `Application`. Work that must outlive a screen should run in a `CoroutineScope` injected through the constructor
  instead of one the class creates. The guidance does not mention WebSockets or realtime connections, so it neither
  endorses nor rules out either option below.
- **Hilt.** A `@HiltViewModel` only receives bindings from `ViewModelComponent` and its ancestors
  ([dagger.dev/hilt/view-model](https://dagger.dev/hilt/view-model)). `ViewModelComponent`'s parent is
  `ActivityRetainedComponent` (checked in hilt-android 2.60.1). Custom components must be children of
  `SingletonComponent` and cannot be inserted between built-in components
  ([dagger.dev/hilt/custom-components](https://dagger.dev/hilt/custom-components)), so ViewModels can only reach a
  custom user component through `EntryPoints`.

## Decision

| Concern | Rule |
|---|---|
| Owner of the connection | One `@Singleton` realtime manager in the data layer. It wraps the OkHttp WebSocket in a cold `callbackFlow` and turns it hot with `shareIn` in an injected app-level `CoroutineScope`, using `SharingStarted.WhileSubscribed`. |
| When the socket is open | Only while at least one collector subscribes, plus a grace period that is decided in B3. When the last ViewModel stops collecting (for example, the room screen is popped), the socket closes. |
| How ViewModels consume it | A ViewModel subscribes to the events of the room it shows, and the manager sends `join`/`leave`. Whether the API is `events(roomId)` or a shared stream that the ViewModel filters is decided in B2. |
| Initial identity | Connect as a guest. |
| Token appears or changes (login inside a room, refresh, switched account) | Send `auth` with the current access token. This also handles the server's `expired` frame. |
| Token disappears (logout) | Close and reconnect as a guest, because the server has no logout frame. |
| Events with no subscriber | Not buffered. A returning subscriber relies on fetching history or `resync`, as the web client does. |
| Account-bound state | The manager's current identity and joined room are account-bound state in a singleton. How they are reset on an account switch (custom Hilt component vs session-driven Flow) is decided in U. No other account-bound state goes into a `@Singleton` until that decision is made. |

## Alternatives considered

- **The room screen's ViewModel owns the connection** (collect the cold flow in `viewModelScope`). Cleanup is
  automatic, and nothing account-bound lives in a singleton. It was not chosen for three reasons. Every room entry
  reconnects instead of sending `leave` + `join`. Two ViewModels on one screen would open two sockets. Reconnect,
  `auth` and `resync` handling would run once per connection instead of once per app, and would diverge from the web
  client's model. `WhileSubscribed` gives the manager the same "closed when nobody watches" property, which removed
  this option's main advantage.
- **A custom `UserComponent` holding the connection.** It would release everything for one user at once. It costs an
  `EntryPoints` bridge for every ViewModel, is absent for guests, and needs hand-written build/cancel/release code.
  It is still a candidate for resetting the manager's account-bound state in U.
- **A singleton that stays connected for the whole app lifetime**, as on the web. It keeps the socket open while the
  user browses the room list, and no event outside a room exists today.

## Consequences

- The singleton holds account-bound state (identity, joined room). An account switch that does not reset it could
  leak the previous user's identity or room. U must decide and test the reset.
- Events that arrive while nobody subscribes are lost by design. The UI must refetch history when it starts
  collecting.
- The grace period of `WhileSubscribed` decides whether rotation or a quick back-and-forth reconnects. This is decided
  in B3.
- Not verified yet: whether the server accepts a second `auth` for a different user on an already authenticated
  connection (needed for switching accounts inside a room). This must be checked in `Hub.Authenticate` before U or B2
  relies on it. (Checked 2026-12-07: it does; see the amendment below.)
- If realtime events outside rooms are added later (for example notifications on Home), the manager can expose them
  without changing ownership.

## Amendment (2026-12-07): resetting account-bound state, and the server check

**Server check.** `Hub.Authenticate` (`server/internal/ws/hub.go`) compares the connection's current user with the one
in the new token. A different user replaces the old one on the same connection: the old member leaves, the new one
joins, presence is updated, and the expiry timer is rescheduled for the new token. Anonymous → user and same-user
renewal go through the same function. So an account switch inside a room needs only another `auth` frame.

**Decision.** The manager's account-bound state follows the session; no custom Hilt `UserComponent`.

| State | How it follows an account change |
|---|---|
| Identity | Already level-triggered on the current token (table above). A switched account is a changed token, so the manager sends `auth` with the new access token. Logout of the last account is a disappearing token: close and reconnect as a guest. |
| Joined room | Not account-bound. Rooms are readable by guests, and the room screen does not require a login, so it stays open across a switch and keeps its subscription. The server keeps the connection in the room while the identity changes. |

The reasons are the ones that already ruled out `UserComponent` above (an `EntryPoints` bridge for every ViewModel, no
component for guests, hand-written build and release code). With identity derived from the token and the room owned
by subscribers, there is no state left that needs an explicit reset.

**Order.** Multi-account switching (U) is moved after realtime (B1 → B2 → B3), because nothing in B2 depends on it any
more. B2 must keep identity level-triggered on the current token, so that U can add switching without changing the
manager.

**Not verified yet.** Switching accounts inside a room end to end (Android client against the server) is tested in U,
not in B2.

## Amendment (2026-12-10): grace period and connection lifetime

[0031](0031-android-realtime-connection-lifetime.md) settles what this ADR left to B3:

- **Grace period.** `WhileSubscribed(roomSwitchGraceMillis)`, 5 s: entering another room within 5 s of leaving one
  sends `leave` + `join` on the same socket. Rotation was never the concern: the room ViewModel survives it and keeps
  collecting.
- **"Open only while someone subscribes"** now also requires the app to be in the foreground. The socket closes 5 s
  after the app goes to the background, while the room screen keeps its subscription, and reconnects on return.
- **Reconnect** happens inside the manager with backoff while subscribed and in the foreground, instead of waiting for
  the next subscription.
