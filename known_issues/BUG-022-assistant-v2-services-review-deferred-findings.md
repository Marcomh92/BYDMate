# BUG-022 - Assistant v2 services review findings deferred from the follow-up plan

- **Status:** OPEN (partial) - items 1 and 4 FIXED (2026-12-20, round-3 D2); item 6 FIXED 2026-12-24 (production readiness, W-20b: `CallTool` records a `call-contacts-fallthrough` trace event with stage and reason before place fall-through); items 2, 3, 5, 7 and 8 remain open (recorded 2026-12-19; out of scope of `plans/plan-for-review.md`)
- **Found by:** assistant v2 implementation review, `.opencode/temp/reports/assistant-v2-review-services.md`
- **Date:** 2026-12-19

## Description

Service-layer findings not covered by the follow-up plan's phases.

## Items

1. **Corrupt `MemoryStore.load()` silently becomes empty.** **FIXED (2026-12-20):** the unparseable value is copied verbatim to `assistant_memory_v3_corrupt` (latest only) before reading as empty (`MemoryStore.KEY_MEMORY_V3_CORRUPT`); excluded from backup, removed by Forget-everything. `MemoryCorruptBackupRound3Test` pins it.
2. **`set_place{address}` saves a single candidate without read-back.** `assistant/memory/SetPlaceTool.kt:167-170`: when the geocode chain returns one candidate, the slot is saved without the read-back/confirmation used elsewhere.
3. **Timeout boundary equalities.** `assistant/services/PlaceSearchService.kt:103-109`, `ChargerService.kt:66-68`, `GeocodeChain.kt:96-99`, `agent/contacts/CompositeContactsProvider.kt:261` (PBAP 11 s): budget checks at exact equality can miss or clip enrichment unpredictably.
4. **Stale-active half of route watcher.** **FIXED (2026-12-20):** expired hub facts are served only as marked-stale last-known (`ActiveRoute.isStale`, `NavGuidanceHub.reportedRoute`/`STALE_ROUTE_MS`); the navdata lane ends silently after 10 min without an update and the tracked lane on its positive signals / 4 h ceiling standing, so no stale branch keeps presenting a live route.
5. **Geocode chain over-asks on ambiguous input.** A `multiple` geocode result is surfaced even when the driver's words identify one candidate; the follow-up B1 fixes free-text ambiguity without house numbers only.
6. **Call fall-through cause not signalled.** `assistant/capabilities/phone/CallTool.kt` swallows the contacts failure cause when falling through to places (B3 changes only the non-permission fall-through). **FIXED 2026-12-24 (W-20b):** the fall-through records a `call-contacts-fallthrough` trace event (stage + reason) in `CallTool.kt` before returning null; denied-permission and `kind: contact` results stay non-fallthrough.
7. **Silent Yandex fallback.** Pre-existing INV-315 behaviour in the POI provider chain (`PoiBackendResolver`/`GoogleMapsPackageResolver` path).
8. **Unnamed residual tests.** Slow range assessment, unresolved raw text, `LocationService` staleness, and `AutomationService` lack focused named tests (see services report).

## Location

File:line references above; full evidence in `.opencode/temp/reports/assistant-v2-review-services.md`.

## Impact

Low to medium: item 1 risks data loss on corrupt prefs; items 2–5 are edge-case honesty/robustness; item 6 loses a useful diagnostic signal; item 7 is long-standing policy behaviour.

## Reproduction

See the services review report.
