# BUG-032 - Below-HOUSE single-candidate coordinates keep their precision stamp downstream

- **Status:** OPEN (recorded 2026-12-21 during the assistant car-test fixes close-out; accepted U3b trade-off; scope widened 2026-12-21 in the review follow-up — see below)
- **Found by:** Wave C contract §5.3; U-R final review
- **Date:** 2026-12-21

## Description

`PortTypes.kt` was read-only for the Wave C contract work, so a below-HOUSE single-candidate `RouteDestination.Coordinates` resolution keeps its coordinates, and downstream consumers can still stamp/carry them as HOUSE precision (resolved coordinate anchors are stamped HOUSE in `assistant/services/RouteAnchorPrecision.kt`; slot routing uses the coordinates-first fallback for non-Google navigators). The accepted trade-off: a single geocode candidate is used as-is rather than discarded, pinned by `GeocodePrecisionTest`/`RouteAnchorPrecisionTest`. The stricter fix needs the frozen `PortTypes` contract to carry match precision on the `Coordinates` destination itself.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/ports/PortTypes.kt` (`RouteDestination` contract, frozen for Wave C)
- `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteStarter.kt`, `app/src/main/kotlin/com/bydmate/app/assistant/services/GoogleRoutePlan.kt`, `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteAnchorPrecision.kt`

## Expected behavior

A below-HOUSE single candidate is either routed by address text (Google slot rule, D3.4) or explicitly marked approximate everywhere its coordinates are consumed — never silently carried as HOUSE precision.

## Actual behavior

Coordinates survive with HOUSE precision assumed downstream; only the Google slot-routing rule and the anchor precision gates bound the damage.

## Impact

Low: single-candidate results only; multiple/ambiguous results already return `multiple` instead of guessing.

## Reproduction

See `GeocodePrecisionTest` / `RouteAnchorPrecisionTest` cases for a single below-HOUSE candidate ending as `RouteDestination.Coordinates`.

## Scope widening (2026-12-21, review follow-up on commit `4172d39d`)

The shared `shouldRouteAddressByText` predicate (`assistant/ports/PortTypes.kt`) now routes **non-slot** house-number addresses with precision ≠ HOUSE by query text for Google (approximate, no coordinates, pinned by `DestinationResolverTextRoutingTest`), but the coordinates-first paths remain in scope for this issue: non-Google navigators, slot routing, and the single-candidate `RouteDestination.Coordinates` carry-over described above. The issue therefore stays OPEN for those paths; only the Google non-slot path is covered by the new text routing.
