# BUG-004 — Windows unit-test baseline has more pre-existing failures than documented

Status: OPEN (pre-existing, not introduced by the assistant-integration work)
Reported: 2026-12-13
Scope: `:app:testDebugUnitTest` on this Windows host

## Summary

Latest full-suite run (2026-12-21, review round 2 second full-suite run):
`:app:testDebugUnitTest` ran 11,528 tests completed, 21 failed (exactly the documented
Windows baseline below), 3 skipped; `:app:detekt` passed and `:app:lintDebug` passed
(0 errors) on the frozen baselines. The first round-2 full-suite run had 22 failures —
the same 21 plus the load-dependent `YearInReviewCodexR1FixesTest` flake recorded in
`known_issues/BUG-020` (passes in isolation). The previous run (2026-12-21, assistant
review follow-up final gate) was 11,464 tests, 21 failed, 3 skipped; the run before that
(2026-12-18, assistant-reported-bugs validation) was 11,334 tests, 23 failed, 2 skipped
(the same baseline set as then documented).
`:app:lintDebug` and `:app:detekt` passed on the frozen baselines. Status remains
OPEN — no new failures were attributed to that work, and the classes below (plus
`RuleShareTest`/`BackupManagerRestoreTest` and `CodexR2PolishTest`, 1 failure, in the
same baseline run) stay the extended baseline. The previous run (2026-12-18 shipped
tree) was 11,240 completed / 23 failed / 2 skipped; the run before that (2026-12-17)
was 11,060 completed / 23 failed / 2 skipped.

`AGENTS.md` documents `RuleShareTest`, `BackupManagerRestoreTest` and the fail-fast
`WebhookTelemetryClientTest` network failures as the known non-green parts of the Windows
test baseline. A full chunked run (all packages except `WebhookTelemetryClientTest`) shows
five more classes failing with **no change to either their production code or their test source** in the
assistant-integration branch:

| Class | Failures | Also failing before this work? |
|---|---|---|
| `GigaAmModelManagerTest` | 2 (`paths are stable…`, `v4 spec downloads…`) | yes — files untouched (`data/asr`) |
| `LogRecorderTest` | 3 (`stop closes…`, `size limit…`, `failing end snapshot…`) | yes — files untouched (`util`) |
| `RuleImportSummaryTest` | 1 (`import preview promises «Поехали»…`) | yes — files untouched (`helper`) |
| `PendingReportsTest` | 1 (`a saved report reads back whole…`) | yes — files untouched (`data/local`) |
| `SettingsViewModelTest` (diagnostics) | 2 `dumpFids…` + 1 `the diagnostic header text is pinned as a whole` | partly: header/dump expectations are file-system dependent; `SettingsViewModel` gained three settings keys in this task, so the header pin legitimately needs re-checking (tracked in the task, not by this bug) |
| `ActionDispatcherFailureLocaleTest` | 1 `step reasons follow the app language…` | yes — `ActionDispatcher.kt`, the test and `split/` are untouched |
| `CarAuditReviewR1FixTest` | 1 `C7 AgentOrchestrator expectsFollowUp stays enabled…` | yes — `AgentOrchestrator.clearStaleHistory` calls `settingsRepository.sessionResumeWindowSec()` at HEAD while the test's strict mock only answers `isAgentEnabled`; neither that path nor the test is changed by the Brave Search integration |
| `LegacyHeadUnitBranchesTest` | 3 (`assistant's voice keeps the voice stream`, `goes to the navigation stream`) | yes — failure is an unrelated log-format expectation (`route=auto … gain=1.0` missing at HEAD); no Brave Search file touches the audio/voice-stream code |
| `CodexR2PolishTest` | 1 | yes — present in the pre-existing Windows/HEAD baseline run of 2026-12-17 (see Summary); not attributed to the review-fix changes |

## Detail worth its own follow-up: `split_screen_toggle` throws

`ActionDispatcherFailureLocaleTest` fails on the RU leg of
`action("split_screen_toggle", null)` with `NoWhenBranchMatchedException` surfacing as the
failure reason instead of a localized sentence:

```
AssertionError: case: ActionDef(command=split_screen_toggle, displayName=x, kind=split_screen_toggle, payload=null) (ru): NoWhenBranchMatchedException
```

`ActionDispatcher.dispatch` returns the exception's `toString()` as `reason`, so some `when`
in the split-screen path has no matching branch (or no `else`) when the toggle is dispatched
with `payload = null`. This is a latent defect in shipped code, not a test bug, and it is why
the RU leg has no Cyrillic. It is out of scope for the assistant work (no file involved is
touched by it) and is recorded here so it is not lost.

## Why it is recorded instead of fixed

- The assistant-integration task's gate is "no NEW failures vs the frozen baseline"; every
  class listed above is unchanged by that work.
- `RuleShareTest`, `BackupManagerRestoreTest` and `WebhookTelemetryClientTest` are already
  documented; this entry extends the list so the next contributor is not surprised.
- The `split_screen_toggle` exception is a real product bug but unrelated to this branch and
  should be triaged on its own.
