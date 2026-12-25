# BUG-040 - Long automation `speak` text grows the listening pill over the dialog

- **Status:** FIXED 2026-12-24 (production readiness W-20a; see Resolution)
- **Found by:** U4-A visual reviewer (`assistant-improvements-U4-A-visual-reviewer-1.md`, finding F3)
- **Date:** 2026-12-22

## Description

When a long automation `speak` announcement is active, the same full text is rendered as both the pill label and the dialog row. The pill wraps to several lines (four lines, about 274 px at 1080x2400) while the dialog window is still placed at a fixed 48dp top-to-top offset from the pill window (`PILL_DIALOG_OFFSET_DP`, `OverlayClamp`). The dialog therefore starts inside the taller pill and overlaps its lower half (measured in the U4-A capture: pill y=1958..2232, dialog y=2084..2337 at 1080x2400 → 148 px overlap).

This is pre-existing behavior outside U4-A: `ListeningOverlay` already anchored the dialog at `pillParams.y + pillOffsetPx` (`48dp`), and neither `PILL_OFFSET_DP` nor `speak` content changed in U4-A.

## Location

- `app/src/main/kotlin/com/bydmate/app/ui/overlay/ListeningOverlay.kt` (`PILL_OFFSET_DP`/`OverlayClamp.PILL_DIALOG_OFFSET_DP`, `dialogParams.y = pillParams.y + pillOffsetPx`, `PillContent`)
- Automation `speak` path passing the announcement into the pill label (outside the U4-A overlay diff)
- Evidence: `.opencode/temp/screenshots/assistant-improvements-U4-A-1080-growth.png` (U4-A capture round 1, before the F1/F2 inset fix; overlap is unchanged by that fix)

## Expected behavior

The dialog should start below the pill's measured bottom edge plus the 8dp visual gap (or the pill label should not reuse the full announcement text), so pill and dialog never overlap when the pill wraps to multiple lines.

## Actual behavior

The dialog is placed at a fixed 48dp (top-to-top) offset from the pill top; once the pill content is taller than 48dp, the dialog overlaps the pill.

## Impact

Low: transient visual overlap of the overlay pill and dialog during long automation `speak` announcements; no crash and no data loss. Normal short pill states ("Слушаю"/"Думаю") are unaffected.

## Reproduction

1. On a device/emulator with overlay permission, enable voice/PTT accessibility routing and configure an automation rule whose `speak` action sends a long (≈150-character) announcement while the listening overlay is active.
2. Trigger the rule through the real automation path so the dialog shows the long announcement while the pill label also shows the full text.
3. Observe the pill wrapping to 4 lines and the dialog panel overlapping the lower part of the pill. See `.opencode/temp/screenshots/assistant-improvements-U4-A-1080-growth.png`.

## Resolution (2026-12-24, W-20a)

The dialog offset is now computed from the measured pill height plus the visual gap instead of the fixed 48dp top-to-top offset, and the dialog position re-syncs when the pill grows (`ui/overlay/ListeningOverlay.kt`, `ui/overlay/OverlayClamp.kt`); legacy clamp callers keep the previous default behaviour.
