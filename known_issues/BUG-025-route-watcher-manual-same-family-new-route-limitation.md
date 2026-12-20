# BUG-025 - Same-family new route started manually in Google Maps is not detected by the route-end watcher

- **Status:** OPEN (limitation recorded 2026-12-19 during the assistant v2 follow-up A9 implementation)
- **Found by:** A-ROUTE implementation + production review of `plans/plan-for-review.md` item A9
- **Date:** 2026-12-19

## Description

Plan A9 requires `RouteStatusService` to end a started route only on positive signals: arrival within a radius of the destination, a guidance notification removed after it was seen, a new route, or the 4 h TTL. The navdata hub (`NavGuidanceHub`/`NavigationStateStore`) exposes no route identifier and no dedicated new-route event. When the driver starts a different route to the same destination/waypoint family manually in Google Maps while the app-tracked route is active, the watcher cannot positively observe a replacement route and will not emit a route-ended/replaced event for it. Arrival-radius, notification-removed, TTL and a new route recorded through the app (`RouteStarter`) remain implemented signals.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteStatusService.kt` (route identity/signals)
- `app/src/main/kotlin/com/bydmate/app/agent/nav/NavigationStateStore.kt` / `navdata` hub (no route id or new-route event exposed)

## Expected behavior

A manual same-family route replacement in the configured navigator would be detected like an app-started replacement (positive new-route signal, per plan A9).

## Actual behavior

Not detectable with the current navdata surface; documented as a known limitation of A9. No correctness harm for the common cases (arrival, notification removal, TTL, app-started new route) which stay positive-signal only; silence never ends a route.

## Impact

Low: a stale tracked route may persist until arrival radius/notification removal/TTL instead of being replaced immediately; never produces a false "route ended" from silence alone.

## Reproduction

Start navigation via BYDMate (Google Maps), then manually start a new route to the same destination/family with the same active guidance family; observe no immediate route-replaced event for the manual replacement (the app-started route state persists until a positive signal or TTL).
