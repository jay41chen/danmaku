# 0038 — Android naming conventions: a name says what the thing is and does, one action keeps one word across layers, and one word means one thing

**Status**: Accepted (2026-12-16); follow-up on one source for the account state added the same day. Android only; the server was not reviewed in this pass. Names in earlier ADRs
(0029, 0030, 0033, 0034, 0036, 0037) are left as written; the rename table below maps old names to new ones.

## Context

After the outbox work (0037) several names no longer matched what the code did, and some never had:

- `CurrentUser { Guest, Loaded(user) }` reads like an entity but is a state, and `Loaded` reads like "finished
  loading" while it means "an account is logged in". The app layer already had `SessionState.LoggedIn`.
- `SendMessageResult` only had failures left once the outbox removed `Success`, and its catch-all was
  `SendMessageResult.Error.Failure`.
- `RoomMessagesResult` is a stream of list states (each emission may carry one-shot effects), not a one-shot result.
- "pending" meant two things in the same repository: outbox records (`PendingSend`) and live messages buffered
  before history arrived (`RoomMessagesState.pending`).
- "retry" meant reloading the Room page (`RetryRequested`, `retryTrigger`) and resending a message
  (`RetrySendMessageUseCase`, `MessageRepository.retry`), while the UI already called the latter `resend`.
- Failure parents were `Failure` in `LoginResult` but `Error` in `SendMessageResult` and `CreateRoomResult`.
- Smaller drift: one use case used `execute()` while 18 used `run()`; one mapper was `toModel()` while the others are
  `toMessage()`, `toRoom()`; `LoginUiState.isLoading` meant "request in flight"; `RoomApi` and `AuthApi` were public
  while the other Retrofit interfaces were internal.

## Decision

### Rules

| Kind | Rule |
|---|---|
| Sealed state types | End with `State` or `Status` (`AccountState`, `RoomMessagesState`, `PendingSendStatus`, `SubmitStatus`). |
| One-shot results | `XxxResult` with `Success` plus failures; the sealed parent of the failures is `Failure`, and the catch-all carrying an `ApiError` is `Other`. |
| Failure-only types | `XxxError` (`SendError`), catch-all `Other`. |
| Failure words | `Failure` inside results, `Error` in UI state (`RoomContent.Error`), `Failed` for status transitions (`PendingSendStatus.Failed`, `RoomMessagesState.Failed`). |
| One action, one word | The same word from UI method → reducer message → command → use case → repository: reloading the Room page is `reload`, resending one message is `resend`. `send` stays `send` even though it now enqueues and returns; the KDoc says so. |
| One word, one meaning | Check for collisions before adding a name. "pending" now only means the outbox. |
| Conventions | Use cases expose `execute()` (was `run()` until 2026-12-28, see "`run()` becomes `execute()`" below); DTO mappers are `toXxx()`; Retrofit interfaces and their providers are `internal` to the data module, and so are the DTOs and their mappers. |

General principles (name says behaviour, one action one word, one word one meaning) are also in the author's global
assistant instructions; this ADR holds the project-specific rules.

### Rename table

| Old | New |
|---|---|
| `CurrentUser { Guest, Loaded(user) }` | `AccountState { Guest, LoggedIn(user) }` |
| `UserRepository.currentUser`, `ObserveCurrentUserUseCase` | `accountState`, `ObserveAccountStateUseCase` |
| `RoomMsg.UserChanged(user)`, `onUserChanged` | `RoomMsg.AccountChanged(accountState)`, `onAccountChanged` |
| `RoomViewModel.pendingSendsOfCurrentUser()` | `pendingSendsOfCurrentAccount()` |
| `SendMessageResult { Error { InvalidContent, RateLimited, RoomNotFound, Failure(error) } }` | `SendError { InvalidContent, RateLimited, RoomNotFound, Other(error) }` |
| `toSendMessageResult()` | `toSendError()` |
| `RoomMessagesResult { Success, NotFound, Failure }` | `RoomMessagesState { Loaded, NotFound, Failed }` |
| data-internal `RoomMessagesState(result, hiddenUserIds, pending)` | `MessageListState(result, hiddenUserIds, buffered)` |
| `CreateRoomResult.Error { InvalidName, LimitReached, Failure(error) }` | `CreateRoomResult.Failure { InvalidName, LimitReached, Other(error) }` |
| `RoomViewModel.retry()`, `RoomMsg.RetryRequested`, `retryTrigger` | `reload()`, `ReloadRequested`, `reloadTrigger` |
| `RetrySendMessageUseCase`, `MessageRepository.retry(key)` | `ResendMessageUseCase`, `resend(key)` |
| `localSends` | `sentEvents` |
| `CreateRoomUseCase.execute()` | `run()` |
| `UserResponse.toModel()` | `toUser()` |
| `LoginUiState.isLoading` | `isSubmitting` |
| `RoomViewModel.dispatch`'s `pendingCommands` | `commandsToRun` |
| `RoomApi`, `AuthApi` (public) | `internal` |

`RoomViewModel.uiState` also had its three source collectors extracted into `launchSourcesIntoReducer()`, so the
`channelFlow` body reads as "start the sources, then forward the state".

## Alternatives considered

