# 0030 — Android: a room's message list is a per-collector cold flow, reduced from history, local sends and the room's WebSocket events

**Status**: Accepted (2026-12-09). Settles the B2 question left open in [0028](0028-android-realtime-manager.md)
(how ViewModels consume realtime events). Reconnect, `resync` and background handling are left to B3.
Partially superseded by [0032](0032-android-room-message-catch-up.md) (2026-12-10): the sequential `join_ok` refetch,
the two unordered `merge` branches and the unhandled `resync` are replaced by an order-independent reducer and one
fetch pipeline per collector. The text below is unchanged.

## Context

The room page shows a list of messages. Before B2 the list lived in `RoomViewModel`, which only loaded history and
appended its own sends. B2 adds realtime messages over the WebSocket owned by the `@Singleton` realtime manager
(0028). The list has to merge five kinds of input: history, the user's own successful sends, new messages from the
socket, removal of a banned user's messages, and history refetches.

Facts that shaped the decision:

- **Server frames.** A `message` frame carries no room id (`server/internal/model/message.go`). `join_ok` /
  `leave_ok` carry the room, and the server processes a connection's frames in order and replies on the same ordered
  stream, so the replies mark where one room's messages end and the next room's begin.
- **Shadow ban.** A banned user's `POST` still returns `201`, but the message is not broadcast, and `GET
  /rooms/{id}/messages` filters it out for everyone, including its author (`server/internal/pgstore/message.go`).
  When a user is banned the server broadcasts `user_hidden` with `BroadcastExceptUser`
  (`server/internal/handler/ws.go`), which skips the banned user's own connection. It recognises that connection only
  by the identity its `auth` frame established. A connection that fell back to guest after its `auth` was rejected is
  not recognised and receives the frame too.
- **Open → subscribed gap.** Messages published between opening the socket and the server finishing its Redis
  subscription for the room are not delivered. The web client fetches history on open and again after `join_ok`
  (`client/src/realtime/connection.ts`).
- **`resync`.** After Redis recovers, several `resync` frames arrive within about 2.5 seconds. The web client waits
  2.5 s plus a random 0–2 s and merges them into one fetch, so that viewers do not all refetch at once
  ([0018](0018-redis-restart-best-effort-resync.md), [0020](0020-redis-blackhole-gray-failure.md)).
- **Android guidance.** The data layer may hold an in-memory source of truth. A use case must not hold mutable data
  ("handle mutable data in your UI or data layers"). Use cases are where several repositories are combined.
- **Navigation.** Leaving a room pops its entry, which clears its ViewModel (0027). The room page stays open across
  login and logout (0029), so the viewer's identity can change while the list is on screen.

## Decision

### Shape

`MessageRepository.roomMessages(publicId, selfId): Flow<RoomMessagesResult>` is a cold flow. Each collector builds its
own list, and the list is discarded when collection stops. No cache, no manual clearing.

```
local  = localSends.onSubscription { emit(historyEvent(publicId)) }.filter { this room's Sent, or History* }
remote = realtimeEvents(publicId, selfId)            // from RoomEventSource.roomEvents(publicId)
merge(local, remote).scan(null, ::applyMessageEvent).filterNotNull()
```

### Events and the reducer

`applyMessageEvent(previous, event)` is a pure function. `previous == null` means nothing can be shown yet.

| Event | Source | Kind | No list on screen (`null` / `NotFound` / `Failure`) | List on screen |
|---|---|---|---|---|
| `HistoryLoaded(messages)` | `GET` on subscribe, and after `join_ok` | snapshot | becomes the list | merged by id, sorted, capped at 500 |
| `HistoryFailed(result)` | same | failure | shown | ignored (keep the list) |
| `Sent(publicId, message)` | own successful `POST` | increment | ignored | merged by id |
| `Received(message)` | WS `message` | increment | ignored | merged by id |
| `UserHidden(userId)` | WS `user_hidden` | removal | ignored | that user's messages removed |

`Sent` and `Received` are separate event types even though the reducer treats them alike, so that the source stays
available if the UI later treats them differently.

### Rules

| Concern | Rule |
|---|---|
| Own sends | Kept as local `Sent` events through a repository-wide `MutableSharedFlow`, not only through the WebSocket echo. A banned user receives no echo and `GET` hides their messages, and a disconnected client receives nothing. Own messages that arrive both ways are deduplicated by id. |
| Subscribe before fetching | `localSends` is subscribed before the first history fetch starts (`onSubscription`, not `onStart`), so a send that completes during the fetch is not lost. |
| Realtime source | `RoomEventSource.roomEvents(publicId)`, an internal interface implemented by the realtime manager. The manager tags each frame with the room confirmed by the latest `join_ok` / `leave_ok` and filters by room, so a frame from the previous room is never attributed to this one. The requested room is the last subscriber's room. |
| Frame mapping | `message` → `Received`. `user_hidden` → `UserHidden`, unless the id is `selfId`. `join_ok` → refetch history. Every other frame, including `resync`, is dropped. The `when` lists every frame type without `else`, so a new frame type fails to compile until someone decides what it does. |
| Ignore own `user_hidden` | The client drops `user_hidden` for its own id, because a connection downgraded to guest receives it. Applying it would remove the user's own messages from their own screen and reveal the ban. |
| Refetch after `join_ok` | Done inside the same flow, sequentially, with no extra coroutine. Frames that arrive during the `GET` wait and are applied after it. So a `user_hidden` that arrives during the fetch is applied after a history fetched before the ban, and wins. |
| First fetch | Also done on subscribe. A second collector for the same room gets no `join_ok`, because the requested room does not change. |
| `resync` | Not handled yet. It needs the web client's delay, jitter and merging, and belongs with reconnection in B3. |
| `selfId` | Derived in `ObserveRoomMessagesUseCase` from `UserRepository.currentUser`. `Loading` is skipped, with no subscription yet. `Loaded` → `user.id`. `Guest` / `Failed` → `null`. Then `distinctUntilChanged`, then `flatMapLatest { roomMessages(publicId, selfId) }`. |
| Repositories | `MessageRepository` does not depend on `UserRepository`. The use case combines them and passes the value in. |
| Identity change inside the room | `flatMapLatest` cancels the old subscription and resubscribes. The list is rebuilt from the new identity's point of view, so messages only the previous identity could see, such as its own shadow-banned ones, do not stay on screen. |
| ViewModel | Unchanged by B2c. It collects the use case with `SharingStarted.Lazily` (B2a), so the list survives while the app is in the background. |

## Alternatives considered

- **A `@Singleton` repository holding a map of room → list behind a `Mutex`** (the shape of the official
  `NewsRepository` sample). It needs manual clearing on leave and on account switch. Without that, the previous
  user's shadow-banned messages would stay visible.
- **A `@ViewModelScoped` repository** (the official "scope to a flow" `RegistrationRepository` pattern). Sending is
  simplest there, but realtime events still need a flow, so there would be two mechanisms.
- **Room database as the source of truth** (the official offline-first recommendation). It adds a dependency, and
  danmaku has no offline use. A client-side store with a small LRU of recently visited rooms, so returning does not
  show Loading, is in the ROADMAP backlog.
- **Relying only on the WebSocket echo for own messages.** It fails for banned users and while disconnected.
- **`onStart` instead of `onSubscription` for the first fetch.** `onStart` runs before the subscription is in place,
  so a send that completes during the fetch has no subscriber and is dropped.
- **A shared stream that each ViewModel filters by room.** The room tagging from `join_ok` / `leave_ok` would leak
  into the UI layer. `roomEvents(publicId)` keeps it in the data layer.
- **Refetching after `join_ok` concurrently** (`flatMapMerge`, or `channelFlow` + `launch`). It does not hold up later
  frames, but it loses ordering: a history fetched before a ban could land after the `user_hidden` and bring the
  banned user's messages back. `flatMapMerge` is also `@FlowPreview`.
- **Injecting `UserRepository` into `MessageRepositoryImpl`.** The official data layer guide allows a repository to
  depend on other repositories ("Multiple levels of repositories"). It was rejected because coupling between
  repositories makes them hard to split into modules later. The use case already exists and is the place that
  combines repositories.
- **Passing `selfId` from the ViewModel.** The ViewModel already observes the current user, but resubscribing on
  identity change is a data rule, not a screen rule. Putting it in the use case keeps every caller consistent.
- **Merging `Sent` and `Received` into one `Added` event.** It removes a duplicated reducer branch, but drops the
  source. That was kept for possible UI differences.

## Consequences

- **No cache.** Every room entry fetches history, and leaving a room discards its list.
- **Frames queue during a refetch.** While the `join_ok` refetch is in flight, frames wait in the `shareIn` buffer. A
  very slow `GET` in a busy room could fill it, and the server would then drop the slow client. Not measured.
- **The two branches are not ordered relative to each other.** A `user_hidden` that arrives during the *first* fetch
  can be overwritten by that fetch's result, the same as on the web. A `Received` that arrives before any list exists
  is ignored. In the normal flow every frame after `join_ok` queues behind the refetch, so this does not happen. It
  can happen if a resubscription (retry, identity change) gets no `join_ok` because the socket was not reopened.
  Left to B3.
- **A missed `user_hidden` is not repaired.** If it never arrives, the banned user's messages stay on screen until the
  room is reopened, because a refetch merges and never removes. Left to B3 (`resync` and reconnection).
- **Slower cold start.** When the user is logged in, history waits for `/me` because `Loading` is skipped. That adds
  one round trip, more if `/me` first needs a token refresh.
- **An identity change inside the room** refetches history, and with `WhileSubscribed()` and no grace period it
  reopens the socket.
- **Rare shadow-ban leak.** If `/me` failed (`selfId == null`) and the socket was also downgraded to guest, the
  banned user receives and applies their own `user_hidden`.
- **Background.** The room page keeps the socket open in the background while its ViewModel is alive. After a server
  kick or a network failure, the realtime upstream ends silently until the next subscription. Both are B3, scheduled
  before the demo.
- **Tests.** Unit tests cover the reducer, the frame mapping (including the ordering case) and the use case.
  Mutation checks confirmed that dropping the `join_ok` refetch fails a test. That concurrent refetching fails the
  ordering test is reasoned from the test's data, not run as a mutation.
- **Emulator end-to-end against a local server**, all six checks passed:
  - Another user's message appears without a refresh.
  - An own message appears once.
  - After a ban, the banned user's messages disappear, and their later messages stay hidden.
  - Switching rooms does not mix messages.
  - After logging out inside a room, the guest still receives messages live, and logging back in works.
  - Leaving the room closes the socket.
