# BUG-041 - TtsRouterFailurePolicyTest load-dependent flake

- **Status:** OPEN (recorded 2026-12-22 during the assistant voice-speed final validation; pre-existing shape, test class and TTS router code untouched by this task)
- **Found by:** full `:app:testDebugUnitTest` run during final validation (after `voice-speed` U1-U5 changes and their test updates)
- **Date:** 2026-12-22

## Description

`TtsRouterFailurePolicyTest` (`app/src/test/kotlin/com/bydmate/app/voice/online/TtsRouterFailurePolicyTest.kt`) failed under the full-suite Windows run with `java.lang.AssertionError at TtsRouterFailurePolicyTest.kt:214` in `heard mid-stream failure reports PARTIAL once drops buffered audio and skips retry` (assertion: `backend.streamRequests.count { it.text.startsWith("First") } == 1`). The same class passed when rerun in isolation right afterwards (`--tests "com.bydmate.app.voice.online.TtsRouterFailurePolicyTest"` → BUILD SUCCESSFUL, 7 s). The test drives a `CountDownLatch`-gated streaming delegate (`delegate.streamGate` / `gateWaitsForQueueEnd = true`) across real coroutines/threads, so full-suite scheduling load can break its ordering assumption. It is load-dependent, unrelated to the voice-speed changes (neither `TtsRouter` nor this test was modified), and not part of the documented 21-failure BUG-004 baseline; the round-1 full-suite run of the same task passed it (19 failures, all BUG-004).

## Location

- `app/src/test/kotlin/com/bydmate/app/voice/online/TtsRouterFailurePolicyTest.kt:189-224` (latched streaming delegate + `streamRequests` count assertion)

## Expected behavior

`TtsRouterFailurePolicyTest` is deterministic in full-suite and isolated runs: a mid-stream failure after heard audio never retries the first message, independent of machine load.

## Actual behavior

Under full-suite load the line 214 count assertion can see an extra `First` stream request; an isolated rerun on 2026-12-22 passed. A full-suite failure of this class must be re-checked in isolation before being counted against a change; it is not part of the 21-failure BUG-004 baseline.

## Impact

Low: test-only flake; no production behavior change. It pollutes the Windows baseline signal until the latch/queue-ordering dependence is removed (e.g. by awaiting the delegate gate deterministically instead of relying on coroutine scheduling).

## Reproduction

Run the full `:app:testDebugUnitTest` suite on Windows under load; if `TtsRouterFailurePolicyTest` fails, rerun `./gradlew :app:testDebugUnitTest --tests "com.bydmate.app.voice.online.TtsRouterFailurePolicyTest"` in isolation and compare.
