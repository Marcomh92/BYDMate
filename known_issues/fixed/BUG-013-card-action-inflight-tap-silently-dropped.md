# BUG-013 — Card action tap during an in-flight action is silently dropped while the card dismisses

- **Status:** FIXED 2026-12-16
- **Found by:** integrated production review (assistant info cards)
- **Date:** 2026-12-15

## Description

`VoiceController.onCardAction` ignores a second tap while `cardActionJob` is active. At the same
time `CardOverlayManager.dispatchAction` always dismisses the card in `finally`, so if a new card
is tapped while the previous navigation action is still running, the card disappears and no
feedback is shown. The single-in-flight guard is intentional; the silent dismissal is the issue.

## Location

- `app/src/main/kotlin/com/bydmate/app/voice/VoiceController.kt` — `onCardAction` in-flight guard.
- `app/src/main/kotlin/com/bydmate/app/ui/overlay/CardOverlayManager.kt` — `dispatchAction`.

## Expected behavior

A dropped tap either shows a localized busy/failed Toast or leaves the card visible so the driver
knows the action was not started.

## Impact

UX/state race on rapid double-taps during navigation verification; no navigation corruption.
Deferred from the info-cards task as a Low severity edge case.

## Resolution

Fixed 2026-12-16: `VoiceController.onCardAction` shows a localized `card_action_busy` Toast when
a tap arrives while a card action is in flight, instead of returning silently. Single in-flight
drop-not-queue semantics and card dismissal behavior are unchanged — the Toast only makes the
drop visible to the driver.
