# BUG-001 — `confirmPaneTaskIdLocked` adopts the first task of a package without validating display or windowing mode

- **Status**: OPEN
- **Reported**: 2026-12-10 (phase-3 production review, round 3)
- **Area**: `app/src/main/kotlin/com/bydmate/app/split/SplitSessionManager.kt` — `confirmPaneTaskIdLocked`
- **Severity**: Low (narrow; requires the same package to own a second task)

## Symptom

The confirming poll accepts the first `getTaskState(pkg)` result whose `taskId != -1`, with no check
that the task is freeform and on the split display. When the package also owns a task elsewhere
(e.g. the same navigator projected to the cluster), the session can adopt that task id instead of
the pane's task. `setTaskBounds` / `setFocusedTask` on the wrong id are silent no-ops, which is the
"panes left behind the backdrop (black backdrop + pill)" state documented in `SplitSessionManager`.

## Context

The tracked launch path (`LaunchFreeform.launchFreeform`) now validates the id it reports (freeform
on the target `displayId`) and reports `0` when the package-level MRU query is ambiguous, so the
caller falls back to this poll. That validation is therefore only as good as the poll it falls back
to.

## Suggested fix

Apply the same validation inside `confirmPaneTaskIdLocked`: accept a candidate only when
`findTaskState(pkg)` / `taskModeState(taskId)` reports `displayId == DISPLAY_SPLIT` and
`windowingMode == WINDOWING_FREEFORM`, and keep polling until the deadline otherwise. Treat a
validated candidate as `PaneRestore.Placed`; a deadline expiry stays `Failed` as today.

## Notes

- Not a blocker for the phase-3 on-car pass: the common case (one task per package) is unaffected.
- Pre-existing behaviour, not introduced by phase 3; flagged by the round-3 reviewer.
