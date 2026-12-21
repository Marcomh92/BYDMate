# BUG-034 - Car-test-fixes close-out cleanup nitpicks (Suppress deltas, codec literal, deferred suggestions)

- **Status:** OPEN (recorded 2026-12-21 during the assistant car-test fixes close-out; U-R Low L1 + nitpicks)
- **Found by:** U-R final review L1/N2 and Wave A/B/C unit reviews
- **Date:** 2026-12-21

## Description

Accepted close-out debt from the car-test fixes. None blocks the gates (detekt/lint clean, frozen baselines untouched); each item is a small deliberate cleanup:

1. **New `@Suppress` annotations** (all reason-commented): `assistant/memory/SetPlaceTool.kt:70` `TooManyFunctions` — against the PAT-009 split-before-suppress rule, the one case the source plan said to split; extract slot-write helpers or accept the suppression explicitly. `assistant/capabilities/navigation/DestinationResolver.kt:104` adds `LongParameterList` (navigatorId seam). `assistant/services/ContactsPrewarmer.kt:87` `TooGenericExceptionCaught` (containment). `ui/settings/SettingsViewModel.kt:2630` `LongParameterList` on `saveMemoryPlace`. `di/AssistantPortsModule.kt:342` `LongParameterList` was already recorded and accepted earlier (B2). Test suppressions: `assistant/services/RoutePlanWatcherTest.kt:67,90` and `media/GoogleMapsStartButtonTest.kt:21` `LongParameterList` on builders/factories — avoidable by packing scenario knobs into a small data-class fixture (U-R N2).
2. **Vendor authority discovery failure swallowed** (U1 nitpick): a `discoverAuthorities()` failure is cached as an empty vendor list for the 5 min TTL instead of surfacing as a retryable failure; containment prevents crashes, but a transient failure hides the vendor phonebook until TTL expiry.
3. **Pois phone enrichment not cached** (U4 suggestion): the single-match Brave `/res/v1/local/pois` phone enrichment repeats per lookup; consider caching by provider id.
4. **B2 continuation trade-off:** `RoutePlanWatcher.isPlanContinuation` drops the `sameDestination` check for an in-flight stop relaunch (a new same-destination start inside the ≤1 s window is treated as a continuation); pinned by `RoutePlanWatcherTest`, revisit only if a false continuation is observed.
5. **Preset codec literal:** `SetupPresetCodec` validates `setOf("legs", "native")` as a literal duplicating the `GoogleMultistopMode` enum wire values; derive the set from the enum so the two cannot drift.
6. **C3 accessibility allocation:** deferred allocation optimisation in the Google Maps Start-button finder (`media/GoogleMapsStartButton.kt`), noted during the Wave C review.
7. **Accepted (plan-author review round 2, 2026-12-21) — relaunch reported as failed after split-restore failure:** a relaunch that succeeds but fails split restore is still reported as failed. Accepted as stated; not scheduled for a fix.
8. **Accepted (plan-author review round 2, 2026-12-21) — Start-button finder ancestor press:** the Start-button finder can press a large clickable ancestor. Accepted as stated; not scheduled for a fix.

## Location

- Production: `assistant/memory/SetPlaceTool.kt`, `assistant/capabilities/navigation/DestinationResolver.kt`, `assistant/services/ContactsPrewarmer.kt`, `ui/settings/SettingsViewModel.kt`, `di/AssistantPortsModule.kt`, `agent/contacts/VendorContactsSource.kt`, `assistant/services/PlaceSearchService.kt`, `assistant/services/RouteStatusService.kt`, `data/setup/SetupPresetCodec.kt`, `media/GoogleMapsStartButton.kt`
- Tests: `assistant/services/RoutePlanWatcherTest.kt`, `media/GoogleMapsStartButtonTest.kt`

## Impact

Nitpick/low: code-quality and minor efficiency items only; behaviour is pinned by tests and reviewed as accepted.

## Reproduction

See the U-R report (`.opencode/temp/reports/assistant-car-test-fixes-ur-reviewer-1.md`, L1/N2) and the per-item locations above.
