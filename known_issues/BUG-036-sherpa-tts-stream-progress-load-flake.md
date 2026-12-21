# BUG-036 - SherpaTtsEngineStreamProgressTest load-dependent flake

- **Status:** OPEN (recorded 2026-12-21 during review round 2 on top of commit `4172d39d`; pre-existing shape, unrelated to the round-2 files)
- **Found by:** full `:app:testDebugUnitTest` run during review round 2 validation
- **Date:** 2026-12-21

## Description

`SherpaTtsEngineStreamProgressTest` (`app/src/test/kotlin/com/bydmate/app/voice/SherpaTtsEngineStreamProgressTest.kt`) failed in a full-suite Windows run and passed in isolation on 2026-12-21 (`BUILD SUCCESSFUL`, 51 s). The test uses real threads and queue sleeps, so under full-suite load its timing assumptions can break; the failure is load-dependent, not attributed to any production change in the round-2 batch.

## Location

- `app/src/test/kotlin/com/bydmate/app/voice/SherpaTtsEngineStreamProgressTest.kt` (real-thread/queue-sleep stream-progress assertions)

## Expected behavior

`SherpaTtsEngineStreamProgressTest` is deterministic in full-suite and isolated runs: stream-progress assertions do not depend on machine load or thread-scheduling luck.

## Actual behavior

Under full-suite load the class can fail; an isolated rerun on 2026-12-21 passed (51 s). A full-suite failure of this class must be re-checked in isolation before being counted against a change; it is not part of the 21-failure BUG-004 baseline.

## Impact

Low: test-only flake; no production behavior change. It pollutes the Windows baseline signal until the timing dependence is removed (e.g. by driving progress through a fake clock/executor instead of real sleeps).

## Reproduction

Run the full `:app:testDebugUnitTest` suite on Windows under load; if `SherpaTtsEngineStreamProgressTest` fails, rerun it in isolation (`./gradlew :app:testDebugUnitTest --tests "SherpaTtsEngineStreamProgressTest"`) and compare.
