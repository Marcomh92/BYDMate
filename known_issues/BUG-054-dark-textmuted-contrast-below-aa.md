# BUG-054 - Dark-theme `textMuted` sits below WCAG AA contrast on card surfaces

- **Status:** OPEN (recorded 2026-12-24 during the W-21 screenshot review; pre-existing, outside the readiness diff)
- **Found by:** W-21 visual review (`v3ready-reviewer-settingrows-1.md` Medium #1, confirmed in round 2)
- **Date:** 2026-12-24

## Description

The dark palette `textMuted` (`ui/theme/Color.kt`, `Color(0xFF64748B)`) is used for 12 sp section subheads (`SettingSubhead`, `ui/settings/SettingRows.kt`) and default hints (`SettingHint`). Measured against rendered screenshots: dark `#64748B` on card surfaces `#0B1829`/`#162032` is 3.43:1 and on the elevated card `#1D2940` is 3.06:1 — below the WCAG AA 4.5:1 threshold for normal text. The light palette value on elevated `#F4F7FB` is 4.43:1 (marginal fail); on white it passes at 4.76:1.

Informative text affected: empty-state hints (for example the Reminders tab no-phone header) and section captions on the v3 settings pages in dark mode. The W-21 evidence report's "contrast good" wording for those frames is inaccurate for `textMuted` text; the SettingRows chip-row fix itself was signed off and is unrelated.

## Location

- `app/src/main/kotlin/com/bydmate/app/ui/theme/Color.kt` (dark `textMuted = Color(0xFF64748B)`)
- `app/src/main/kotlin/com/bydmate/app/ui/settings/SettingRows.kt` (`SettingSubhead`, `SettingHint` defaults)

## Expected behavior

Muted informational text in dark mode meets WCAG AA (≥4.5:1) on the card surfaces where the text renders.

## Actual behavior

Dark `textMuted` on card surfaces measures 3.06–3.43:1.

## Suggested fix

Raise dark `textMuted` to approximately `#8A99AE` (≈4.5:1 on `#1D2940`), or render `SettingSubhead` and empty-state hints in `textSecondary`; also review the light `textMuted` 4.43:1 marginal case on elevated surfaces. No change made in the readiness round (presentation token outside the round's scope).
