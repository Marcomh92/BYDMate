# BUG-037 - RouteStatusService pop racing add_stop leaves watched route stale (spurious cancelled event)

- **Status:** FIXED (2026-12-22)
- **Found by:** plan-author review of the round-1 review follow-up
- **Date:** 2026-12-21

## Description

In `assistant/services/RouteStatusService.kt`, a native stop pop (`NativeStopProgress`) racing a concurrent `add_stop` abort can leave the watcher's `watched` route in its pre-pop state while the stored state is pop+append. The tick's `sameRoute` / `isLegAdvance` checks then read false and the watcher emits a spurious `route ended: cancelled` event although the route continues. `sameRoute` itself is untouched by this issue; the suggested fix is to re-base `watched` after a pop.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteStatusService.kt` (pop handling and the `sameRoute` / `isLegAdvance` comparisons against the watched route)

## Expected behavior

After a pop, the watcher's watched route is re-based to the popped route before any `sameRoute` / `isLegAdvance` comparison, so a concurrent `add_stop` append is recognised as the same continuing route and no route-ended event fires.

## Actual behavior

The watched route can stay pre-pop while the store holds pop+append; the comparisons fail and a spurious "route ended: cancelled" event is emitted for a route that is still active.

## Impact

Low: pre-existing race requiring a pop and a concurrent `add_stop` abort in the same tick window; user-visible effect is one false cancelled event (reflected in route status/history), not a lost plan. Deferred by the round-2 review; not fixed in round 2.

## Reproduction

Deterministic reproduction needs a watcher tick in which `NativeStopProgress` pops an intermediate stop while an `add_stop` abort lands concurrently; re-check `RouteStatusService` pop/`sameRoute` handling when touching that code.

## Resolution

FIXED 2026-12-22 in `RouteStatusService.kt`: after a native pop, `progressNativeStops` re-bases `watched` to the popped route under `planLock`; the same re-base now also covers LEGS advance (append and relaunch shapes via `reBaseAfterAdvance`/`isAdvancedContinuation`, identity compared by routing text + label) so a concurrent add_stop is recognized as the continuing route. Covered by `RoutePlanWatcherNativePopAddStopTest` and `RouteStackIntegrationTest` (append + relaunch interleavings pass in the full suite: 11,917 tests, only the 21 documented Windows baseline failures).
