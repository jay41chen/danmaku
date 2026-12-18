# 0039 — The message history GET takes an optional token so a shadow-banned author still sees their own messages; responses to a token are never shared-cacheable

**Status**: Accepted (2026-12-18). Narrows a consequence of [0012](0012-room-moderation.md) ("a shadow ban can be
discovered").

## Context

[0012](0012-room-moderation.md) hides a banned author's messages at read time: `GET /rooms/{public_id}/messages`
excludes authors who currently hold the `banned` role, with `NOT EXISTS`. The route was public and did not know who
was asking, so it filtered the banned author out of their own view as well. A banned user who reloaded the page,
opened the room on another device or entered the room again saw all of their messages disappear. That is the
easiest way to notice a shadow ban. Android kept its own messages already on screen across refetches, but nothing
could bring them back after a fresh load.

The fix needs the server to know the viewer. Two constraints come with that:

- The route must stay readable without logging in.
- The guest response is sent with `Cache-Control: public, s-maxage=1`, so a shared cache may store it. A per-viewer
  response must never be served to someone else.

## Decision

### Server

**1. `middleware.OptionalAuth`, used only by the messages GET** (`optionalAuthGet` in `cmd/server/main.go`):

| Request | Result |
|---|---|
| No `Authorization` header | Passes as a guest (viewer 0) |
| Header present but not `Bearer`, or an empty token | `401` |
| Bearer token invalid or expired | `401` |
| Valid token | Passes with the user id in the context |

A broken or expired token is rejected rather than treated as a guest (RFC 6750 `invalid_token`). Clients refresh and
resend on `401`, so the banned author gets their own view back. As a guest, the request whose token had just expired
would filter their messages again. `bearerToken` returns package-level sentinel errors (`errMissingAuthorization`,
`errNotBearer`, `errEmptyBearerToken`), and `OptionalAuth` treats only the first as a guest. `RequireAuth` is
unchanged.

**2. The viewer exception is inside the subquery.** `MessageUseCase.History(ctx, roomPublicID, viewerID)` passes the
viewer (0 for guests) to `QueryMessage`:

```sql
WHERE m.room_id = $1
  AND NOT EXISTS (
    SELECT 1 FROM room_roles r
    WHERE r.room_id = m.room_id
      AND r.user_id = m.user_id
      AND m.user_id != $2
      AND r.role = 'banned'
  )
```

When the author is the viewer, the subquery finds no row and the message stays. Messages whose author was deleted
(`user_id IS NULL`) make `m.user_id != $2` NULL, so they also stay, as before. Viewer 0 matches no author. Filtering
still happens before `LIMIT`.

**3. Cache headers on `200`:**

| Viewer | Headers |
|---|---|
| Guest | `Cache-Control: public, s-maxage=1`, `Vary: Authorization` |
| Token holder | `Cache-Control: private, no-store`, `Vary: Authorization` |

RFC 9111 §3.5 lets a shared cache store a response to a request with `Authorization` when the response says
`public` or `s-maxage`. Keeping the guest headers on a token response would let a CDN serve the banned author's view
to everyone. Error responses keep `no-store` from 0012.

### Web client

- `apiFetch` gains `auth: "optional"`: it attaches the access token when there is one and sends no header when logged
  out. The history fetch uses it. A rejected token goes through the same refresh path as `auth: true`.
- `connection.ts` remembers the user id the last history fetch was made as (`historyViewerId`, null for a guest). On
  the WebSocket's `auth_ok`, it refetches when the authenticated user differs. This covers two gaps found in the
  browser:
  - On reload, the first history fetch went out before `/refresh` returned, as a guest.
  - Logging in inside the room never refetched.
  A token refresh for the same user does not refetch.

### Android

No change. Its interceptor already attaches the current account's token to every request, and switching accounts
refetches through `flatMapLatest`.

## Alternatives considered

- **Treat an invalid or expired token as a guest.** This is more forgiving, but it fails silently: the banned
  author's messages disappear exactly when their token has just expired, and the client never learns it should
  refresh.
- **Put the exception in the outer `WHERE` (`... OR m.user_id = $2`).** Without careful parentheses, `AND` binds
  tighter than `OR`, so this also returns the viewer's messages from other rooms. Inside the subquery it cannot leak
  out of `m.room_id = $1`.
- **A separate authenticated route for the viewer's own messages** (for example `/me/rooms/{id}/messages`), merged on
  the client. This keeps the public route untouched, but every client has to merge two lists, and the order and the
  100-message window stop matching the public view.
- **Return guest-style cache headers for every response and rely on `Vary` alone.** A cache that ignores `Vary`, or
  keys only on `Accept-Encoding` as some CDNs do by default, would then serve a per-viewer response to everyone.
- **Web: wait for bootstrap before the first history fetch.** This fixes reload only, not logging in inside the room,
  and delays the first paint by one `/refresh` round trip.
- **Web: refetch on every `auth_ok`.** This is simpler, but re-authentication after each token refresh, about once an
  hour, would trigger an extra GET for nothing.

## Consequences

![Android (left) is banned in the room and web (right) is another user: the Android message flies only on Android, is still there after leaving and re-entering the room, and never appears on the web side](../media/shadow-ban.gif)

- **A banned author now sees their own messages** after reload, on another device and after re-entering. Everyone
  else, including the room owner, sees the same filtered view as before. A third party cannot tell who is banned from
  status codes or headers. The author can still compare against a private window as a guest; that remains as 0012
  accepted.
- **Live messages are unchanged.** A banned author's POST is not broadcast, so their other devices and tabs see new
  messages only after a reload.
- **Behavior change for clients with a stale token.** A request with an expired token used to get `200` and the guest
  view. It now gets `401`, then refresh and resend. If the refresh itself fails, history does not load where it used
  to show the guest view. Android was checked end to end with a token invalidated by a server secret change: `401`, then `/refresh` `200`, then the retried GET `200`, with the banned author's messages shown.
- **If a CDN is added and ignores `Vary`**, the failure is a signed-in user getting the guest view (their own banned
  messages missing). Token responses are `no-store`, so the reverse, leaking an author's view to others, cannot
  happen.
- **Web keeps stale rows on identity change.** `messages.merge` only adds, so after a banned author logs out, or the
  same tab switches to another account, the author's messages stay in the list until reload. This affects only that
  tab. Tracked in ROADMAP.
- Tests: `TestOptionalAuth` (five cases), a route test that a bad token on the messages GET returns `401`,
  `TestQueryMessageViewerSeesOwnBannedMessages` (including the viewer's message in another room and a NULL author),
  handler tests for both header sets, and `TestHistoryPassesViewerID`. Mutations of `OptionalAuth`, the SQL condition
  and the route wiring each turned a test red.
