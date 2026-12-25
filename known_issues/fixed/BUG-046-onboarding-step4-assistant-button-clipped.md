# BUG-046 - Onboarding step 4 clips the "Set up assistant" button at device width

- **Status:** FIXED 2026-12-24 (production readiness W-20a; see Resolution)
- **Found by:** Phase 5.5 drive-app inspection (`drive-app/assistant-v3/report.md`)
- **Date:** 2026-12-24

## Description

On the fourth onboarding page ("Autostart on DiLink"), the bottom action row is wider than the screen at 1080x2400 / 420 dpi: the green "Set up assistant" button on the right is clipped at the screen edge and its label is truncated/squeezed next to "Back" and "Done".

This screen was not modified by Assistant v3; the issue is pre-existing.

## Location

- Onboarding screen, step 4 of 4 (`ui/onboarding/**`), bottom action row ("Back", "Done", "Set up assistant").
- Evidence: `.opencode/temp/drive-app/assistant-v3/onboarding-step4.png`.

## Expected behavior

All three actions fit inside the safe width (wrap, stack, or scroll) and the "Set up assistant" label is fully readable.

## Actual behavior

At 1080 px width, the bottom row overflows the right edge and the "Set up assistant" button is clipped (`bounds [970,2079][980,2185]` in the UIAutomator dump). "Done" remains reachable and onboarding completes.

## Impact

Low: cosmetic/accessibility issue on one onboarding step; the primary "Done" path still works.

## Reproduction

Install the debug APK on a 1080x2400 420 dpi device/emulator, start first-run onboarding, tap Next three times to step 4 of 4, and inspect the bottom-right action button.

## Resolution (2026-12-24, W-20a)

Step 4's bottom action row is now a `FlowRow` and the "Set up assistant" button no longer carries a squeeze weight, so the actions wrap inside the safe width instead of clipping at the edge (`ui/welcome/WelcomeScreen.kt`).
