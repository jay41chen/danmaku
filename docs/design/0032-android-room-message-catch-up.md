# 0032 — Android: the room's message list no longer depends on event order, and every history fetch goes through one cancellable, retrying pipeline per collector

**Status**: Accepted (2026-12-10). Partially supersedes [0030](0030-android-room-message-pipeline.md): the "refetch
after `join_ok` inside the same flow, sequentially" rule, the merge of two unordered branches, and "`resync` not
handled yet" are replaced. The rest of 0030 (cold flow per collector, events and a pure reducer, local sends, room
tagging, ignoring one's own `user_hidden`, `selfId` from the use case) still holds. The connection side of B3 is in
[0031](0031-android-realtime-connection-lifetime.md).

## Context

0030 kept the list correct by ordering: the `join_ok` refetch ran inside the frame flow, so frames waited behind the
`GET` and a `user_hidden` arriving during the fetch was applied after it. That left gaps:

- **Frames queue during a refetch.** A slow `GET` held up every later frame.
- **The first fetch was not ordered.** It ran in the other branch of `merge`. A `user_hidden` that arrived during it
  could be overwritten by its result, and a `message` that arrived before any list existed was dropped. This happened
  whenever a resubscription got no `join_ok`.
- **`resync` was ignored.** After Redis recovers, the server sends several `resync` frames within about 2.5 s
  ([0021](0021-resync-get-spike-and-pool-size.md): first-to-last spread p95 2.3 s, max 2.5 s), and messages from the
  outage are never pushed.
- **A failed fetch was final.** The web client retries the history `GET` up to 3 attempts in total; Android showed
  the error until the next `join_ok` or `resync`.

Facts that shaped the decisions:

- **No unban frame.** The server broadcasts `user_hidden` on a ban but nothing on an unban (`room_roles.go`). `GET`
  hides only authors who are banned *now* (`pgstore/message.go`), and a banned author's new messages are not
  broadcast.
- **Server unchanged.** The Android work does not change the server, so per-message sequence numbers were not
  available.
- **Operators.** kotlinx.coroutines 1.11.0 has `debounce`, `sample` and `timeout` (all `@FlowPreview`). There is no
  debounce with a maximum wait and no `throttleFirst` / `throttleLatest`; `timeout` fails the flow when the upstream
  is silent too long.
- **The realtime connection** stays open for 5 s after the last room collector leaves (0031). A resubscription to the
  same room within that time reuses the socket and may get no new `join_ok`.

## Decision

### Order-independent reducer

`RoomMessagesState(result, hiddenUserIds, pending)`, reduced by the pure `applyMessageEvent`:

| Rule | Effect |
|---|---|
| `UserHidden(id)` | Remembered in `hiddenUserIds`, and that user's messages are removed from the list and from `pending`. |
| Every added message (history, `Sent`, `Received`) | Filtered through `hiddenUserIds` first. A history fetched before the ban can arrive after the `user_hidden` and still not bring the messages back. |
| Unban | Not inferred. The set lasts until the room is left. |
| `Received` / `Sent` before any list exists | Kept in `pending` and merged when the first history arrives. |
| `HistoryFailed` while a list is shown | Ignored; the list stays. |

With this, events may arrive in any order, so fetches no longer need to block the frame flow.

### One fetch pipeline per collector

```
roomMessages(publicId, selfId) = channelFlow {
    historyRequests = Channel<HistoryRequest>(UNLIMITED)          // Initial, JoinOk, Resync
    launch { historyRequests.receiveAsFlow().collectLatest { r ->
        if (r == Resync) delay(resyncDelay); send(historyEvent(publicId)) } }
    launch { localSends.onSubscription { historyRequests.send(Initial) }.filter { this room's Sent }.collect(::send) }
    realtimeEvents(publicId, selfId, historyRequests).collect(::send)   // JoinOk / Resync only send a request
}.scan(Initial, ::applyMessageEvent).mapNotNull { it.result }
```

