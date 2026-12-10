# 0025 — Android auth: refresh tokens in two OkHttp interceptors with one single-flight lock, and let the stored session drive navigation through a nested login graph

**Status**: Accepted (2026-12-02). Session-driven navigation partially superseded by
[0027](0027-android-navigation3-and-nav-reducer.md) (Navigation 3 and a navigation reducer); token refresh unchanged.

## Context

The Android client (Kotlin, Compose, Hilt, Retrofit/OkHttp, DataStore) logs in against the existing auth API: a
JWT access token (1 hour) and an opaque refresh token with rotation and duplicate-use detection (see ADR 0004). Using
a rotated-out refresh token a second time is treated as theft, and the server revokes **every** session of that user.

Constraints this created on the client:

- Several requests can hit an expired access token at once. If each of them calls `/refresh` with the same refresh
  token, every call after the first one is a duplicate use, and the user is logged out everywhere.
- OkHttp's `Interceptor` and `Authenticator` are synchronous APIs running on OkHttp's own threads, while the token
  store (DataStore) and the refresh call are `suspend` functions.
- `expires_in` is relative. It is converted to an absolute time (`expiresAtMillis`, injected `java.time.Clock`) when
  the response arrives. A fixed offset in the device clock cancels out, because the same clock both computes and
  later compares the deadline. The server's 401 stays the final authority.
- The app must show Login or Home based on whether a token is stored, including after a restart, after logout, and
  after a refresh fails in the background.

## Decision

### Token refresh

| Piece | Behavior |
|---|---|
| Two clients | `@TokenClient` (renamed `@UnauthClient` on 2026-12-10, when `/ping` started using it too) is a plain `OkHttpClient` used by `/refresh` and `/logout`. `@ApiClient` = `tokenClient.newBuilder()` + interceptors + **its own `Dispatcher()`**. The connection pool stays shared. |
| Interceptor order on `@ApiClient` | Outer `UnauthorizedRetryInterceptor`, inner `AccessTokenInterceptor`. |
| `AccessTokenInterceptor` | Reads the stored token (`runBlocking`, only here at the synchronous boundary), and if `expiresAt - now <= 60 s` refreshes first. If the refresh returns nothing, it still sends the old token and lets the server decide. Attaches `Authorization: Bearer …`. |
| `UnauthorizedRetryInterceptor` | On a 401, asks for a refresh using the access token that the failed request carried. If a new token comes back, it closes the 401 response and calls `proceed` once more, which re-runs the inner interceptor and picks up the new token. At most one retry. |
| `TokenSessionManager` (`@Singleton`, one `kotlinx.coroutines.sync.Mutex`) | `refresh(failedAccessToken)`, under the lock: no stored token → null; stored access token differs from the failed one → someone already refreshed, return the stored one without calling `/refresh`; otherwise call `/refresh`. Success → save. 401 → clear the stored token (logged out). Any other failure (503, network) → null **without** clearing. |
| `logout()` | Takes the same lock, reads the token, **clears it locally first**, then calls `/logout` with the refresh token it read. The result of `/logout` is ignored. |
| Errors | `safeApiCall` maps HTTP and IO failures to a shared `ApiError` (`Unauthorized`, `RateLimited(retryAfter)`, `Unavailable`, `NetworkError`, `Other(code)`) inside `ApiResult<out T>`, and rethrows `CancellationException`. |

Why the separate `@TokenClient`: the Mutex is not reentrant. If `/refresh` went through the interceptors, a 401 from
`/refresh` would enter `refresh()` again while the same coroutine held the lock, and wait on itself forever. It also
keeps proactive refresh from rotating the token after a `/logout` body was already built with the old refresh token,
which would leave the new refresh token valid on the server after the device logged out.

Why its own `Dispatcher`: `newBuilder()` shares the dispatcher, which allows 5 concurrent async calls per host.
Retrofit `suspend` calls are `enqueue`d, so the interceptors block dispatcher threads in `runBlocking` while waiting for
the lock or for `/refresh`. With 5 or more calls needing a refresh, every per-host slot is held by a blocked call,
`/refresh` (same host) never leaves the queue, and with the default `callTimeout` of 0 nothing ever times out.
`NetworkModuleDispatcherTest` drives 8 concurrent calls through the real `NetworkModule` wiring. It passes in under
1 s with the fix and times out without the `ApiClient` dispatcher.

