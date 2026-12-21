# BUG-020 - LogDownloadServer.stop can hit ConcurrentHashMap iterator race

- **Status:** OPEN (observed 2026-12-19 during full-suite validation; passed on isolated rerun) — pre-existing, unrelated to assistant v2 files (LogDownloadServer/YearInReview untouched)
- **Found by:** full `:app:testDebugUnitTest` run during assistant v2 Phase 5 validation
- **Date:** 2026-12-19

## Description

`YearInReviewCodexR1FixesTest::R1-25 LogDownloadServer renders localized ImagePreviewCopy and serves BYDMate-2026 png` failed once during the full Windows unit suite with `java.util.NoSuchElementException` in teardown while stopping the test server. Re-running the class in isolation passed; the full-suite failure was a transient race. The suite still had 21 documented BUG-004/baseline failures (and this extra transient); no new assistant v2 failures.

## Location

- `app/src/main/kotlin/com/bydmate/app/keypage/LogDownloadServer.kt:148` (`stop`), `:155` (`end` iterates a concurrent map/collection while connections may still be mutating it)

## Expected behavior

`LogDownloadServer.stop()`/`end()` drains or snapshots its connection/task tracking collection safely so concurrent disconnect/remove during teardown never throws; test teardown is deterministic.

## Actual behavior

Under parallel full-suite load, iterating the `ConcurrentHashMap` in `end()` (via Kotlin `toList()` on its key/value collection) threw `java.util.NoSuchElementException: ConcurrentHashMap$KeyIterator.next` at `LogDownloadServer.kt:155`, called from `stop` at `:148` during `YearInReviewCodexR1FixesTest.kt:445`.

## Impact

Low/flaky test-only visibility today; a production `LogDownloadServer.stop()` could similarly throw while a client disconnects during shutdown, leaving resources partially cleaned. Main-thread/test teardown reliability issue.

## Reproduction

Run the full `:app:testDebugUnitTest` suite on Windows (or repeatedly run `com.bydmate.app.ui.yearinreview.YearInReviewCodexR1FixesTest`) under load; if it fails, verify `adb`/stack trace at `LogDownloadServer.kt:148-155`. Isolated rerun on 2026-12-19 passed.

## Recurrence (2026-12-21, review round 2)

The same `R1-25` test failed once in the first full-suite run on 2026-12-21 (`NoSuchElementException` at `YearInReviewCodexR1FixesTest.kt:445`, `server.stop()` in `finally`), passed in isolation (13 s) and in the next full-suite run. This file already records the defect, so no duplicate entry was created; the recurrence confirms the load-dependent race above.

## Suggested fix

Use an explicit synchronized/`ConcurrentHashMap.keys.toList()`-style safe snapshot or an atomic tracking collection; ensure close/disconnect removes entries without iterating while mutating; add a teardown stress test if touched.