- **Leave names and rely on KDoc.** The KDoc was mostly accurate, but readers meet names first, and several names
  pointed the wrong way (`Loaded`, two meanings of "pending" and "retry").
- **`beforeHistory` or `before` instead of `buffered`.** `beforeHistory` is long; `before` reads badly next to the
  reducer's `previous` parameter (`previous.before`). `buffered` says what the list does.
- **Keep `pending` for the buffered messages.** It would keep two meanings of "pending" inside `MessageRepositoryImpl`.
- **Rename `send` to `enqueue`.** It describes the new mechanics but breaks the one-word chain from the UI's
  `send()`; the user's intent is still "send".
- **Put the project rules in a committed `CLAUDE.md`.** It would duplicate this ADR and add another public file to
  keep in sync; the local instructions point here instead.
- **Rewrite old ADRs with the new names.** ADRs record decisions as they were made; the table above is the bridge.

## Consequences

- Pure renames: test counts were unchanged after every batch (data 368, domain 11, app 212) and `assembleDebug`
  passed; a Judge checked the diff for behaviour changes and found none.
- Hilt kept generated classes for the old names; `./gradlew :app:clean` was needed after renames that touch injected
  types.
- The server was not reviewed.

## Follow-up: one source for the account state (2026-12-16)

"Is anyone logged in" had two APIs derived from the same `AccountLocalDataSource.current`:
`AuthRepository.isLoggedIn` (used only by `MainViewModel`) and `UserRepository.accountState`. The rule
"account → user id" was also written three times (`RoomViewModel`, `ObserveRoomMessagesUseCase`, `RoomReducer`).

| Change | Why |
|---|---|
| Deleted `AuthRepository.isLoggedIn` and `ObserveLoggedInUseCase`; `MainViewModel` maps `ObserveAccountStateUseCase` to `SessionState` | One question, one API. `SessionState` stays because the app shell also needs `Loading` (DataStore not read yet). |
| `SessionState.LoggedOut` → `Guest` | Same word as `AccountState.Guest`. |
| `val AccountState.userId: Long?` in domain, used by the three call sites | The mapping lives in one place; a new account state is handled once. |
| `LoginUiState.isLoggedIn` → `loginSucceeded` | It is a one-shot "this request succeeded" flag, not "is anyone logged in". The `LoginRoute` callback `onLoggedIn` became `onLoginSucceeded`, so the chain reads `loginSucceeded` → `onLoginSucceeded` → `NavEvent.LoginSucceeded`. |

Behaviour is unchanged: switching from account A to B now reaches `MainViewModel` as a new value, but both map to
`SessionState.LoggedIn` and the `StateFlow` drops the equal value, so `NavEvent.SessionChanged` is not sent again.

Considered and not done: the Room screen subscribes to the account state in three places. When the identity changes
inside a room (a guest logs in from the room, or the active account expires), the sender id, send button and outbox
rows switch immediately, while the message list switches only after the new identity's history GET returns. Until
then it shows the previous identity's view, which differs only in shadow-banned messages. A single subscription in
the ViewModel would not remove this gap (the GET still takes a round trip); hiding the gap means either delaying
the send button or clearing the list to `Loading`, both worse for the common case where the two lists are identical.
Recorded in the ROADMAP backlog: clear the list on identity change once content depends on identity (e.g. private
rooms) or devices are shared between people.

## Follow-up: `run()` becomes `execute()` (2026-12-28)

This reverses one row of the rename table. Kotlin has a built-in scope function `run` on every type, so
`loginUseCase.run { ... }` compiles and never calls the use case.

- **`operator fun invoke()`**, which the official architecture guide uses, was considered. It avoids the collision too,
  but `loginUseCase(username, password)` looks like a plain function call and hides which method runs.
- **DTOs and their mappers are now `internal`.** The app module could import the server's JSON types without the
  compiler objecting. Nothing did.
- **`RoomResult` now follows the one-shot result rule**: `NotFound` and `Other(error)` are both `Failure`.

## Follow-up: one entry point for user input (2026-12-28)

Every ViewModel now takes user input through `onIntent(intent: XxxIntent)`. Before, the login screen did this and the
other five had one public method per action.

This reverses two decisions of [ADR 0036](0036-android-room-mvi-reducer.md): that the UI keeps calling methods, and that
a single entry for the Room screen was not worth it. The facts it listed still hold: the official guidance uses method
calls, and behaviour does not change. The reason to switch anyway is consistency. The ViewModel receives what the user
did and decides itself what to do with it, and all screens are written the same way instead of two.

- An intent is named after what the user did: `XxxClicked`, `XxxChanged`, `XxxSelected`, or `XxxRequested` when no click
  is involved (scrolling). What the screen or a component reports is in the past tense: `Launched`, `ExpiredLoginShown`,
  `CaptchaFailed`. The verb is still the one used down the chain: `ResendClicked` → `RoomCommand.ResendPending` → `resend`.
- `RoomIntent` is a subtype of the reducer's `RoomMsg`, so there is one list and no mapping. Messages from data sources
  are `RoomMsg` only and cannot be sent through `onIntent`.
- `NavEvent` stays separate: it is input to the navigation reducer, not to a screen.
- Small composables keep their own callbacks; only the top composable of a screen knows the intents.
