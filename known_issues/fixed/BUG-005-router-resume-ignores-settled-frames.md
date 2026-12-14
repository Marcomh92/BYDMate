# BUG-005 — Router resume ignores settled frames and repeats the whole clause

Status: FIXED 2026-12-14 — `TtsRouter.onStreamChunk` now accumulates `ClauseSession.framesWritten`, and `resumeClause` uses the word-timing duration when a cut stream's written prefix is shorter than the clause, so word-timed resume narrows to the first unheard word (pinned by `TtsRouterReconnectTest` 2b, green).
Reported: 2026-12-14
Scope: `app/src/main/kotlin/com/bydmate/app/voice/online/TtsRouter.kt`

## Summary

After a heard streaming failure, `TtsRouter` is supposed to resume from the ledger's
resume point: at most the interrupted clause, or the first unheard word when word timings
are available. It currently always re-requests the whole clause because the resume
accounting never receives the frames the engine actually rendered.

## Location and evidence

- `ClauseSession.framesWritten` is declared at `TtsRouter.kt:315`.
- The only production read is at `TtsRouter.kt:780`:
  `ledger.onClauseComplete(clause.id, session.framesWritten.get().coerceAtLeast(1L), ...)`.
- Nothing ever calls `framesWritten.addAndGet(...)` or `.set(...)`; the ledger therefore sees
  `0`, coerced to `1L`.
- `SessionStream.frames` is incremented for every streamed chunk at `TtsRouter.kt:651`, but
  that counter is never read for resume.
- `resumeClause()` at `TtsRouter.kt:776-790` then calls
  `ledger.resumePoint(outcome.settledFrames.coerceAtLeast(0L))` with an end frame of `1`.
  For any realistic `settledFrames`, this maps to the start—or past the end—of the clause,
  so the router returns the unchanged clause.
- The same dead counter also affects the playback-failure branch at `TtsRouter.kt:508`:
  `session.framesWritten.get() > 0 && settled > 0` can never be true through this field.

## Expected vs actual behavior

Expected: a heard disconnect with word timings and nonzero settled frames resumes from the
first unheard word.

Actual: the router re-requests the full clause text. The weaker A5 bound still holds—zero
words skipped and at most one clause repeated—but the contracted word-level narrowing does
not happen.

## Impact

- Extra repeated audio after every heard reconnect, even when the backend supplies timing
  data that could narrow the repeat to one word.
- The `heard` signal for a playback failure that reaches line 508 cannot rely on the
  unwritten `framesWritten` counter.

## Reproduction

Run the pinned regression test:

`app/src/test/kotlin/com/bydmate/app/voice/online/TtsRouterReconnectTest.kt:217`

`a heard disconnect with word timings resumes from the first unheard word`

The test streams one chunk with timings, settles 240 frames at 24 kHz, then drops the
connection. It expects the second backend request to be `"lange zin voor de test."`; the
current code sends the full `"Eerste lange zin voor de test."`.
