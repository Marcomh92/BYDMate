# BUG-027 - Assistant v2 round-2 review findings deferred

- **Status:** OPEN (recorded 2026-12-20; round-2 reports, accepted as deferred in the round-3 tests/docs plan D2)
- **Found by:** assistant v2 round-2 reviews (services/navigation/audio)
- **Date:** 2026-12-20

## Description

Round-2 findings accepted as known residuals, not fixed in rounds 2–4.

## Items

1. **Platform Geocoder is not interruptible.** The chain's geocode calls cannot be cancelled mid-call; a slow platform geocoder can outlive its budget until it returns.
2. **Geocoder cross-check over-asks.** Ambiguous-input cross-checking surfaces `multiple` even when the driver's words identify one candidate (cf. BUG-022 item 5).
3. **No liveness bound on a live fix.** A live GPS fix is accepted regardless of age while GPS reports live; a frozen-but-live source has no staleness bound.
4. **Named-place search on a route anchors at the corridor centre.** On-route named-place search uses the corridor centre as anchor instead of the car's position along the route.
5. **Batch-grace heuristic.** The all-READ_ONLY parallel-batch grace heuristic can misclassify borderline batches.
6. **Foreign-hold knob change during speech is not an override.** A driver volume change while a foreign hold is lifted for shared speech becomes the restore level but does not end holds like a manual override of an own hold (`voice/AssistantMediaCoordinator.kt`).

## Location

Round-2 review reports under `.opencode/temp/reports/`; code pointers in `docs/features/ASSISTANT.md` (Navigation, Places, Vehicle/media bullets).

## Impact

Low to medium: honesty/robustness edges in geocoding, route-anchored search, and audio-hold overrides; no test in the current suite fails on these items.

## Reproduction

See the round-2 review reports.
