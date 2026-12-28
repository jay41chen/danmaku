# 0036 — Android: the Room screen keeps one state and a pure reducer that returns state plus commands; the UI still calls methods, and only this screen changes

**Status**: Accepted (2026-12-15); the "UI entry" decision was superseded on 2026-12-28 by the last section of
[0038](0038-android-naming-conventions.md): all screens now use one `onIntent`. Builds on [0034](0034-android-flying-danmaku.md), whose message reducer already
returns `(state, effects)`.

## Context

`RoomViewModel` had grown four pieces of mutable state that the rules had to keep consistent:

- `_form: MutableStateFlow<RoomForm>` (input, `isSending`, `sendError`);
- `_danmaku: MutableStateFlow<DanmakuQueue>` (launch queue and hidden user ids, kept together so a `RemoveUser`
  changes both in one `update`);
- `sendingJob: Job?`, the double-send guard;
- a `content` `StateFlow` (`Lazily`) and the current-user flow, combined with the two above into `uiState`
  (`WhileSubscribed(5000)`).

The rules were spread across `onInputChange`, `send`, `retry`, `onLaunched` and `applyDanmakuEffects`. `send()`
built a temporary `RoomUiState` from `_form`, `content.value` and `uiState.value` to reuse `sendEnabled`, and set
`isSending = true` inside `launch { }`, so a second tap in that gap had to be stopped by `sendingJob`.

Two pure reducers already existed: `NavReducer` (app) and `MessageListReducer` (data, `(state, effects)` from 0034).
The question was whether to move screens to MVI (a sealed intent, one state, one reducer).

Official guidance checked on 2026-12-15:

- Architecture recommendations (updated 2026-12-07): "ViewModels expose UI state using the observer pattern and
  receive actions from the UI through method calls."
- The UI events page has the UI call ViewModel functions. Now in Android's `ForYouViewModel` exposes methods and
  several `StateFlow`s, with no sealed intent.
- State production (updated 2026-05-14): "Don't launch asynchronous operations in the init block"; "When possible,
  initialize the state production pipeline lazily."

## Decision

| Part | Decision |
|---|---|
| Scope | Only the Room screen. Home, Login and CreateRoom keep methods plus `update {}`; they have one or two flows and no async result that changes several fields. |
| State | One `_state: MutableStateFlow<RoomUiState>`. `RoomUiState` stays flat, so the 41 existing `RoomViewModelTest` cases run unchanged as a regression suite. `RoomForm`, `DanmakuQueue`, `_form`, `_danmaku`, `sendingJob` and `applyDanmakuEffects` are removed. |
| Messages | `RoomMsg`: `InputChanged`, `SendRequested`, `SendFinished(result)`, `RetryRequested`, `ContentChanged`, `UserChanged`, `DanmakuEffects(effects, atMillis)`, `Launched(id)`. UI actions, external flows and async results are all messages. |
| Reducer | `reduceRoom(state, msg): RoomUpdate(state, commands)` in `RoomReducer.kt`, a pure function: one `when` with a line per message, each delegating to a private extension on `RoomUiState`. Danmaku effects are folded through `applyEffect(state, effect)`. |
| Commands | `RoomCommand.SendMessage(content)` and `Reload`. The reducer never does IO. |
| Guards in the reducer | `SendRequested` reuses `sendEnabled` and sets `isSending = true` in the same step, so a second tap is a no-op without a `Job`. `RetryRequested` only acts on `Error` and sets `content = Loading` itself, so a second tap is ignored. |
| `dispatch` | Calls `reduceRoom(it, msg)` inside `_state.update { }`, stores the commands in a local `var` with `=`, and runs them after `update` returns. `update` may re-run its lambda when `compareAndSet` fails, so the lambda only computes; assigning (not appending) keeps only the committed run's commands. `SendMessage` launches `sendMessage.run` and dispatches `SendFinished`; `Reload` bumps `retryTrigger`. |
| UI entry | Public methods stay (`onInputChange`, `send`, `retry`, `onLaunched`, `nowMillis`), each a one-line `dispatch`. `RoomRoute` and `RoomScreen` are unchanged. |
| Sources | `uiState = channelFlow { collect content → ContentChanged; collect current user → UserChanged; forward _state }.stateIn(Lazily)`. Content is still `retryTrigger.flatMapLatest { loadContent() }`, and danmaku effects are still dispatched in `onEach` upstream of `combine`, stamped with the injected `Clock`. |
| Files | Before the change, `RoomRoute.kt` (372 lines) was split into `RoomMessageList.kt`, `RoomComposer.kt` and `DanmakuBand.kt` with no behaviour change, in its own commit. |

## Alternatives considered

- **MVI for every screen.** The official recommendation and Now in Android use method calls; the smaller screens
  have nothing that a reducer would simplify.
- **Keep the Room screen as it was.** It worked and was tested, but each new rule meant finding which flow to update
  and keeping guards that read several sources in step.
- **A single `onAction(RoomIntent)` entry for the UI.** It is the textbook MVI shape, but it goes against the official
  "method calls" guidance and would change `RoomRoute`, `RoomScreen` and every test, for no behaviour gain. The
  methods are now one line each.
- **A nested state (`RoomUiState(form, danmaku, content, …)`).** Clearer grouping, but every test and the screen
  would change at the same time as the logic, losing the unchanged regression suite.
- **`reduce(state)` as a method on each message (polymorphic dispatch, no `when`).** Messages would depend on the
  state type and the rules would be spread over eight classes; the exhaustive `when` also makes the compiler flag a
  new message that is not handled.
- **Run side effects in the reducer, or inside the `update` lambda.** Not pure, not testable without coroutines, and
  a re-run lambda would send twice.
- **Read `_state.value`, reduce outside `update`, then `update { newState }`.** Works today because every caller is
  on the main thread, but it relies on that; another dispatch between read and write would be overwritten.
- **Leave `RetryRequested` to wait for `ContentChanged(Loading)` from the flow.** The content stays `Error` until the
  flow restarts, so a second tap issues a second `Reload`.

## Consequences

- `RoomReducerTest` (23 cases) tests the rules without coroutines or fakes. The 41 `RoomViewModelTest` cases were not
  edited and pass; 175 unit tests pass in total.
- Emulator E2E (9 checks) passed: send, double-tap send, another account's message flying, ban removing a user's
  items, send error and the 100-character limit, retry from the error screen (one GET for a double tap), rotation and
  back, and backgrounding for more than 10 s without a reload. The double-tap check is weak, because two `adb` taps
  are about 100 ms apart; the race itself is covered by the reducer tests.
- Behaviour changes, all accepted:
  - `uiState` used to be `WhileSubscribed(5000)` over a `Lazily` content flow; now the whole pipeline is `Lazily`.
    The current-user flow stays collected for the ViewModel's life. Its upstream is an in-memory singleton, so the
    cost is negligible, and an account switch while in the background now shows immediately.
  - Content can now arrive before the current user. Until the user arrives, `availability` is `Unavailable` and send
    is disabled, as before.
  - A double tap on retry triggers one reload instead of possibly two.
- Known limitations (tracked in the ROADMAP's known issues):
  - On retry the reducer sets `Loading` before `flatMapLatest` cancels the old load. If the old message flow emits in
    that one dispatcher turn, the screen can show Loading → Error → Loading. The final state is correct.
  - A comment in `RoomViewModelTest` still says "content uses Lazily"; the test itself is right.
- Every action now takes a loop (`send()` → `SendRequested` → `SendMessage` → `SendFinished`), and there are two more
  types (`RoomMsg`, `RoomCommand`).
