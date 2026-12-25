# BUG-017 — SettingChipRow squeezes its description at tablet widths

Status: FIXED 2026-12-24 (production readiness W-21; visual review signed off - see Resolution)
Reported: 2026-12-16
Scope: `app/src/main/kotlin/com/bydmate/app/ui/settings/SettingRows.kt:430-475` (`SettingChipRow`)

## Summary

At widths of 480dp and above, `SettingChipRow` keeps the label/description and the chip group in
one `Row`: the label gets `Modifier.weight(1f)` while `SettingChipOptions(wrap = false)` consumes
a horizontally scrollable width. On the Settings → Assistant page at 768dp and 1024dp, the
description of the "Поиск мест по пути" card is squeezed into a narrow, nearly vertical column.

Below 480dp the same row stacks the label above the wrapping chip group and looks correct. The
1440dp layout has enough room. This row was not touched by the configurable fact-limit change; the
U1 screenshots `.opencode/temp/screenshots/english-prompt-memory-u1-768-default.png` and
`english-prompt-memory-u1-1024-default.png` show the pre-existing squeeze.

## Impact

Readability / visual quality at tablet and medium-width windows; no functional or accessibility
behavior change and no test regression.

## Planned fix

- Reuse the compact stacking rule (or a minimum label width / separate row) for `SettingChipRow`
  at medium widths so the description keeps a readable line length while chips remain reachable.
- Update the `SettingChipRow` KDoc and re-check 480/768/1024/1440 captures.

## Why it is recorded instead of fixed

Discovered while inspecting U1 UI evidence on an unchanged existing row outside the task's scope;
it is recorded as a separate UI follow-up rather than widening the settings change.

## Resolution (2026-12-24, W-21)

Fixed in `ui/settings/SettingRows.kt`: the wide chip row caps the chip group width (`CHIP_ROW_LABEL_MIN_WIDTH` 240dp) so the label/description keeps a readable column while chips stay horizontally scrollable. Verified by 53 W-21 screenshots (`.opencode/temp/screenshots/v3ready-W21/`, including defect/fix pairs) and independent visual review: VISUAL SIGNED OFF. The dark `textMuted` contrast observed in the same sweep is a separate pre-existing issue (`known_issues/BUG-054`).
