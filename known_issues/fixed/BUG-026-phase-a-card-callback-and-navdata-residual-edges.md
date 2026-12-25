# BUG-026 - Phase A card callback and navdata-only route-end residual edge cases

- **Status:** FIXED 2026-12-24 - item 3 FIXED (2026-12-20, round-3 D2); items 1-2 FIXED 2026-12-24 (production readiness W-20a; see Resolution). All items closed.
- **Found by:** `03-reviewer` dedicated test review of Phase A (INT-A) additions
- **Date:** 2026-12-20

## Description

Three low-severity residual edge cases noted while reviewing the Phase A attach-reconciliation and route-watcher tests; none violates the Phase A acceptance criteria or existing tests, and none was observed on a car.

1. `CardWindow.hideCard` cannot cancel an already-posted `showCard` while it is waiting on the main looper (`CardWindow.kt:139-143`, `:153-161`, `:226-238`). If the Stage drops a pending card (supersede/session end/close) before the main thread runs the posted `showLocked`, the posted show can still attach the card. The Stage ignores the stale `Attached` callback via its show token, so the dropped card is never recorded as shown, but the surface could briefly (or, without a later show/hide, leave) attach a card the Stage no longer tracks.
2. `Stage.closeByDriver` returns early when `visible == null` (`Stage.kt:299-306`), so it does not drop a lone `pendingShow` candidate. Driver dismissal is only reachable from a visible card in production (close control / Cancel button), where `visible != null`; the pending-only branch is therefore unreachable from current UI paths, but asymmetric with `closeForPick`/`close_card`.
3. `RouteStatusService.watchNavdataRoute` / `endNavdataRoute` (`RouteStatusService.kt:387-412`, the navdata-only lane for routes started outside the app) has no 4 h ceiling or guidance-family filter: hub idle after guidance ends the navdata-only route (with `arrived` only when GAODE arrive was seen). The A9 positive-signal rule was implemented for app-started routes; the external navdata-only lane keeps its pre-existing hub-idle behavior. **FIXED (2026-12-20):** the driver-started lane now ends on the same positive signals — arrival maneuver, notification removal + 10 s grace, parked 5 min (silent), or `STALE_ROUTE_MS` 10 min without a hub update (silent) — with last-known facts marked stale in between (`RouteStatusService.watchNavdataRoute`, `NavGuidanceHub.reportedRoute`/`forgetRoute`). Items 1–2 remain OPEN above.

## Location

- `app/src/main/kotlin/com/bydmate/app/ui/assistant/CardWindow.kt`
- `app/src/main/kotlin/com/bydmate/app/assistant/stage/Stage.kt`
- `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteStatusService.kt`

## Expected behavior

A pending show dropped before its posted main-thread attach should be fully cancelled so the surface cannot attach an untracked card; pending-only driver close should behave consistently if it ever becomes reachable; an externally started navdata-only route should respect the same bounded-lifetime/family rules if product wants that lane treated like app-started routes.

## Actual behavior

As described in the three items above. No test fails and no Phase A requirement is broken; the test review classified these as production notes (no Critical/High/Medium).

## Impact

Low. Each requires a timing/UI-path edge (a pending card dropped before the main looper processes its post, a driver close invoked with no visible card, or an externally started route whose hub guidance ends); the common paths have positive test coverage.

## Reproduction

- Item 1: start a card show on an off-main Stage thread with the main looper blocked, drop/close the pending card before releasing the looper, then observe the surface attaching the dropped card without a Stage `Shown` event.
- Item 2: call `Stage.closeByDriver()` with only a pending candidate and no visible card (not reachable via current UI).
- Item 3: start guidance outside BYDMate (navdata-only lane), end hub guidance without an arrival maneuver, and observe the navdata-only route end event/absence of 4 h TTL/family filter.

## Resolution (2026-12-24, W-20a)

Item 1 fixed with a posted-show token in `ui/assistant/CardWindow.kt` (an unclaimed/cancelled posted show attaches nothing). Item 2 fixed in `assistant/stage/Stage.kt`: `closeByDriver` now drops a lone `pendingShow` as closed-by-driver even with no visible card. Item 3 was already fixed 2026-12-20 (see item 3 above).