| Concern | Rule |
|---|---|
| Who fetches | Only the `collectLatest` handler. The three triggers (subscribing, `join_ok`, `resync`) send a request. |
| Newer request | Cancels an older one that is still waiting or in flight. The cancelled fetch emits nothing. |
| Request queue | A `Channel`, not a `MutableSharedFlow(replay = 0)`: the `Initial` request can be sent before the handler starts collecting, and a shared flow would drop it. |
| Scope | Everything is inside the `channelFlow`, so each collector has its own queue, and cancelling the collector cancels pending waits and fetches. |
| Subscribe before fetching | `Initial` is sent from `localSends.onSubscription`, and the frame subscription starts before it. A resubscription that gets no `join_ok` still fetches once, after it subscribed, so messages from the gap are covered either by that `GET` or by the frames that follow. |
| `resync` | Debounced: the fetch happens `resyncDelay` (2.5 s plus a random 0–2 s) after the **last** `resync`. The fixed part is longer than the gap between consecutive `resync` frames in one burst, so a burst still becomes one `GET`; the random part spreads viewers. A `join_ok` during the wait fetches at once and no extra fetch follows. |
| Retry | `historyEvent` retries only `Failure(NetworkError)` and `Failure(Unavailable)` (503): the first `GET` plus up to 3 retries (4 in total), waiting `config.backoff(retry)` for `retry` = 0, 1, 2 (the same equal jitter as reconnecting, 0031). No wait after the last failure. Success, `NotFound` and other failures return at once. Only the final result becomes an event. |
| Not retried | 401 is already refreshed and retried once by `UnauthorizedRetryInterceptor`. `RateLimited` means the server wants a longer wait than this backoff. `room_not_found` is `NotFound`. Other 4xx will not change on retry. |
| Where the retry lives | In the repository, not in an OkHttp interceptor. An interceptor applies to every request (the message `POST` must not be resent), can only wait with `Thread.sleep`, which `collectLatest` cannot cancel, and cannot be tested with virtual time. |

## Alternatives considered

- **Server sequence numbers** to order events. They would need a server change, which this work avoids.
- **Keeping the sequential `join_ok` refetch and adding a delay operator for `resync`.** That was a workaround for the
  ordering design, and frames would still queue behind every fetch.
- **Inferring an unban** (for example, a later message from a hidden user lifts the hiding). Logic built on inference
  is hard to follow later, and a message from just before the ban could arrive after the `user_hidden`.
- **Not cancelling older fetches** (each trigger fetches in its own coroutine, results merged by id). Results are safe
  to merge, but with no list on screen, an older fetch that ran out of retries could show the error page while a newer
  one was still running. Cancelling also needed the three triggers in one place; they were split across two flows.
- **Keeping the first `resync` and ignoring later ones until the fetch starts** (the web rule). It bounds the wait but
  needs an extra flag next to the pipeline. Debounce comes from `collectLatest` with no state.
- **A maximum wait for the debounce.** kotlinx has no such operator. `sample` would fetch at a fixed tick, so one
  burst could straddle a tick and fetch twice, and the random part would not fit. Tracking the first pending `resync`
  by hand brings back the removed state.
- **Retrying in an OkHttp interceptor.** See the table above.
- **3 attempts in total, as on the web.** Android allows one more retry on purpose; the cost is a later error page
  (see Consequences).

## Consequences

- **Deliberate differences from the web client:** the `resync` fetch is timed from the last `resync`, not the first;
  newer fetches cancel older ones; history fetches allow 4 attempts instead of 3. 0021 still describes the web client.
- **`resync` can postpone the fetch indefinitely.** If `resync` frames keep arriving faster than the fixed delay
  (Redis flapping), the fetch keeps moving. If no list was shown yet, the screen stays on Loading. Accepted as a
  known issue: in that state the server's message push is broken anyway.
- **A `resync` cancels the first fetch.** Entering a room just as Redis recovers shows the first list 2.5–4.5 s later.
  A `join_ok` cancels it too, but its own fetch starts at once.
- **Slower error page.** With every attempt failing, the error appears after the three backoff waits, about 3.5–7 s
  in production.
- **Unbanned users.** Their old and new messages stay hidden until the room is reopened.
- **A missed `user_hidden` is still not repaired.** A refetch merges and never removes, so a banned user's messages
  stay if the frame is lost. Planned after the demo.
- **Cancelled requests on the server.** A cancelled in-flight `GET` is logged by the server as ERROR and 500 (0031,
  ROADMAP backlog).
- **Not testable on one thread.** Replacing `onSubscription` with `onStart` for the `Initial` request behaves the
  same on a single-threaded dispatcher, so no unit test fails; it only matters if the handler runs on another
  thread.
- **Tests.** Unit tests cover the reducer in any order, the pipeline (cancellation, debounce, `join_ok` during the
  wait), retries (counts, the wait after the last failure, backoff arguments, non-retryable errors) and the
  subscribe-before-fetch order. Thirteen mutations were run; all but the `onStart` one fail a test.
- **Emulator end-to-end against a local server:** live messages, one copy of the user's own message, rooms not mixed,
  a ban removes the user's messages, the `join_ok` refetch after returning from the background brings back messages
  posted meanwhile, and re-entering a room within the grace neither loses nor duplicates messages.
