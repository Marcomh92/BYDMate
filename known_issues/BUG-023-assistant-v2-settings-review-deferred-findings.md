# BUG-023 - Assistant v2 settings/cutover review findings deferred from the follow-up plan

- **Status:** OPEN (partial, narrowed 2026-12-24) - items 2 and 5 CLOSED (2026-12-20, round-3 D2); production-readiness round (W-20, 2026-12-24): item 3 FIXED (follow-up/multistop allowed-value tables single-sourced), item 4 FIXED (`CardWindow` injects `AssistantSettings`), item 6 CLOSED by assessment (card/choice/wait tunables stay product constants; converting them to settings is a new feature outside the round), item 7 FIXED (legacy `session_resume_window_sec` excluded from backups and purged from Room after migration; the one-time migration read is kept deliberately), item 8 REFUTED, item 9 FIXED (`CardFixtureActivity` unexported in the debug manifest). Item 1 assessed the same day: no code gap found in the backup export/restore guards; the item narrows to the remaining test-coverage risk (no end-to-end round-trip pin over the real `voice` file's v3 exclusions) and stays open for that.
- **Found by:** assistant v2 implementation review, `.opencode/temp/reports/assistant-v2-review-settings-cutover.md`
- **Date:** 2026-12-19

## Description

Settings, UI and test-maintenance findings not covered by the follow-up plan.

## Items

1. **Backup test gaps.** `data/backup/BackupManager.kt:152-160`, `Wave5A0LanguagesAndCacheTest.kt:134-137`: digest-key exclusion and restored migration are not fully guarded by tests.
2. **Live-conversation test turn.** **FIXED (verified 2026-12-20):** `ui/settings/SettingsViewModel.kt` holds an injected `AssistantEngine` (v2) — the settings test turn runs through the v2 engine, not an old path.
3. **Duplicated allowed tables.** `assistant/core/AssistantSettings.kt:114,505,508,536`, `data/setup/SetupPresetCodec.kt:566`, `ui/settings/SettingsAssistant.kt:666-671,737-742` duplicate allowed-key/update tables; divergence risk.
4. **Static settings build inside card window.** `ui/assistant/CardWindow.kt:416-417` constructs `AssistantSettings.from(context)` statically instead of injected configuration.
5. **`SettingsSearchIndex` indentation-only churn** remains (cosmetic). **CLOSED (2026-12-20, round-3 plan D2):** accepted as-is; no functional impact and no further churn taken.
6. **Optional tunables** (card/choice/wait timings beyond §4.20) stay constants.
7. **Room purge for `session_resume_window_sec`** is not implemented (the setting lives on in Room/legacy storage after migration).
8. **Brittle `AssistantSettingsTest` contains-guard** (`:100-106`) pins literal source/strings and may need lowering later.
9. **Exported debug `CardFixtureActivity`** is debug-only surface left exported; assess whether it should be unexported/manifest-restricted.

## Location

File:line references above; full evidence in `.opencode/temp/reports/assistant-v2-review-settings-cutover.md`.

## Expected / actual

See review report per item.

## Impact

Low to medium: maintainability and test-coverage risk; item 9 is a debug-only surface exposure.

## Reproduction

See the settings/cutover review report.
