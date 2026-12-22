# BUG-038 - Review round-2 Low backlog (plan-author triage, none fixed)

- **Status:** FIXED (2026-12-22) — items 1–2 and 4–12 fixed (item 3 no-op)
- **Found by:** plan-author review of review round 2
- **Date:** 2026-12-21

## Description

The remaining unfixed Low items from the plan-author review, triaged into one tracked entry (duplicates against `known_issues/` and `known_issues/fixed/` were checked; none of the items below was already recorded):

Round-2 items:

1. **Multi-stop next-leg launch retry has no cap:** a failed next-leg launch in `legs` mode retries every 15 s indefinitely.
2. **New route started during a successful advance can be overwritten:** the advance commit can replace a route the driver started in the meantime.
3. **Earlier L5–L8 untouched:** the earlier plan-author Low items L5–L8 remain as previously recorded in the review, unchanged by round 2.
4. **Contacts prewarm reruns ~30 s without a vendor phonebook:** contacts prewarming repeats on its short cadence even when no vendor phonebook exists to warm.
5. **Address house-number edge cases:** 6-digit Russian postcodes, a postcode at the end of the address, and multi-word cities (e.g. `2511 Den Haag`) mislead house-number detection; `38bis` is missed and `Kerkstraat 1234 Haarlem` loses its number.
6. **Direct `/pois` result not checked against the requested id:** the direct Brave by-id details read does not verify the returned place id matches the requested one.
7. **Automation dial encodes spaces as `%20`:** the v1 automation dial path URL-encodes spaces in the number; the cleaner form is `telUri(dialString(phone) ?: phone)`.

Unchanged round-1 items (still open, carried over verbatim):

8. `+31 (0)6` handling.
9. Corridor searches read the address/street buckets.
10. The two dialability rules disagree.
11. The a11y capture list is built even when capture is off.
12. No `route_status`/context parity test.

Accepted plan-author items #8 and #9 from the same review are recorded separately in `known_issues/BUG-034` items 7–8; the native arrival-hold residuals are documented in `docs/features/ASSISTANT.md` (Navigation) and are not duplicated here.

## Location

- Next-leg retry / advance overwrite: `assistant/services/RouteLegAdvancer.kt`, `assistant/services/RouteStatusService.kt`
- Contacts prewarm: `assistant/services/ContactsPrewarmer.kt` / `ContactsPrewarmGate.kt`
- House-number detection: `agent/nav/` + `assistant/ports/PortTypes.kt` (`hasHouseNumber`), consumed by `DestinationResolver` / `RouteStarter`
- Direct `/pois` read: `agent/place/PlaceDetailsResolver.kt`, `assistant/services/PlaceSearchService.kt`
- Automation dial: `data/automation/ActionDispatcher.kt`

## Expected behavior

Each item is fixed on its own merits when picked up: bounded next-leg retry, advance commits that cannot overwrite a newer route, prewarm that does not spin without a vendor phonebook, house-number detection covering the listed address shapes, by-id reads verified against the requested id, and automation dialling through `dialString` so spaces are dropped instead of `%20`-encoded.

## Actual behavior

As described per item above; all items remain open after review round 2.

## Impact

Low per item: robustness/efficiency edges and honest-reporting gaps, none blocking the round-2 gate (lint/detekt clean on frozen baselines; targeted round-2 batch 218 tests green). Recorded here so the plan-author triage is not lost; pick items up individually, do not treat this umbrella as a single fix.

## Reproduction

Per item: item 5 via `DestinationResolver`/`PortTypes` house-number cases for `2511 Den Haag`, `38bis`, `Kerkstraat 1234 Haarlem` and a 6-digit postcode; items 1–2 via `RouteLegAdvancerTest`/`RoutePlanWatcherTest` scenarios; item 7 by dialling a spaced number through the v1 automation dial action.

## Resolution

FIXED 2026-12-22 (T5): item 1 (next-leg launch cap → NONE), item 2 (`NavigationStateStore.replaceIf` atomic commit), item 4 (vendor-absent prewarm latch), items 5–6 (house-number regex/bucket/corridor fixes, by-id verification), item 7 (`telUri(dialString(phone) ?: phone)`), items 8–11 (`dialString` trunk `(0)`, corridor excludes buckets, dialability alignment, `NavigatorTextCapture` gate), item 12 (`RouteDestinationResolutionParityTest`) are fixed and reviewed; item 3 was a no-op carry-over. Verified by item-5 unit/e2e tests and the full suite (11,917 tests, only the 21 documented Windows baseline failures).
