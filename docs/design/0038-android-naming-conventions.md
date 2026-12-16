# 0038 — Android naming conventions: a name says what the thing is and does, one action keeps one word across layers, and one word means one thing

**Status**: Accepted (2026-12-16). Android only; the server was not reviewed in this pass. Names in earlier ADRs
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
| Conventions | Use cases expose `run()`; DTO mappers are `toXxx()`; Retrofit interfaces and their providers are `internal` to the data module. |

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
- Not done here: whether "logged in" should have one source (`AuthRepository.isLoggedIn` duplicates
  `UserRepository.accountState`) is the next refactor (single source of truth). The server was not reviewed.
