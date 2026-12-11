# 0029 — Android: guest mode starts every launch on Home with Login as a pushed page, and the current user is a session-driven Flow in a singleton repository

**Status**: Accepted (2026-12-07). Supersedes the session/area rules of
[0027](0027-android-navigation3-and-nav-reducer.md) (the reducer itself is unchanged in spirit) and amends the
"Account-bound state" rule of [0028](0028-android-realtime-manager.md). Amended 2026-12-11 for multi-account: leaving Login is a
command from the Login page (see the amendment below), and the current user is stored with the token instead of
fetched with `/me` ([0033](0033-android-multi-account.md)).

## Context

Until now the Android app had two areas: logged out (`[Login]`) and logged in (`[Home, …]`). A session change replaced
the whole area (ADR 0027). The server lets guests read: `GET /rooms` and `GET /rooms/{id}` work without a token
(checked on an emulator against the test database), and anonymous WebSocket connections may `join` a room. Only
writes (create a room, send a message) need a login. The web client already works this way.

Two problems followed once guests could see Home:

- **Navigation.** "Logged out" no longer means "every screen is gone". Login must open only when an action needs it
  and return the user to where they were, or to the page they were trying to open.
- **Who is the current user.** Home called `GET /me` itself in its ViewModel. A guest has no token, so Home showed an
  error. Several later features need the current user (multi-account switching U, sending messages B1), so the
  question became where that state lives.

Facts that shaped the current-user decision:

- `AuthRepository.isLoggedIn` is `token.map { it != null }` over DataStore and is **not** deduplicated: every token
  refresh emits `true` again.
- Android's state-production guide allows piping one-shot suspend calls into streams, and the data-layer guide says
  each repository is the single source of truth, which may be an in-memory cache. Neither rules out the other.
- ADR 0028 said no account-bound state goes into a `@Singleton` until U decides how to reset it (custom Hilt component
  vs session-driven Flow).

## Decision

### Navigation

