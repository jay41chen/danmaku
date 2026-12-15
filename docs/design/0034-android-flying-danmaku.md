# 0034 — Android: flying danmaku; the message reducer returns state plus one-shot effects that are never stored in state, and the ViewModel turns them into a queue the stage acknowledges

**Status**: Accepted (2026-12-14). Extends the reducer from [0030](0030-android-room-message-pipeline.md) and
[0032](0032-android-room-message-catch-up.md): `applyMessageEvent` now returns `MessageUpdate(state, effects)`.

## Context

The web client already has a danmaku layer: live messages fly right to left across a band of lanes. Its rules are
in `client/src/realtime/danmaku.ts`:

- Every item takes the same 8 s to cross the band, so longer text moves faster.
- An item goes into the lowest lane where it neither overlaps the previous item on entry nor catches up with it
  before leaving. Only the last item of each lane needs to be checked.
- When every lane is full, other people's messages are dropped. The user's own message is forced into the lane
  that started earliest and is drawn with an outline.
- Only live messages fly: WebSocket `message` frames and the user's own POST response. History and resync
  fetches go to the list only. Each id flies once.
- When a user is hidden, their flying items disappear.
- Nothing launches while the tab is hidden.

The Android message list is a `scan` over events ([0030](0030-android-room-message-pipeline.md)) that emits the
whole list each time. Flying needs a different kind of data: "this event added this message, launch it once". Two
problems shaped the design:

- **One-shot data inside accumulated state gets re-emitted.** The first version put `newLive: List<Message>` on
  `RoomMessagesResult.Success`, which is the `scan` accumulator. Several reducer branches return `previous`
  unchanged: a message from a hidden user, or a failed history fetch while a list is shown. `scan` emits that
  state again, so the last `newLive` came out a second time and the same message would fly twice. Each such
  branch would have had to remember to clear it.
- **Removal was inferred.** The stage removed flying items whose id was no longer in `messages`. That rule was
  not written anywhere: a reader of the stage could not tell that "missing from the list" means "hidden".

There is also a delivery problem between the ViewModel and the UI. `uiState` is a `StateFlow`. A reader only sees
the latest value, so two emissions within one frame can collapse into one. Before the room detail arrives,
`combine` also keeps only the latest message emission.

## Decision

### The reducer returns effects next to the state

```kotlin
sealed interface DanmakuEffect {
    data class Launch(val message: Message) : DanmakuEffect
    data class RemoveUser(val userId: Long) : DanmakuEffect
}
internal data class MessageUpdate(val state: RoomMessagesState, val effects: List<DanmakuEffect>)
```

| Event | Effects |
|---|---|
| `Received` / `Sent` adding a **new** id to an existing list | `[Launch(message)]` |
| Same id already in the list (own message via POST and WS) | `[]`; the first copy is kept |
| Hidden user's message, or a message arriving before the list exists (`pending`) | `[]` |
| `HistoryLoaded` (including flushing `pending`), `HistoryFailed` | `[]` |
| `UserHidden(userId)` | `[RemoveUser(userId)]` |

The repository's `scan` accumulates `MessageUpdate` and attaches `update.effects` to the emitted `Success`. The
state never holds effects, so `MessageUpdate(previous, emptyList())` cannot repeat old ones. `Sent` and
`Received` share one helper, `addLiveMessage`.

### The ViewModel reduces effects into UI state

- `observeRoomMessages.run(publicId).onEach(::applyDanmakuEffects)` sits **before** `combine`, so every emission
  is seen. The `stateIn` reader conflates, and `combine` drops emissions that arrive before the room detail.
- There is one `MutableStateFlow<DanmakuQueue(toLaunch: List<QueuedDanmaku>, hiddenUserIds: Set<Long>)>`, changed
  only through `update {}`:
  - `Launch` appends `QueuedDanmaku(message, clock.millis())`.
  - `RemoveUser` removes that user's queued messages and adds them to `hiddenUserIds` in a **single** update. There
    is never a moment where the set has the user but the queue still holds their message.
- The stage calls `onLaunched(id)` for every item it handles, whether it flew, was dropped because the lanes were
  full, or was stale. The ViewModel then removes it. This is the official "UI events as state" pattern
  (developer.android.com, UI events: "ViewModel events should always result in a UI state update").

### The stage

- There is one `Text` per flying item, wrapped in `key(message.id)`, so its state follows the message and not its
  position in the loop.
