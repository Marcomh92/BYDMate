# BUG-007 - Assistant media pause can accept a stale paused state while a resume retry is in flight

Status: FIXED 2026-12-24 (production readiness W-20a; see Resolution)
Reported: 2026-12-14
Scope: `app/src/main/kotlin/com/bydmate/app/voice/MediaSessionPauser.kt`

## Summary

`MediaSessionPauser.pause()` invalidates pending resume retries by bumping `resumeEpoch`
before inspecting active controllers, and `attemptResume()` sends `play()` under the pauser
lock only while its epoch is current. One narrow race remains: if a resume retry already
sent `sendResume` under the lock just before `pause()` acquires it, the controller can still
report `STATE_PAUSED` for a moment while the asynchronous `play()` is on its way. `pause()`
then sees the remembered session in `STATE_PAUSED`, treats it as already paused
(`keepAlreadyPaused`) and returns true without sending a fresh `pause()`. The media starts
playing against the active PAUSE policy for the rest of the phase.

The same race also suppresses the `resume: <pkg> resumed=true` Trace event because
`clearRemembered()` fails its epoch check after the intervening `pause()`.

## Impact

Narrow timing window (short speaking turn / barge-in around the 400 ms speak-release grace
and the 5 x 100 ms resume-retry budget). The coordinator's `pausedByUs` stays false, so the
session-end reconcile does not correct it; volume release happens normally.

## Planned fix

- Track whether a `play()` was sent for the remembered token since the last pause; when
  `pause()` finds the remembered session reporting `STATE_PAUSED` and a play is in flight,
  send and verify a fresh `sendPause()` instead of accepting the stale paused sample.
- Emit the `media-resume` Trace event whenever `sendResume` succeeded, independent of the
  later `clearRemembered` epoch check.
- Add a JVM test using the existing `scope`/`retryDelayMs`/`maxResumeAttempts`/`sendResume`
  seams that schedules a retry, calls `pause()`, and asserts `sendResume` is never followed
  by a stale paused acceptance (and vice versa for the in-flight ordering).

## Why it is recorded instead of fixed

U3's final production review returned "Safe to merge" with this Low finding explicitly
non-blocking; root cause and hardened seams are documented above for a focused follow-up.

## Resolution (2026-12-24, W-20a)

Fixed as planned: a `play()` sent for the remembered token is tracked (`playInFlight`) and, when `pause()` finds the session reporting the stale `STATE_PAUSED` while that play is in flight, a fresh verified pause is sent instead of accepting the stale sample; the `media-resume` trace event now fires whenever `sendResume` succeeded, independent of the epoch check (`voice/MediaSessionPauser.kt`).
