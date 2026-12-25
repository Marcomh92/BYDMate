# BUG-028 - Assistant v2 round-3 review findings deferred (accepted)

- **Status:** OPEN (partial) - items 1, 7 and 8 FIXED 2026-12-24 (production readiness, W-20b: `NavGuidanceHub.reportedRoute` honours the ended-route latch; `VoiceSessionPort` distinguishes OPENED/WARMING_UP/REFUSED; the listening-output check/drop is serialized by lock); items 2, 3, 4, 5 and 6 remain open (recorded 2026-12-20; accepted residuals from the round-3 reviews, tests/docs plan D2)
- **Found by:** assistant v2 round-3 reviews (navigation, audio, voice/bridge minors)
- **Date:** 2026-12-20

## Description

Accepted round-3 residuals. None blocks the current gates; each is recorded so a later round can fix it deliberately.

## Items

### Navigation

1. **(nav Minor 1)** Route readers do not consult the ended-route latch: a navigator that keeps posting after arrival still shows a live route. **FIXED 2026-12-24 (W-20b):** `reportedRoute` requires live evidence newer than `routeForgottenMs` (`NavGuidanceHub.kt`).
2. **(nav Minor 4)** The 4 h ceiling treats a missing or stale drive-data sample as "standing" (`RouteStatusService.isPastCeilingAndStanding` via `carMovingProbe`).
3. **(nav Minor 8)** `NavGuidanceHub.forgetRoute` on a route replacement can drop the new route's first evidence.

### Audio

4. **`playerActiveAtFocus` can be set by our own TTS track on the online path.** A fix needs a sample before `SherpaTtsEngine.playPcm` calls `play()` — a design decision, not yet taken.
5. **`SpeechStreamRecord` is keyed by route preference, not by the track in use.** A reused track does not republish, so the record can describe the predicted stream rather than the playing one.
6. **Focus-denied log streak is process-wide.** Denied-focus logging state is shared across holds, so one denial can suppress or colour later unrelated logs.

### Voice / bridge

7. **`openSession` returns true for a warm-up that may never open** (documented in the `VoiceSessionPort` KDoc): callers cannot tell a real open from a warm-up. **FIXED 2026-12-24 (W-20b):** the port returns an OPENED/WARMING_UP/REFUSED enum and controller/bridge callers handle all three outcomes.
8. **Narrow race between the `listeningOutputCount` check and `dropListeningWindow()`** in `assistant/voice/AssistantVoiceBridge.kt`: a new output landing between check and drop can lose its window. **FIXED 2026-12-24 (W-20b):** increment/check/drop are serialized under one lock in `AssistantVoiceBridge`.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteStatusService.kt`, `app/src/main/kotlin/com/bydmate/app/navdata/NavGuidanceHub.kt`
- `app/src/main/kotlin/com/bydmate/app/voice/AssistantMediaCoordinator.kt`, `voice/SpeechStreamRecord.kt`, `voice/SherpaTtsEngine.kt`
- `app/src/main/kotlin/com/bydmate/app/assistant/voice/AssistantVoiceBridge.kt`, `assistant/voice/VoiceSessionPort.kt`

## Impact

Low: each needs a specific timing or navigator-posting edge; the round-3 tests pass with these behaviours documented as limitations.

## Reproduction

See the round-3 review reports under `.opencode/temp/reports/`.
