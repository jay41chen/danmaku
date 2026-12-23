# 0041 — The message history GET pages with message-id cursors (`after` / `before`) that must name a message in the room

**Status**: Accepted (2026-12-22). Updated 2026-12-22: no caller yet. Updated 2026-12-23: a `Has-More` header replaces the length rule (see Updates).

## Context

`GET /rooms/{public_id}/messages` returned only the newest 100 messages (`ORDER BY id DESC LIMIT 100`, reversed to
oldest → newest). A client that reconnects after a gap could not ask for "what I missed", and nothing older than the
newest 100 was reachable. M13 (catching up after a `resync`) needs the first; scrolling up needs the second.

The roadmap had planned `?since=<time>` for the catch-up, because the deferred-resync flag
([0020](0020-redis-blackhole-gray-failure.md) Fix 2) already records the time of the first failed `PUBLISH`, and
assumed a new `(room_id, created_at)` index.

Measured on the local test database (Postgres 17, MacBook Air M1; relative numbers only):

- Two sessions inserting at the same time: the session that took the smaller id committed later. A query with
  `id > <the larger id>` issued between the two commits never returns the smaller one.
- With 2 million messages, `id > X ORDER BY id ASC LIMIT 100` used an index and read 10 pages whether X was the first
  message or the 150th from the end (0.37–0.43 ms vs 0.33–0.35 ms over six warm runs each). For a room of 100
  messages spread among 2 million rows of another room, the `after`, `before` and newest queries all used
  `messages_room_id_id_idx` (0.43 / 0.99 / 1.03 ms); in a table where one room held every row, the planner used
  `messages_pkey` with a room filter instead, which discards nothing there. The cursor check
  (`SELECT EXISTS ... WHERE id = $1 AND room_id = $2`) was an index-only scan on `messages_room_id_id_idx`.
- B-tree depth (`pageinspect`): `messages_room_id_id_idx` went from 3 to 4 levels between 2 million and 20 million
  rows.

## Decision

**1. Cursors are message ids.**

| Request | Rows | SQL | Response |
|---|---|---|---|
| no parameters | newest 100 | `ORDER BY m.id DESC LIMIT 100`, reversed | oldest → newest (unchanged) |
| `?after=X` | the 100 immediately after X | `m.id > X ORDER BY m.id ASC LIMIT 100` | oldest → newest, no reverse |
| `?before=X` | the 100 immediately before X | `m.id < X ORDER BY m.id DESC LIMIT 100`, reversed | oldest → newest |

All three share one SQL prefix (the `LEFT JOIN users` and the shadow-ban `NOT EXISTS` subquery with the viewer
exception from [0039](0039-history-get-optional-auth.md)), so the filter is identical and still runs before `LIMIT`.
The three statements are fixed constants; there is no `($3 = 0 OR ...)` optional condition.

**2. The response stays a bare JSON array.** A page of exactly 100 means "ask again" with the newest id (`after`) or
the oldest id (`before`); fewer than 100 means the end. This is exact because filtering happens before `LIMIT`, so a
page is always filled with visible messages. The cost is at most one extra request that returns `[]` when the
remainder is a multiple of 100.

**3. Validation, in the handler before the use case:** `after` and `before` are mutually exclusive; each must be a
positive base-10 integer in canonical form (`strconv.FormatInt(n, 10) == v`, so `+5`, `005`, empty and whitespace are
rejected). Anything else is `400 invalid_cursor`. A malformed cursor is 400 even if the room doesn't exist.

**4. The cursor must be a message in this room.** After the room lookup (a missing or deleted room is still `404`),
the use case checks `MessageInRoom(room, id)`; if false, `400 invalid_cursor` (`model.ErrCursorNotInRoom`). So:

| Cursor | Result |
|---|---|
| `after` = the room's newest message | `[]` |
| `before` = the room's first message | `[]` |
| an id that doesn't exist, or belongs to another room | `400 invalid_cursor` |

This turns the likeliest client bug, a cursor left over from the previous room, into a loud error. Without it,
`after` with such an id (ids are global, so it can exceed every id in the new room) returns `[]` and the client
believes it is caught up; `before` returns the newest 100. The check has no race because production code never
deletes messages (the only `DELETE FROM messages` is in the load-test tool, for its own rooms).

**5. No new index.** The existing `messages_room_id_id_idx (room_id, id)` and the primary key serve all three queries
and the cursor check. [0040](0040-concurrent-index-migrations.md) is therefore not exercised by this change.

**6. Accepted limitation: id order is not commit order.** The id is taken from the sequence at `INSERT`; the row is
visible to others only at `COMMIT`, and the message transaction also writes the idempotency key
([0037](0037-post-idempotency-key-and-android-outbox.md)). A message with a smaller id that commits after a larger one
was already delivered can fall behind an `after` cursor and is never returned by later `after` requests. A plain
refresh (no cursor) brings it back while it is still within the newest 100. Delivery is best effort
([0018](0018-redis-restart-best-effort-resync.md)), and the window is two near-simultaneous posts committing in
reverse order.