- Motion:
  - `remember { Animatable(stageWidthPx) }` holds the position.
  - `LaunchedEffect(Unit)` runs `animateTo(-widthPx, tween(8000, LinearEasing))` and then calls `onFinished`.
  - The position is applied in `Modifier.graphicsLayer { translationX; translationY }`. The lambda form reads the
    value in the draw phase, so a frame only recomposites the layer: no recomposition and no relayout. The official
    graphics-modifiers page recommends the lambda version for animations.
- The stage uses `clipToBounds()`.
- `wrapContentWidth(unbounded = true)` is the first modifier, so text wider than the band is measured and drawn at
  full width. The clip only hides the part outside the band at that moment.
- Widths are measured with `rememberTextMeasurer()` (stable since Compose UI 1.3). For the user's own message the
  width adds the horizontal padding; the border takes no layout space.
- `canPlace` and `pickLane` are a direct port of the web functions and are unit-tested.
- Lane count: `floor(0.3 × available height / 32.dp)`, clamped to 2..6.
  - The height is measured with `BoxWithConstraints` **before** `imePadding`, so opening the keyboard does not
    change the lane count.
  - The launch effect is keyed on `laneCount` so that it never uses an old lane list.
- A queued item older than 3 s is dropped but still acknowledged. This is the counterpart of the web's "don't
  launch while hidden": the room ViewModel stays alive while Login is pushed on top.
  - The 3 s limit is longer than the 1.5–3 s effect-to-launch latency seen on the emulator under jank.
  - The current time comes from the ViewModel's injected `Clock` (`nowMillis`), the same source as the enqueue
    time.

## Alternatives considered

- **`newLive` on `Success`, with each branch clearing it.** This works, but correctness depends on every branch
  that returns `previous` remembering to clear it. It was replaced by effects that are not part of the state.
- **Diffing old and new lists in the ViewModel.** This needs no data-layer change, but messages brought in by a
  resync refetch would fly, which breaks "only live messages fly".
- **A `Channel` or `SharedFlow` of launch events.** This is the obvious event bus. The official guidance advises
  against it: when the producer outlives the consumer, delivery is not guaranteed. A message received just as the
  Activity is recreated could be taken from the channel and then lost.
- **`hiddenUserIds` on `Success` for explicit removal.** This is the same per-emission data stored in
  accumulated state, with the same stale re-emission problem.
- **`newLiveIds: Set<Long>` pointing into `messages`.** It makes "subset of the list" structural, but the
  ViewModel must look messages up again. It also does not fix the stale re-emission.
- **One `Canvas` with a `withFrameNanos` clock and `drawText`.** This is cheaper with hundreds of items. With at
  most 6 lanes there are only about a dozen items at once, and per-item `Animatable` uses standard Compose APIs.
  It was later built as a second renderer behind a constant; see [0035](0035-android-canvas-danmaku-renderer.md).
- **`Modifier.offset { }` instead of `graphicsLayer`.** It is also a deferred read, but in the layout phase:
  every frame would re-place the item and redraw it.
- **`WindowSizeClass` for the lane count.** It needs the new `material3-adaptive` dependency. Measuring the
  available height covers both portrait and landscape.
- **Measuring after `imePadding`.** The lane count then changed while the keyboard animated. This was tested on
  the emulator; the misses first blamed on it turned out to be jank latency and test-harness artefacts. The
  remaining concern was a launch effect holding an old lane list, which keying on `laneCount` fixes.

## Consequences

- The reducer's result type changed. Tests that compared whole `Success` objects now compare `.messages`; the
  effects have their own tests (`effects_*`, `state_neverContainsEffects`, and a repository test for the emitted
  `Launch`).
- The stage has no automated test, because there are no Compose UI tests. It was checked by emulator E2E runs:
  - another user's message and the user's own message (outlined) each fly once;
  - history does not fly;
  - a burst fills lanes top-down with no overlap and drops the rest;
  - hiding a user removes their flying items within about 1 s;
  - rotation and backgrounding do not crash;
  - a 78-character message is drawn in full;
  - returning from Login does not launch the backlog.
- Accepted limitations (tracked in the ROADMAP's known issues):
  - Flying items are lost on rotation, because the list is held in `remember`.
  - Messages that arrive before a room's history loads do not fly.
  - The system animator duration scale changes the flight time, while lane math assumes 8 s.
  - A resize without Activity recreation resets lane bookkeeping.
  - Under jank, the lane model's start time can be earlier than the real first frame.
  - Long messages move fast, the same as on the web.
  - At font scales of about 1.4× and above, a 32.dp lane clips text vertically.
- Before the clean build, one emulator crash (`NoSuchMethodError` in Hilt-generated code) came from a stale
  incremental D8 build after `Clock` was added to the ViewModel constructor. `:app:clean` fixed it, and no code
  change was needed.