| Rule | Detail |
|---|---|
| Start | Every launch starts with `[Home]`, logged in or not. |
| Login is a normal pushed page | `AppKey.Login(redirectTo: AppKey? = null)`. Back from Login returns to the previous page. |
| Opening Login | `OpenLogin` (Home's login button) pushes `Login()` only when logged out and Login is not already on top. `OpenCreateRoom` while logged out pushes `Login(redirectTo = CreateRoom)`; while logged in it pushes `CreateRoom`; while the session is loading it does nothing. |
| Pages that need a login | One list in `NavReducer` (`requiresLogin`); today only `CreateRoom`. |
| `SessionChanged(LoggedIn)` | If Login is on top, pop it and push `redirectTo` when there is one. Otherwise no change. |
| `SessionChanged(LoggedOut)` | Drop every page that needs a login and keep the rest, so the user stays where they were as a guest. Nothing dropped → no change; everything dropped → `[Home]`. |
| `SessionChanged(Loading)` | No change. |

`reduce` now takes the session as an argument: `reduce(stack, session, event)`, because commands such as
`OpenCreateRoom` depend on it. `SessionChanged` is still an idempotent state check: the conditions ("Login is on
top", "a page that needs a login is in the stack") make a repeated event a no-op. `ReduceTest` has 36 cases.

### Current user

- Domain: `CurrentUser` is `Guest`, `Loading`, `Loaded(user)` or `Failed(error)`. `UserRepository` exposes
  `currentUser: Flow<CurrentUser>` and `retry()`.
- `UserRepositoryImpl` is bound `@Singleton` and derives the state from the session:

```kotlin
combine(isLoggedIn.distinctUntilChanged(), retryCount) { loggedIn, _ -> loggedIn }
    .flatMapLatest { loggedIn -> flow { /* Guest, or Loading then Loaded/Failed from GET /me */ } }
    .shareIn(applicationScope, SharingStarted.Lazily, replay = 1)
```

| Concern | Rule |
|---|---|
| Guest | Emits `Guest` and never calls `/me`. |
| Repeated `true` from token refresh | Dropped by `distinctUntilChanged` before `flatMapLatest`, so no refetch. |
| Logout while `/me` is in flight | `flatMapLatest` cancels it; the stale result never appears. |
| Sharing | One upstream for all collectors; `replay = 1` gives late collectors the current value without a refetch. Nothing runs before the first collector. |
| `Lazily`, not `WhileSubscribed` | Upstream keeps running after the last collector leaves. Otherwise returning from the background would show `Loaded → Loading → Loaded` and call `/me` again. A test guards this. |
| Retry | `retry()` bumps `retryCount` only when the last value in `replayCache` is `Failed`; the counter makes `combine` emit again and the pipeline refetches. In other states it is a no-op. |
| Scope | A new `@ApplicationScope` `CoroutineScope(SupervisorJob() + Dispatchers.Default)`, injected through the constructor. The realtime manager of ADR 0028 will use the same scope. |
| UI | `HomeViewModel.uiState` maps `CurrentUser` to `HomeUiState` with `map` + `stateIn`. `GetCurrentUserUseCase` is removed. |
| Persistence | The user is not persisted. A cold start shows `Loading` until `/me` returns. |

This is the "session-driven Flow" option of ADR 0028, decided early for the current user only: the state is derived
from the token, so logout or a switch of token resets it without explicit reset code. ADR 0028's rule "no other
account-bound state goes into a `@Singleton`" now has this one exception. U still decides how the realtime manager's
state is reset and whether other account-bound state follows the same pattern.

## Alternatives considered

- **Keep two areas and let guests browse inside the logged-out area.** Every readable screen would exist twice or move
  between areas on login. A pushed Login with `redirectTo` matches the web client and keeps one stack.
- **Home's ViewModel derives the user itself** (`isLoggedIn.flatMapLatest { me() }` in `viewModelScope`). Allowed by
  the official guidance and needs no singleton. Not chosen because U and B1 also need the current user, and each
  screen would call `/me` again.
- **`stateIn` instead of `shareIn` in the repository.** `stateIn` needs an initial value before DataStore has been
  read: `Guest` would flash the guest UI for a logged-in user, and `Loading` would be a made-up state. The ViewModel
  provides the initial UI value instead.
- **`transform` (stable) instead of `flatMapLatest` (`@ExperimentalCoroutinesApi`).** `transform` processes values one
  at a time, so a logout during `/me` would first emit the old user. A hand-written `channelFlow` + `collectLatest`
  would only re-implement `flatMapLatest`. Now in Android and the official docs use `flatMapLatest`; it is opted in
  with `@OptIn` at the call site because it is the only use so far.
- **Retry that waits inside the flow** (after `Failed`, suspend on a retry signal and loop). The "only from `Failed`"
  rule would follow from the structure. Not chosen: re-running the pipeline from a trigger is easier to read, and a
  retry that races with a logout only emits `Guest` again.
- **Persist the user with the token** so a cold start needs no `/me`. Deferred to U, which redesigns token storage
  for several accounts.

## Consequences

- A guest's Home loads rooms without a token; `/me` is called once per login (checked on an emulator, including
  rotation and returning from the background).
- The current-user pipeline lives for the whole process once Home first collects it. That is intended.
- Failure to read DataStore (`IOException`) is not caught. It would end the shared flow in the application scope
  (crashing the app, since the scope has no exception handler), and `MainViewModel` has the same exposure. Catching it
  with `emptyPreferences()`, as the Preferences DataStore codelab does, would end the flow too, and `Lazily` never
  re-subscribes, so later logins would not be seen. Deferred to U: a "read failed" session state that the UI can
  retry by reading the file again.
- A refresh failure still turns the user into a guest silently, with no "session expired" message.
- Logging out while on a page that needs a login has no UI path today (logout is only on Home). The rule is covered by
  `ReduceTest` only.

## Amendment (2026-12-11): leaving Login is a command from the Login page

### Context

With several accounts ([0033](0033-android-multi-account.md)), a signed-in user opens Login to add another account.
The session is `LoggedIn` before, during and after that login, so:

- `SessionChanged(LoggedIn)` can no longer tell the app that a login just finished: nothing changes.
- Worse, the rule "Login on top → pop it" fires whenever `SessionChanged(LoggedIn)` is re-sent, which happens on
  rotation and after process death. An "add account" Login page would be popped the moment the device turned.
- `OpenLogin` only worked while logged out.

### Decision

| Event | Rule |
|---|---|
| `LoginSucceeded` (new) | Sent by the Login page when its state flag `isLoggedIn` becomes true (`LaunchedEffect`). If Login is on top, pop it and push `redirectTo` when there is one; otherwise (the user already left) no change. It does not look at the session: on a first login the session may still be `LoggedOut` when the event arrives. |
| `SessionChanged(LoggedIn)` | No change, always. |
| `OpenLogin` | Pushes `Login()` in any session state (it doubles as "add account"), unless a Login page is already on top. |
| `SessionChanged(LoggedOut)`, `SessionChanged(Loading)` | Unchanged. `LoggedOut` now means the last account was logged out. |

`LoginViewModel` sets `isLoggedIn = true` on success; the Login entry is popped afterwards, so the flag is never
reset. Home gets an account menu: the current username opens a list of accounts (a check on the current one, tap to
switch), "add account" (`OpenLogin`) and "log out current account".

### Alternatives considered

- **A one-off event from the ViewModel (`Channel` / `SharedFlow`).** Android's guidance is to model ViewModel events
  as state: a `SharedFlow` without replay drops an event nobody collects (for example mid-rotation), and a `Channel`
  loses one if the collector is cancelled after receiving it. A flag survives recreation and is asserted directly in
  ViewModel tests.
- **Keep deriving the exit from the session and make the add-account page special.** The reducer would need to know
  why Login was opened; the command is simpler and has one source.

### Consequences

- `ReduceTest` pins all of the above, including `LoginSucceeded` while the session is still `LoggedOut` and an
  add-account Login page surviving a re-sent `SessionChanged(LoggedIn)`; checked on an emulator with a rotation.
- Logging out one of several accounts, or switching, sends no navigation event; pages that need a login stay, since
  the next account is signed in.
