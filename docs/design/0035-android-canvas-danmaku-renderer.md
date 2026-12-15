# 0035 — Android: a second danmaku renderer on one `Canvas` driven by a frame clock, behind a constant; launch decisions are shared, and the per-item `Text` renderer stays the default

**Status**: Accepted (2026-12-15). Follows [0034](0034-android-flying-danmaku.md), which listed "one `Canvas` with a
frame clock" as a not-chosen alternative kept for a later comparison (B4b).

## Context

[0034](0034-android-flying-danmaku.md) draws each flying item as its own `Text` with an `Animatable` and moves it
in `graphicsLayer`. The usual alternative for many moving items is to draw them all in one `Canvas` and compute
every position from a shared frame time. B4b builds that version so the two can be compared, and as practice with
the frame clock (`withFrameMillis`) and `DrawScope.drawText`.

Constraints:

- The lane rules, the stale-queue drop, hidden-user filtering and the `onLaunched(id)` contract must stay the same
  in both renderers. Copying that logic into a second stage would let the two drift apart.
- The lane math needs a launch time per item. In the `Text` version it is `SystemClock.uptimeMillis()`, and the
  `Animatable` runs on its own clock. In a `Canvas` version, the position is computed from the frame time, so the
  launch time must use the same clock.
- No measured comparison is possible on the development machine. The emulator uses software rendering, and in one
  run it reported 97% janky frames while screenshots were being taken. Those numbers say nothing about a device.

## Decision

| Part | Decision |
|---|---|
| Shared launch logic | A plain class `DanmakuLauncher(laneCount)`, held in `remember(laneCount)`, decides for each queued item whether it is stale, hidden, already flying or dropped, and which lane it goes into. Both stages call it. It takes `laneTimeMillis`: the `Text` stage passes `SystemClock.uptimeMillis()`, and the `Canvas` stage passes the frame time from `withFrameMillis { it }`. |
| Switch | `const val USE_CANVAS_DANMAKU` in `DanmakuStage.kt` picks the stage in `RoomRoute`. It is `false`: the `Text` renderer from 0034 stays the default. |
| Position | Pure functions in `DanmakuLanes.kt`: `danmakuX(W, w, start, now) = W − (now − start) · (W + w) / T` and `isDanmakuFinished(start, now) = now ≥ start + T`. At exactly `T` the item is at `x = −w`, fully off screen. |
| State | `flying: SnapshotStateList<CanvasDanmaku(launch, TextLayoutResult)>` and `frameMillis: MutableLongState`. The text layout is measured once at launch and reused for every frame. |
| Frame clock | `hasFlying = derivedStateOf { flying.isNotEmpty() }`; `LaunchedEffect(hasFlying) { while (flying.isNotEmpty()) withFrameMillis { frame -> frameMillis = frame; flying.removeAll(finished) } }`. The loop only runs while something is flying, and it requests no frames in an idle room. |
| Where removal happens | Inside the `withFrameMillis` callback, not in draw. The callback runs before that frame's layout and draw, so the draw always sees the new time and the cleaned list. Writing state during draw would invalidate the draw again, and removing from the list while draw iterates it would throw `ConcurrentModificationException`. |
| Draw | One `Canvas` reads `frameMillis` inside the draw lambda, so a new frame time only redraws and never recomposes. For each item: `x` from `danmakuX`, `y` centred in its lane, `drawText(layout)`. The user's own items also get `drawRoundRect` with a 1 dp `Stroke`, the same 6 dp corner (`SelfCornerRadius`, shared with the `Text` stage) and the text shifted by the same horizontal padding the launcher measured. |

## Alternatives considered

- **Make the `Canvas` version the default.** There is no measurement showing it is faster here (see Context), and
  with at most 6 lanes only about a dozen items fly at once. The `Text` version had two review rounds. It also keeps
  a node per item, so per-item interaction (tap to reply or report) or per-item effects would be a modifier there,
  while the `Canvas` needs manual hit-testing.
- **A second copy of the launch logic in the `Canvas` stage.** It is quicker, but the two copies of the lane and
  stale rules would drift.
- **Launch with `SystemClock` in the `Canvas` stage too.** The draw position comes from the frame clock, whose time
  base is implementation-defined, so lane checks and drawn positions could disagree.
- **Remove finished items in the draw lambda.** See "Where removal happens".
- **An always-running `while (true) { withFrameMillis { } }`.** This is the simplest loop, but it wakes every frame
  in an idle room and redraws the `Canvas`. A test framework also never sees the main thread as idle while something
  requests frames.
- **`snapshotFlow { flying.isNotEmpty() }.first { it }` inside the loop to wait for work.** It behaves the same and
  never recomposes, but it needs a nested loop and the exact semantics of `first`. The community examples found for
  this pattern key the effect on the condition instead. No official preference was found.
- **`if (hasFlying) { LaunchedEffect(Unit) { while (true) … } }`.** It is equivalent, but the loop never ends by
  itself; it relies on leaving the composition.

## Consequences

- `DanmakuLauncher` has unit tests (fresh, stale, hidden, already flying, dedupe, full lanes, own-message width),
  and `danmakuX` / `isDanmakuFinished` have boundary tests. The `Canvas` stage has no automated test, because
  there are no Compose UI tests.
- Extracting the launcher changed two details of the `Text` renderer. The set of handled ids now resets when the lane
  count changes, because the launcher is keyed on it, so an item still in the queue could be judged again. And one
  launch time is used per batch instead of per item. Both are accepted.
- Emulator E2E with the constant set to `true`:
  - a message flies once and disappears;
  - an own message has its outline with the text inside;
  - history does not fly;
  - a 15-message burst fills lanes top-down without overlap;
  - a 98-character message is drawn in full;
  - a ban removes the user's items within about 1 s;
  - finished items are removed;
  - rotation and backgrounding do not crash;
  - no `ConcurrentModificationException`;
  - an idle room renders 0 frames over 5 s, and the next message restarts the clock.
- Accepted limitations (tracked in the ROADMAP's known issues), on top of those in 0034:
  - If the stage width changes mid-flight without recreating the Activity, flying items follow the new width and
    jump. The `Text` version finishes on its old path.
  - The two stages' launch effects still share about 25 near-identical lines.
  - A `Stroke` is centred on the path, so the outline extends about 0.5 dp beyond the `border()` of the `Text`
    version.
- No performance comparison was made between the two renderers.