Why logout clears first: coroutine cancellation is an exception at the next suspension point. With "call `/logout`,
then clear", a logout whose coroutine is cancelled while `/logout` is in flight (the screen that started it goes away)
never reaches `clear()`, and the token stays on the device. Doing it under the refresh lock means an in-flight
refresh finishes saving its new token before logout reads, so the newest refresh token is the one revoked and nothing
is saved back after the clear.

### Session-driven navigation

- `AuthRepository.isLoggedIn: Flow<Boolean>` (stored token present). `:domain` exposes `kotlinx-coroutines-core` as
  `api` because `Flow` is part of its interface. ViewModels reach it only through use cases.
- `MainViewModel.session = isLoggedIn.map { … }.stateIn(viewModelScope, Lazily, Loading)`. `Loading` means "not read
  yet". An initial `LoggedOut` would flash the login screen on every cold start of a logged-in user.
- `MainActivity` shows a spinner while `Loading`, otherwise one `DanmakuNavHost(session)`.
- One `NavHost` holds `Home` and a nested graph `navigation<AuthGraph>(startDestination = Login)`. This is the
  official conditional-navigation pattern, with the login flow as a nested graph.
- The start destination is computed once (`remember { session.destination() }`).
- A `LaunchedEffect(session)` sends later changes, such as login, logout, or a refresh that cleared the token, to the
  same mapping. If the current destination's hierarchy already contains the target, it does nothing. This keeps it
  idempotent across cold start, rotation and state restore. Otherwise it navigates with
  `popUpTo(graph.id) { inclusive = true }`, which empties the back stack and so clears the previous screen's
  ViewModel.
- Home loads the user through `/me` itself. An offline cold start therefore lands on Home with a retry, not on Login.

## Alternatives considered

- **OkHttp `Authenticator` for the 401 path** (commit `826ce00`): it only sees 401s, so proactive refresh needed a
  second mechanism anyway. Both paths now live in interceptors that share one `TokenSessionManager`.
- **Refresh in each repository call**: easy to forget for a new API, and spreads the lock and retry logic.
- **Caching the token in a `StateFlow` to avoid `runBlocking`**: startup race before the first value, needs an app
  scope, and becomes a second copy of the stored token.
- **Clearing the token on every refresh failure**: a 503 from `/refresh` would log the user out. Only a 401 clears.
- **Dropping the old token when proactive refresh fails**: turns a temporary `/refresh` outage into 401s and logouts
  while the old token is still valid.
- **A top-level `when(session)` choosing between `LoginRoute()` and the Home `NavHost`** (commit `5613500`, replaced in
  `9bd311b`): Login was no longer a back stack entry, so `hiltViewModel()` scoped `LoginViewModel` to the Activity.
  After logout, the login form still held the previous user's username and password. Clearing the fields on success
  or adding a custom `ViewModelStoreOwner` would treat the symptom, and a composition-scoped owner would also be
  cleared on rotation.
- **Navigating from a "logged in" flag inside `LoginViewModel`** (the earlier 1e approach): a lasting state used as a
  one-time event fires again when the screen comes back.
- **Sharing one `Dispatcher` and giving only `@TokenClient` a new one**: `newBuilder()` copies the dispatcher
  reference, so `@ApiClient` would share the new one. The `@ApiClient` side is the one that must change.

## Consequences

- An interceptor waiting for a refresh holds an OkHttp thread. Requests that need a new token queue behind one
  `/refresh`.
- `/logout` is best-effort. When it fails, or is cancelled because Home's entry is popped right after the local clear,
  the refresh token stays valid on the server until it expires. The device no longer has it.
- If `/refresh` succeeds but saving the new token fails (disk error), the device keeps the rotated-out refresh token,
  and its next use is treated as a duplicate: the user is logged out. Accepted as rare.
- A corrupted auth DataStore file is replaced with empty preferences (logged out) instead of crashing on every launch.
- Cold start shows the session spinner, then Home's own loading state, before the username appears.
- The navigation behavior (back stack, ViewModel clearing, rotation) was verified on an emulator, not by automated UI
  tests. Those would need Robolectric or Compose UI test dependencies.
