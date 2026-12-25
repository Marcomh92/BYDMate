# BUG-004 — Windows unit-test baseline has more pre-existing failures than documented

Status: OPEN (pre-existing, not introduced by the assistant-integration work)
Reported: 2026-12-13
Scope: `:app:testDebugUnitTest` on this Windows host

## Summary

Latest completed full-suite run (2026-12-24, Assistant v3 production-readiness
round - authoritative record: `docs/TESTING.md` §Environment baseline):
`:app:testDebugUnitTest` ran 13,663 tests, 21 failed, 3 skipped — 19 are exactly
the documented Windows baseline below and 2 are load/order
`UncaughtExceptionsBeforeTest` flakes (`CruiseModeTest`, the BUG-035 family, and
`YuanPlusPr518ReviewR1FixTest`) that pass in isolation; `:app:lintDebug`,
`:app:detekt`, `:buildSrc:test`, `:app:assembleDebug` and `:app:assembleRelease`
passed on the frozen baselines. That run predates the current Assistant v3 code;
no full run on the current code is recorded, and the 19-failure baseline is
unchanged. `NavGuidanceIssue199Test` failing under full load was not a flake of
its own: the v3 start-up test left the real app running in the shared JVM. It now
runs in its own JVM (`:app:testDebugAppStartup`). The previous run (2026-12-24,
Assistant v3 final gate) was 12,993 tests completed, 19 failed, 3 skipped. The baseline set is
19, **not 21**: the 2 former `GigaAmModelManagerTest` failures are fixed by path-separator
normalization in tests (`docs/TESTING.md`). The 19 failures are the 9 classes listed in
`docs/TESTING.md`: `WebhookTelemetryClientTest` (4), `LogRecorderTest` (3),
`RuleShareTest`/`BackupManagerRestoreTest` (3 combined), `LegacyHeadUnitBranchesTest` (3),
`SettingsViewModelTest` (3 dumpFids/header pins), `PendingReportsTest` (1),
`RuleImportSummaryTest` (1) and `ActionDispatcherFailureLocaleTest` (1).
The previous run (2026-12-22, OpenCode Go native protocols final gate) was
12,171 tests completed / 19 failed / 3 skipped; before that (assistant voice-speed review-fixes
final gate) 12,115 completed / 19 failed / 3 skipped. The last 21-failure runs (2026-12-22
assistant-improvements final gate, 11,930 tests; 2026-12-21 review round 2 second run,
11,528 tests) still counted the 2 `GigaAmModelManagerTest` failures; the first round-2 full-suite
run had 22 failures — the same 21 plus the load-dependent `YearInReviewCodexR1FixesTest` flake
recorded in `known_issues/BUG-020` (passes in isolation). Status remains OPEN — no new failures
were attributed to the assistant work, and the table below stays the per-class record of the
extended baseline. The run before that (2026-12-18 shipped tree) was 11,240 completed /
23 failed / 2 skipped; before that (2026-12-17) was 11,060 completed / 23 failed / 2 skipped.

`AGENTS.md` documents `RuleShareTest`, `BackupManagerRestoreTest` and the fail-fast
`WebhookTelemetryClientTest` network failures as the known non-green parts of the Windows
test baseline. A full chunked run (all packages except `WebhookTelemetryClientTest`) shows
five more classes failing with **no change to either their production code or their test source** in the
assistant-integration branch:

| Class | Failures | Also failing before this work? |
|---|---|---|
| `GigaAmModelManagerTest` | 0 — the 2 former failures (`paths are stable…`, `v4 spec downloads…`) are fixed by path-separator normalization in tests (`docs/TESTING.md`), so the baseline is 19, not 21 | no longer failing — files then untouched (`data/asr`) |
| `LogRecorderTest` | 3 (`stop closes…`, `size limit…`, `failing end snapshot…`) | yes — files untouched (`util`) |
| `RuleImportSummaryTest` | 1 (`import preview promises «Поехали»…`) | yes — files untouched (`helper`) |
| `PendingReportsTest` | 1 (`a saved report reads back whole…`) | yes — files untouched (`data/local`) |
| `SettingsViewModelTest` (diagnostics) | 2 `dumpFids…` + 1 `the diagnostic header text is pinned as a whole` | partly: header/dump expectations are file-system dependent; `SettingsViewModel` gained three settings keys in this task, so the header pin legitimately needs re-checking (tracked in the task, not by this bug) |
| `ActionDispatcherFailureLocaleTest` | 1 `step reasons follow the app language…` | yes — `ActionDispatcher.kt`, the test and `split/` are untouched |
| `CarAuditReviewR1FixTest` | 1 `C7 AgentOrchestrator expectsFollowUp stays enabled…` | historical — not in the current 19-failure set (`docs/TESTING.md`); the failure was `AgentOrchestrator.clearStaleHistory` calling `settingsRepository.sessionResumeWindowSec()` at HEAD while the test's strict mock only answered `isAgentEnabled` |
| `LegacyHeadUnitBranchesTest` | 3 (`assistant's voice keeps the voice stream`, `goes to the navigation stream`) | yes — failure is an unrelated log-format expectation (`route=auto … gain=1.0` missing at HEAD); no Brave Search file touches the audio/voice-stream code |
| `CodexR2PolishTest` | 1 | historical — present in the pre-existing Windows/HEAD baseline run of 2026-12-17; not in the current 19-failure set (`docs/TESTING.md`), not attributed to the review-fix changes |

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
