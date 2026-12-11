# 0033 — Android: several signed-in accounts in one list, the first is current; every request and refresh is bound to one account, and memory is the source of truth with disk as a backup

**Status**: Accepted (2026-12-11). Amends [0025](0025-android-auth-refresh-and-session-navigation.md) (token
storage and the refresh entry point) and [0029](0029-android-guest-mode-and-current-user.md) (the current user is
stored, not fetched; see 0029's amendment for navigation).

## Context

The app stored one token in Preferences DataStore. Multi-account switching needs several tokens at once, which
raises problems a single token never had:

- **A request can outlive the account it was sent for.** A request sent with A's token can come back `401` after the
  user switched to B. `refresh(failedAccessToken)` compared the failed token with the *stored* one; with B stored they
  differed, so it returned B's token as "already refreshed", and the retry went out as B. The server accepted it:
  A's request silently ran as B.
- **A refresh can outlive the account too.** If A is logged out while its refresh is waiting, writing the new token
  back must not add A to the list again; and writing it back must not overwrite a switch made in the meantime.
- **The current user was fetched with `/me` after every login.** It needed `CurrentUser.Loading`, and a cold start
  waited for the network before showing a name.
- **Reading the file could crash the app.** An `IOException` from DataStore was caught in one flow
  (`currentUser`) but not in `isLoggedIn` (collected by `MainViewModel` at cold start), the account list or
  `logout()`. Each would crash. A review also showed that a "read failed" state shown as `Loading` would be a full-screen
  spinner forever, because `MainActivity` shows only a spinner while the session is `Loading`.
- **Login depended on the disk.** A failed write turned a successful `/login` into an error.

The server already lets one WebSocket change user (`Hub.Authenticate`, ADR 0028), so the socket needs no new
protocol.

## Decision

### Storage

| Item | Rule |
|---|---|
| Model | `StoredAccount(user, token)`: the user from the `/login` response is stored with the token, so `/me` is no longer called. `AuthApi.me` and `AuthRepository.me()` are removed. |
| Order | One list, most recently used first. **The first element is the current account**; there is no separate active id, so a switch is one atomic write. |
| File | A typed DataStore (`accounts.json`, kotlinx.serialization through a private surrogate; a corrupt file resets to an empty list). `androidx.datastore:datastore` replaces the Preferences artifact at the same version. |
| Source of truth | `AccountLocalDataSource` (singleton) keeps the list in a `MutableStateFlow<List<StoredAccount>?>`, `null` until the first load. The load runs once on the application scope; an `IOException` gives an empty list (the user is a guest). |
| Writes | `update(transform)` waits for the load, applies the transform to memory atomically, then writes the latest snapshot under a write mutex. A failed disk write is logged without content and swallowed: memory stays the truth for this process. |
| Rules | Four pure functions in `AccountList.kt`, passed to `update { }`: `addOrMoveToFront` (login; same user id replaces the old entry), `moveToFront` (switch), `removeAccount` (logout, or refresh rejected), `replaceToken` (refresh write-back; order kept; an unknown id leaves the list unchanged, so a logged-out account is never added back). `removeAccount` is the shared step of the first two. |
| Old data | Not migrated: users log in again once. The old `auth.preferences_pb` (which still held a valid refresh token) is deleted best-effort at startup. |

### Requests and refresh

| Item | Rule |
|---|---|
| Tag | `AccessTokenInterceptor` attaches `AccountTag(userId)` with the header. A request that already carries a tag (a retry) uses **that** account's token; if the account is gone it goes out without `Authorization`, never as the current account. |
| 401 retry | `UnauthorizedRetryInterceptor` reads the tag and the failed token from `response.request`, calls `refresh(userId, failedAccessToken)`, and retries `chain.request()` with the tag added. It does not resend `response.request` itself: that copy carries headers added by OkHttp's bridge (e.g. `Accept-Encoding`), which would turn off transparent gzip. |
| `refresh(userId, failedAccessToken)` | Under the one mutex shared with `logout()`: account missing → `null`, no request; stored access token differs from the failed one → return the stored token (someone refreshed while we waited), no request; otherwise `/refresh` with **that account's** refresh token. Success → `replaceToken` for that user only. `Unauthorized` → `removeAccount` for that user only. Other errors → `null`, nothing changed. |
| Logout | Removes only the current account (locally first, then `/logout` with its refresh token). The next account in the list becomes current; an empty list means guest. |
| Realtime | When the server rejects `auth`, the manager refreshes with the **current** account's id and the token it sent. The socket's identity follows the current account (level-triggered), so after a switch `refresh(B, A's token)` returns B's stored token without a request, and `reconcile` sends `auth` with it. Switching account sends `auth` on the same socket. |

### Current user

- `CurrentUser` is `Guest` or `Loaded(user)`, derived from the first account. `Loading` and `Failed` are removed,
  together with `UserRepository.retry()` and the Home error state; a load failure is a guest, not an error.
- `UserRepository.accounts` and `AuthRepository.switchAccount(userId)` back the Home account menu (0029 amendment).
- `isLoggedIn` is "the list has a first element", deduplicated. Switching or logging out one of several accounts
  keeps it `true`, so no `SessionChanged` reaches the navigation reducer.

## Alternatives considered

- **Refresh whatever account is current.** Simpler, and wrong: the Q871 case above. The tag binds a request to the
  account it was sent for.
- **Resend `response.request` on 401.** Already tagged, but disables transparent gzip (see the table).
- **For the socket, look up the account whose access token equals the rejected one.** This was the first version.
  After a switch it found A and refreshed an account the socket no longer wanted. Using the current account matches
  the socket's level-triggered identity and the pre-change behavior.
- **A separate `activeUserId`.** Two values to keep consistent; a switch would be two writes. The order of the list
  already says it.
- **Migrate the old token.** Throwaway code for a single user; logging in once is cheaper.
- **Read failure as a session state (`Loading` or a new `StorageError`).** `Loading` shows a spinner forever on a
  cold start. `StorageError` would be a dead-end error screen, while a guest can still browse rooms. Both keep login
  coupled to the disk.
- **Disk as the only store, catching `IOException` at each reader.** Every new reader would need its own catch, and
  a failed write would still fail the login. Login and persistence are separate concerns: memory holds the session,
  the disk only backs it up.
- **An enum-driven "apply operation" function instead of four list functions.** A flag argument: the operations need
  different parameters (a whole account, a token, an id), so they would all become nullable and the compiler could no
  longer check a call.

## Consequences

- Verified on an emulator against a local server (one run, before the memory-first change): an upgrade starts as a
  guest and the old file is gone within about 15 s; a relaunch stays signed in; an "add account" Login page survives
  rotation; switching works both ways; room history, sending and realtime messages work after a switch; logging out
  twice goes to the next account, then to guest; no crash.
- The memory-first data source is covered by tests on a real file-backed DataStore (load failure, write failure,
  update before load, concurrent updates, reload) and was mutation-checked; it has not been run on a device.
- A refresh that rotates the token and then fails to reach the disk (write error, or the process dies first) leaves
  the old refresh token on disk; the next launch's refresh is then seen as duplicate use and the server revokes every
  session. This is the same risk ADR 0025 already accepts for a failed save.
- If the disk can never be read, every launch starts as a guest; logging in works for that process only.
- Known, not fixed (low probability):
  - Logging in again with an account whose refresh is in flight leaves an orphaned session on the server.
  - A stale `auth` rejection for A that arrives right after a switch to B uses the socket's one refresh, so a
    rejection of B's expired token right after it is not refreshed until the next reconnect.
  - The legacy-file cleanup ignores a possible leftover `.tmp` file.
  - On a corrupt file, the decoding exception's message may contain part of the file (tokens). Nothing logs it today.
- The account menu and the Login page's `LaunchedEffect` have no UI tests, like the rest of the app's Compose layer.