`HistoryCursor` is a direction (`HistoryNewest`, the zero value, / `HistoryAfter` / `HistoryBefore`) plus an id, so
"both `after` and `before`" can't be represented, and the use case doesn't depend on the handler's validation to
know which one is set. It lives in `model`, next to `RoomCursor` and `RoleCursor`, so the handler does not depend on the use
case package ([0009](0009-consumer-side-interfaces.md)). The `invalid_cursor` code is the same one the room list uses
for a bad page token, with the same meaning.

## Alternatives considered

- **`?since=<time>`** (the roadmap's plan). The time would come from the resync flag, which is the app server's
  `time.Now()`, while `created_at` is the database's `now()`: two clocks compared. `created_at` can tie, so it needs a
  tiebreaker like the room list's `(created_at, public_id)`. `now()` is the transaction start, so it has the same
  commit-order gap. It needs a new index. Its one advantage, a single value in one `resync` frame for every viewer,
  doesn't matter because each client already knows the last id it has. Time-based paging may come back with replay
  (danmaku bound to a video timeline).
- **`ORDER BY id DESC LIMIT 100` for `after`.** Returns the newest 100 after X, leaving a hole in the middle when more
  than 100 were missed.
- **`before` returned newest → oldest** (straight from SQL). Two orders on one endpoint; the client would have to know
  which parameter it sent before merging.
- **A `{messages, has_more}` envelope.** Matches the room list and removes the extra empty request, but both clients
  read a bare array, and the length rule is already exact.
- **Both parameters together as a range (`after < id < before`).** A possible gap-filling use, but no client needs it.
  Rejecting now and allowing later breaks no one; the reverse could.
- **Interpreting any cursor literally** (an id beyond the newest gives `[]` for `after` and the newest 100 for
  `before`). Correct as answers to the literal question, and no extra query, but a stale cursor fails silently.
- **Comparing the cursor with the room's max id.** An extra query with a race (a message may commit between the check
  and the response), and it catches only "too large", not "too small" or "another room".
- **Accepting `+5` / `005`.** Same value, several URLs for one page; rejected for the same "strict first" reason.

## Consequences

- Clients can catch up after a gap and scroll back. Neither client uses the parameters yet (see Update). Requests without parameters behave exactly as before.
- Each request with a cursor costs one extra primary-key lookup.
- If messages can ever be deleted, a client's cursor may point at a deleted message and get 400; the rule would need
  revisiting then.
- `MessageInRoom` ignores shadow bans: a guest holding the id of a banned author's message gets 200 instead of 400 and
  learns that the id exists in the room. No content is exposed. Listed in the roadmap backlog.
- Guest responses with a cursor are cached like the rest (`public, s-maxage=1`).

## Update (2026-12-22): `resync` catch-up dropped; the parameters stay

M13 planned to catch up after a `resync` with `after=<last received id>`. It was dropped, because a client cannot
tell where the gap began:

- A deferred `resync` is published only after the next successful publish, so the first message after recovery
  arrives before the `resync`. The largest id in the list is already past the gap.
- When only one server fails to publish, other servers' messages keep arriving and sit inside the gap, so "the n-th
  message before the `resync`" misses messages too.
- Ids come from one sequence for all rooms, so jumps in a room's ids are normal and say nothing about a gap.

An exact start would have to come from the server in the `resync` frame, and the rebuild path records only a time,
not an id. That cost does not fit best-effort delivery ([0018](0018-redis-restart-best-effort-resync.md)), so
clients keep fetching the newest 100 after a `resync`.

`after` and `before` stay. `before` is for scrolling up; `after` may serve catching up after a reconnect, where the
last id received before the disconnect may be an exact cursor (not verified). Both are in the roadmap backlog. Until
then the parameters have no caller.

## Update (2026-12-23): the server says whether there is more, in a `Has-More` header

This replaces the rule in Decision 2 that fewer than 100 messages means the end. While planning scroll-up on Android,
the first caller of `before`, that rule turned out to put the server's page size into every client. If the page size
were ever lowered, an installed app would take the first full page for the last one and hide older messages without
any error.

Every 200 response now carries `Has-More: true` or `false`: whether more visible messages exist beyond this page in the
direction asked (older without a cursor and for `before`, newer for `after`). The store reads one row more than the
page and drops it, as the room list does. Shadow-ban filtering still runs before `LIMIT`, so hidden messages never make
it `true`. The header is listed in `Access-Control-Expose-Headers` so that web clients can read it.

The body is still a bare array, so existing clients are unaffected. A client that doesn't see the header (an older
server) treats only an empty page as the end.

- **`{messages, has_more}` in the body** would match the room list and is what a new endpoint should do, but the web
  client and installed Android apps parse an array and would break.
- **Only "an empty page is the end", without a header.** No server change, but one extra request at the end, and in a
  small room on every visit.
