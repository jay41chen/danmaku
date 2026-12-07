# 0027 — Android: Navigation 3 with an app-owned back stack, and every navigation change goes through one pure reducer

**Status**: Accepted (2026-12-04). Supersedes the "Session-driven navigation" part of
[0025](0025-android-auth-refresh-and-session-navigation.md). The logged-out area, the cold-start page and the
`SessionChanged` rules are superseded by [0029](0029-android-guest-mode-and-current-user.md) (guest mode); the
reducer approach is unchanged.

## Context

ADR 0025 used Navigation 2: one `NavHost` with `Home` and a nested `AuthGraph`, and a `LaunchedEffect(session)` that
navigated with `popUpTo(graph.id) { inclusive = true }` unless the current destination's hierarchy already contained
the target. Three problems showed up when the room detail screen was added:

- **Rotation on a room screen.** `LaunchedEffect(session)` runs again after rotation with the same session. The guard
  only knew about `Home`, so a user on `Room` would be sent back to `Home`. Fixing it in Navigation 2 meant wrapping
  every logged-in screen in another nested graph (a `MainGraph`) just so the hierarchy check would match. The
  navigation rules lived in graph structure and in a command API (`navigate`, `popUpTo`), not in data the app could
  inspect.
- **Double tap on the room screen's back arrow.** The first tap popped `Room`; the second ran before the screen left
  composition and popped `Home`. The back stack became empty and `NavDisplay` crashed.
- **Double tap on a room in the list** pushed the same room twice.

Navigation 3 (`androidx.navigation3`) has been stable since 1.0 (2025-11), and Now in Android migrated to it in
2025-12. In Navigation 3 the app owns the back stack as an observable list and `NavDisplay` renders it, so the
navigation state can be computed by ordinary code and tested without Android.

Lifecycle constraints that the design has to respect:

- `ViewModelStoreNavEntryDecorator` clears an entry's ViewModels only in `onPop`, which runs when the key has been
  removed from the back stack **and** has left composition. Swapping between two `NavDisplay`s, or rendering the login
  screen outside the back stack, would leave the old ViewModels alive (in 0025's first version this left the previous
  user's credentials in the login form).
- `NavDisplay` handles system back only while there is a previous entry (`NavigationEventHandler.kt`). At the root,
  `onBack` is not called and the Activity finishes. So system back can never empty the stack; only app code can.
- The official conditional-navigation recipe keeps the login state in the Activity (`rememberSaveable`) and changes
  it from buttons. It has no example of a session that changes from outside (a background refresh failing and
  clearing the token), so that bridge has to be written by the app.

## Decision

### Navigation 3, one back stack

- `AppKey` is a sealed `@Serializable` `NavKey`: `Login`, `Home`, `Room(publicId)`. Every subtype needs its own
  `@Serializable`.
- One back stack for both areas: the logged-out area is `[Login]`, the logged-in area starts with `Home`.
- The back stack is created with `rememberSerializable(NavBackStackSerializer(AppKey.serializer()))`, so it survives
  rotation and process death. The official `rememberNavBackStack` was not used because it returns
  `NavBackStack<NavKey>`, not `NavBackStack<AppKey>`.
- The first page is chosen once from the session on cold start (`[Home]` or `[Login]`).
- Entry decorators: saveable state holder and ViewModelStore, so each entry has its own `rememberSaveable` state and
  its own ViewModels (`hiltViewModel()` is scoped to the entry).
- Dependencies: `navigation3` 1.2.2 and `lifecycle-viewmodel-navigation3`; `navigation-compose` removed.

### Navigation as a reducer

```kotlin
sealed interface NavEvent {
    data class OpenRoom(val publicId: String) : NavEvent
    data object Back : NavEvent
    data class SessionChanged(val session: SessionState) : NavEvent
}

internal fun reduce(stack: List<AppKey>, event: NavEvent): List<AppKey>?   // null = no change
```

- `DanmakuNavHost` has one local `onEvent(event)`: `reduce(backStack, event)?.let { clear(); addAll(it) }`. It is the
  only code that writes the back stack.
- Entries are declared in `EntryProviderScope<AppKey>.appEntries(onEvent)`. They receive `onEvent` and never the back
  stack, so a screen can only send events.
- `LaunchedEffect(session)` sends `SessionChanged(session)`; `NavDisplay.onBack` and the room screen's back arrow send
  `Back`; Home sends `OpenRoom(id)`.
- `clear()` + `addAll()` run in the same main-thread callback, so composition only sees the final list. Entries that
  are in both lists (for example `Home` when opening a room) are not popped and keep their ViewModel and scroll
  position (checked on an emulator).

Rules:

| Event | Kind | Rule |
|---|---|---|
| `Back` | command | Drop the last entry; with one entry left, no change. |
| `OpenRoom(id)` | command | Push `Room(id)` only when `Home` is on top; otherwise no change. |
| `SessionChanged(s)` | state check | Make the area match the session (table below). Must be idempotent: the same session is sent again after rotation and state restore. |

| Session \ current area | Logged out `[Login]` | Logged in `[Home, …]` |
|---|---|---|
| `Loading` | no change | no change |
| `LoggedOut` | no change | → `[Login]` |
| `LoggedIn` | → `[Home]` | no change |

The double taps are now invariants of `reduce`: the second `Back` sees one entry and does nothing; the second
`OpenRoom` sees `Room` on top and does nothing. Replacing the whole area on a session change empties the old area,
so its entries are popped and their ViewModels cleared.

`reduce` is a pure function; `ReduceTest` covers 16 cases, including the idempotency of `SessionChanged` for every
session and area.

## Alternatives considered

- **Stay on Navigation 2 and add a `MainGraph`**: fixes rotation, but the rule stays implicit in graph nesting, and
  every new logged-in screen has to remember to sit inside the right graph. Navigation 2 is also the previous
  generation.
- **Two `NavDisplay`s, one per area, switched by `if (session)`**: entries of the area that leaves composition are not
  removed from a back stack, so `onPop` does not run and their ViewModels are not cleared.
- **Two Activities (login and main)**: the official guidance is single-activity, and the session can change from the
  background while the main Activity is open.
- **`dropUnlessResumed` around each navigation callback** (what the official recipe uses): it drops taps while the
  entry is not `RESUMED`, which covers the double taps. It was rejected as the main fix because the rules would be
  spread across callbacks, `Back` would still be able to empty the stack from any code path that skips the wrapper,
  and its block is not composable, so it cannot wrap an entry's content. With the reducer rules above there is no
  case left for it to handle.
- **An event queue (`Channel`) in front of the back stack**: a queue orders events but does not drop the duplicates,
  which is the actual problem. The official architecture guidance also advises against `Channel` for one-off UI
  events.
- **A reducer for every screen's state**: screens with a single source of changes already update their state with
  `_uiState.update {}` in the ViewModel. A reducer pays off for state with several sources and invariants, which
  navigation has (user taps, system back, session changes from the background). Login double-submit stays a
  ViewModel guard (`buttonEnabled`), because it is the screen's own action, not navigation.

## Consequences

- `OpenRoom only from Home` is a screen-specific rule inside the reducer. It is right while `Home` is the only place
  that opens a room. When more screens can open more destinations, the plan is: generalize to `Navigate(key)`, keep
  only generic invariants in `reduce` (never pop the last entry, no duplicate key on top, session areas), split
  entries per feature module as `EntryProviderScope` extensions, and use `dropUnlessResumed` at callbacks for
  per-screen tap protection. Multiple back stacks (bottom tabs), deep links and adaptive layouts (`SceneStrategy`)
  are not handled yet.
- An empty back stack would be treated as the logged-in area by `SessionChanged`. It is unreachable today (the initial
  stack is non-empty and `Back` keeps the last entry); code that removes arbitrary entries would have to handle it.
- The login form's input is lost after process death (`LoginViewModel` has no `SavedStateHandle`). Same as before the
  migration.
- Navigation behavior on a device (rotation, process death, back at root, ViewModel clearing, double taps) was
  verified manually on an emulator, not by automated UI tests.
