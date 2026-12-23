# 0045 — On Android, the message list decides where the next older page starts and which page it is waiting for

**Status**: Accepted (2026-12-23).

## Context

Scrolling up in a room loads older messages with `?before=<id>` ([0041](0041-history-id-cursor.md)), 100 at a time.
While that request runs, the list keeps changing:

- Live messages arrive. The list is capped, so each one can push the oldest message out.
- A `resync` or a reconnect refetches the newest 100 and rebuilds the list ([0032](0032-android-room-message-catch-up.md)).
- `user_hidden` removes an author's messages.
- The user goes back to the newest message, which cancels the request and trims the list.

In the first version the screen sent the id of the oldest message it showed (`LoadOlder(beforeId)`). Review found two
problems:

- **A permanent gap.** The id could be out of date by the time it was used: if the oldest messages had been trimmed in
  between, the page returned was older than the trimmed messages, which were then never requested.
- **The same page forever.** If every author in a page was hidden, the oldest displayed message didn't change, so the
  next request asked for the same page again.

## Decision

The list state is computed by one pure reducer. It now also owns paging; the screen only says "load older", without an
id.

| Name | Where | Meaning |
|---|---|---|
| `oldestFetchedId` | state | where the next page starts: the smallest id received, counted **before** hidden authors are filtered out. When the cap drops messages, it moves to the oldest one kept |
| `awaitedBeforeId` | state | the page being waited for; null unless a request is running |
| `fetchBeforeId` | reducer output, not stored | "fetch this page now", for this event only, like the danmaku effects ([0034](0034-android-flying-danmaku.md)) |

Rules:

1. **Request.** Ignored if a request is running, there is no list yet, there is nothing older, or the list is full.
   Otherwise the status becomes `Loading` and `awaitedBeforeId` and `fetchBeforeId` are both set to `oldestFetchedId`.
2. **The cap goes from 500 to 2,000 at the request, not when the page arrives.** Otherwise live messages received
   while waiting would push out the message that the page has to connect to.
3. **Result.** If it isn't the awaited page, it is ignored. If it is, `Loading` always ends, whether it succeeded or failed.
4. **A page is added only if `oldestFetchedId` is still the id it was requested with.** Otherwise it may not connect
   to the list, so it is dropped. The status goes back to `Idle` and the screen, if still near the top, asks again from the new
   position.
5. **After a failure only the retry button asks again**, not scrolling.
6. **Returning to the newest message** cancels the request, clears `awaitedBeforeId` and restores the cap of 500.

Requests for the newest page and for older pages run separately, so a `resync` doesn't cancel a page being loaded.

## Alternatives considered

- **The screen sends the id of its oldest message.** The first version; it causes both problems above.
- **Only compare the result with `oldestFetchedId`, without `awaitedBeforeId`.** If the position moved while waiting,
  the result looked like a stranger's and was ignored, so the status stayed `Loading` and paging stopped for good.
- **Two lists, older and live, joined for display.** The live list still has a cap, so when it fills up it drops messages
  in the middle of the joined list. Hiding an author and removing duplicates would have to be done twice.
- **Raise the cap when the page arrives.** Leaves the gap described in rule 2.
- **Paging 3 with Room.** A database as the single source would replace the current reducer, its catch-up rules and its
  tests, for a list that is dropped when the user leaves the room.
- **What shipped clients do** (source read 2026-12-23): in SimpleX, the Matrix Rust SDK and Stream's Android SDK, the
  loading state ends with the request. SimpleX and the Matrix SDK also drop a page whose starting position is gone.
  Rules 3 and 4 do the same.

## Consequences

- The paging rules are tested on the JVM without a screen, including a random simulation of interleaved events during
  review that found no gap, duplicate or stuck `Loading`.
- A dropped page costs one extra request.
- At 2,000 messages, scrolling up stops loading until the user returns to the newest message.
- Known limits, accepted and listed in the roadmap: if the user reaches the top right after an account change,
  before the history is back, the request is ignored and may need another scroll; the same can happen after a page
  whose authors are all hidden.
- The web client does not load older messages yet. The same rules apply there.
