---
description: Test infrastructure, CI gates, baselines, and environment quirks for BYDMate.
keywords: [robolectric, kover, baseline, flaky]
status: Current
related: [ARCHITECTURE.md, PATTERNS.md, 017-opencode-go-and-chirp-tts.md]
---
# Testing

## CI matrix (`.github/workflows/ci.yml`)

| Event | `testDebugUnitTest` | `lintDebug` | `detekt` |
|---|---|---|---|
| Push to `main` | skipped (PR-only) | runs | runs |
| Pull request | runs | runs | runs |

Rationale in the workflow file: pushes to `main` already passed locally before release; the unit suite (10,953 tests in the latest Windows full run below) is too slow to re-run on the CI runner. Failure uploads `app/build/reports/` (14-day retention).

## Commands

| Goal | Command |
|---|---|
| All unit tests | `./gradlew :app:testDebugUnitTest` |
| Docs-generator tests only | `./gradlew :buildSrc:test` — never runs under `:app:testDebugUnitTest`, invoke separately |
| Single test class | `./gradlew :app:testDebugUnitTest --tests "<ClassName>"` |
| Lint | `./gradlew :app:lintDebug` |
| Static analysis | `./gradlew :app:detekt` |
| Coverage report | `./gradlew :app:koverHtmlReportDebug` |
| Full PR gate | `./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt` |

## Scale and runtime config (`app/build.gradle.kts`)

- Test execution uses 3 parallel forks with `2g` heap per worker (`maxParallelForks = 3`, peak worker heap ~6 GB) — the default 512 MB OOMs near the end of the Robolectric suite on RAM-constrained runners. `app/build.gradle.kts` (`testOptions.unitTests.all`) is the source of truth.
- Timeout scope is narrow by construction: Gradle `Task.timeout` is task-wide only and JUnit 4 has no suite-wide per-test timeout. The pinned `kotlinx.coroutines.test.default_timeout = 60s` system property bounds cancellable `runTest` bodies only; the property does not bound blocking calls or JUnit 4 execution. Blocking waits in tests need explicit bounds (for example a timed `takeRequest(...)` and `@Test(timeout = ...)` where the wait is not cancellable).
- Virtual time is preferred over real sleeps when elapsed time is not the behavior under test. Tests swap in `StandardTestDispatcher`/`TestCoroutineScheduler` through the existing seam of the code under test (`TtsRouter` scope; `VoiceController.coroutineDispatcher` in `app/src/main/kotlin/com/bydmate/app/voice/VoiceController.kt`, assigned right after construction before the lazy process-lifetime scope is first used — a later assignment has no effect, and the production default remains `Dispatchers.Default`). Tests whose subject is real elapsed time stay real-time by design: HelperClient binder concurrency, KeyPage sockets, Sherpa worker-thread tests, and cluster Robolectric looper tests.
- CI-only retry (`CI=true`): up to 2 retries, max 10 failures, and `failOnPassedAfterRetry = true` — a pass-after-retry keeps the build red. The retry exists to distinguish flaky (fail→pass in the log) from real breaks, not to green them.
- Frameworks: mockk 1.13.10, JUnit 4.13.2, coroutines-test 1.9.0, Robolectric 4.13, androidx.test core 1.6.1, room-testing 2.6.1, arch core-testing 2.2.0, Turbine 1.0.0, MockWebServer 4.12.0, kotest-property-jvm 6.2.5. Layout and naming follow PAT-007.
- `androidTest/` holds a single migration test requiring a device; it never runs in CI.

## Baselines are frozen — only new findings fail

- Lint: `app/lint-baseline.xml` (pre-existing issues frozen at CI introduction; `ExpiredTargetSdkVersion` disabled — DiLink sideload only).
- Detekt: `config/detekt/baseline.xml` over `config/detekt/detekt.yml` (`buildUponDefaultConfig = true`).
- Coverage: kover is report-only with no verification rule; Hilt/Dagger generated code, Room `*_Impl`, `*BuildConfig*`, and package `com.bydmate.app.ui` are excluded.

## Room migration tests

Schemas live in `app/schemas/...AppDatabase/{N}.json` (ksp `room.schemaLocation`). They reach the test classpath via `sourceSets { debug/release { assets.srcDirs("$projectDir/schemas") } }` because `MigrationTestHelper` resolves schemas through merged variant assets. Migration tests are Robolectric `@Config(sdk = [29])` using `MigrationTestHelper` + `AppModule.MIGRATION_x_y`.

## Environment baseline (Windows)

Not green by default; only failures beyond this list block a change (`docs/FORK_SYNC.md` §3). On this machine Gradle must run with `JAVA_HOME` pointing at JDK 21 (`jbr-21`) — the JDK 25 on the default path breaks Gradle 8.9:

- `RuleShareTest` / `BackupManagerRestoreTest` (`data/automation/`, `data/backup/`): 3 known failures on Windows (POSIX permission semantics and timing-sensitive latches).
- `WebhookTelemetryClientTest` (`data/remote/`): 4 network-request tests fail fast on the pre-existing Windows loopback issue (~5 s each; bounded `takeRequest(5, TimeUnit.SECONDS)` plus `@Test(timeout = 60_000)` on all 7 tests — the class no longer hangs) and 3 non-network tests pass.
- `PendingReportsTest` (`helper/offreport/`): fails on `Files.getPosixFilePermissions` on Windows — environmental, file untouched.
- Extended set completing the 21 known Windows/env baseline failures: `WebhookTelemetryClientTest`, `LogRecorderTest`, `BackupManagerRestoreTest`, `LegacyHeadUnitBranchesTest`, `GigaAmModelManagerTest`, `SettingsViewModelTest` (dumpFids/header pins), `RuleShareTest`, `PendingReportsTest`, `RuleImportSummaryTest`, `ActionDispatcherFailureLocaleTest`; `known_issues/BUG-004-windows-test-baseline-gaps.md` is the authoritative record.
- Extended pre-existing list (more classes than the bullets above): `known_issues/BUG-004-windows-test-baseline-gaps.md` is the authoritative record. Latest full-suite run (OpenCode Go / Chirp / Gemini-default providers, Phase E validation): `:app:testDebugUnitTest` ran 10,953 completed, 21 failed, 3 skipped — all 21 are the documented BUG-004 Windows baseline set; `:app:lintDebug` and `:app:detekt` passed on the frozen baselines, and debug and signed release builds succeeded — do not claim the full suite is green, and only failures beyond this baseline block a change. The previous baseline (assistant v2 review follow-up, Phases A–E final validation) was 10,738 tests / 21 failed / 3 skipped (the same BUG-004 set); before that (2026-12-19, assistant v2 Phase 5 validation) 10,404 tests / 22 failed / 3 skipped (21 baseline plus 1 transient `YearInReviewCodexR1FixesTest::R1-25`, `known_issues/BUG-020-logdownloadserver-concurrent-modification.md`); the run before that (2026-12-18) was 11,334 completed / 23 failed / 2 skipped.

## Theme and background gates

- `ui/theme/ThemeColorGuardTest.kt` pins the v5 theme system across `ui/` + `split/`: all guarded sources discovered (≥ 100 files, sorted), no legacy top-level colour imports or wildcard theme imports, no raw `Color(0x…)` literals, no raw `Color.White`/`Color.Black` outside the physical allowlist (`ui/components/QrCode.kt`, `ui/settings/DonateDialog.kt`, `split/SplitPillView.kt`), no legacy top-level colour vals left in `ui/theme/Color.kt`, no `ModalBottomSheet` anywhere in `ui/`, plus Design System v5 dialog/back-button invariants.
- `ui/theme/CodexR1Batch2ThemeAndBgTest.kt` pins palette behavior (incl. `splitPillColors` Light-vs-Dark), `ThemeModeController` publication/priority and stale-signal clearing, background-store import/observation, and header status.
- `data/docs/InAppDocsAssetsTest.kt` pins the four generated assets; its RU search asserts `Automation`, not `автоматизация`, because the RU guide is generated from the English README — a deliberate fork divergence (see `docs/FORK_SYNC.md` §5), not a test bug.

## Split-screen contract tests

Split behavior is pinned by `SplitPhase3ContractTest`, `SplitPhase2ContractTest` plus `SplitSessionManagerTest`, `SplitSessionManager37Test`, `WidgetSplitTapTest`, and `ActionDispatcherSplitToggleTest` (`app/src/test/.../split/`, `ui/widget/`, `data/automation/`). The focused set for the switcher work (13 classes: the switcher work's 7 new plus 6 repaired test classes, one of which is the settings switcher ViewModel test; 251 tests) is green with 0 failures/errors/skipped; `:app:compileDebugUnitTestKotlin` and `:app:detekt` are green on the frozen baselines. The full Windows unit suite is not green: the `RuleShareTest` / `BackupManagerRestoreTest` failures and the 4 fail-fast `WebhookTelemetryClientTest` loopback failures are pre-existing and out of scope — only new failures block a change. Compare any other post-change failures against the baseline above instead of assuming a green suite.

## Assistant v2 tests (`app/src/test/.../assistant/`)

- **Shared kit** (`assistant/testkit/`): `ScriptedLlm`, `FakeSpeechSink`, `FakeScreen`, `FakeClock`, `TestToolRegistry` and `P2Harness` — every v2 test builds on the kit with fake ports (`assistant/fakes/`); no private fake backends. Layers: tool framework/validator, gate and memory guard (`assistant/safety/`, `assistant/tools/ToolExecutorPreTaintTest.kt`), capability tools with fake ports, services with leaf fakes, engine (`TurnRunner` + `ScriptedLlm`), Robolectric bridge tests (`assistant/voice/`, `voice/VoiceControllerBridgePortTest.kt`), and card fit by validator metrics plus screenshots on the measured display (no new UI-test dependency).
- **Golden scenarios** (`assistant/golden/`): S1–S30 encoded as 54 tests asserting tool calls, gate/guard decisions, the Stage timeline and speech policy, events and history validity — including the S24 same-batch memory-guard regressions in both batch orders. Follow-up golden/offline suites also pin text+final tool calls, malformed/truncated tool arguments, HTTP 400 recovery rungs, by-name call repeats, startup migration without legacy data, TTS-off behavior, and the canonical eval route/env parsing (`assistant/eval/EvalOfflineTest.kt`).
- **Guards** (`assistant/guards/`): `AssistantSchemaBudgetTest` (full schema set ≤20,000 UTF-8 bytes — the v2 budget superseding the BUG-008 30,000-byte ratchet), `AssistantNoCyrillicTest` (raw scan, comments included, over `assistant/**`, `agent/**`, `voice/**`, `ui/settings/**`, `ui/debug/**`, `di/**`, `ui/assistant/**` — Cyrillic allowed only as localization data in the declared 24-file allowlist; the `VoiceController` raw scan is included), `DeletedOverlayStringsGuardTest` (fails on unreferenced strings in the deleted-overlay prefixes), `AssistantArchitectureTest`, `HistoryValidityTest`. Related Phase C unit guards: `HomeWorkPlaceKeywordsTest`, `PhoneNumbersTest`.
- **Live eval** (`assistant/eval/`, `scripts/agent-eval.sh`): manual, keyed S-case harness with threshold pins; it never runs in the unit gate. Offline harness tests run in the suite; live results are evidence files. Canonical G3 route: `AGENT_EVAL_MODELS` (comma-separated OpenRouter models; default `meta/muse-ember-1.1`) — acceptance gates only these configured OpenRouter routes and fails fast when none resolve; the legacy `AGENT_EVAL_MODEL` still works when set (it has no default of its own; when neither variable is set the harness and `scripts/agent-eval.sh` default to `meta/muse-ember-1.1`, `EvalConfig.DEFAULT_EVAL_MODEL`), and the fixed three-Gemini matrix is diagnostic only, never acceptance. `AGENT_EVAL_STRIP_ROUTES` defaults empty → strip-on-commit ON for OpenRouter routes, OFF for Google-direct. Gates: ≥90% overall and ≥80% per case at ≥5 runs/case, plus schema and strip probes; run via `scripts/agent-eval.sh v2 g3`. The eval prints the redacted/truncated terminal `RoundTrace.httpBody`. Final D3 live run on Muse: 44 cases × 5 = 218/220 (99.09%, exit 0; S2 and S15 4/5, the other 42 cases 5/5; TTFT mean 771 ms / p50 679 ms; rounds mean 1.73; prompt tokens mean 11,588; schema probe accepted; strip-on-commit ok) — see `docs/features/ASSISTANT.md` Known gaps. The 218/220 figure is the best of 3 runs taken after two prompt tunings (pre-tuning: 94.5%); do not cite it as an untuned single-run result.
- **Round-3 additions** (assistant v2 rounds 2–4 test pass): coordinator/media/focus and `SpeechStreamRecordTest`; Stage/listening/cards and `AssistantVoiceBridgeRound3Test`; navigation route lifecycle, removal-package guard (`RouteRemovalPackageGuardTest`) and stale-route context (`NavGuidanceHub*Test`, `RouteStatusServiceWiringTest`); `TurnRunner` forced-final and HTTP 400 recovery, System[0] ≤4,608-byte budget (`System0BudgetRound3Test`, `GoldenSystemPromptTest`); memory `_corrupt` backup (`MemoryCorruptBackupRound3Test`) and Home/Work language keywords (`HomeWorkPlaceKeywordsTest`, `DestinationResolver` wiring); `LogRecorder` tag allowlist (`diagnostics/LogRecorderTest`); eval config/cases (`EvalConfigOfflineTest`, `EvalOfflineTest`).

## OpenCode Go / Chirp / TTFA tests (ADR-017)

- **New suites:** `agent/LlmRequestHeadersTest.kt` (only `opencode_go` gets headers; `ses_` format, 256 cap, fresh id on null), `agent/OpenCodeGoModelsTest.kt` (tolerant filter both tool shapes, pinned 14-model fallback on error/empty, JSON-null/blank ids rejected), `data/backup/BackupPartsOpenCodeGoKeyTest.kt` (key in backup), `voice/online/CloudTtsChirpBackendTest.kt` (MockWebServer: request shape incl. `ar-XA`, WAV decode, rate-mismatch resample, `SERVICE_DISABLED`, cancel, one chunk per clause, Google-key gating, `voiceIdentity`), `voice/online/TtsLatencyStatsTest.kt` (ring bounds 50/64, nearest-rank percentiles).
- **Modified suites:** `data/remote/OpenRouterClientChatRawTest.kt` and `assistant/llm/OpenAiCompatLlmClientTest.kt` (headers/session-id semantics, detached-run stability, byte-identical other slots), LlmWire/LlmStripPolicy and resolver tests (extras, strip default, fourth slot), `keypage/KeyIntakeTest.kt` + `IntegrationKeySlotsTest.kt` (OpenCode Go 401/402/403/429 classification), `ui/settings/SettingsViewModelConnectionsTest.kt`, `ui/setup/AssistantSetupViewModelTest.kt` + `VoiceSourcesTest.kt` + `OnlinePreviewAvailableTest.kt`, `voice/online/TtsSourcePolicyTest.kt` (KK/UZ fall back from Chirp), and the TTS catalog/router/backend suites (`OnlineProviderCatalogTest`, `OnlineVoiceCatalogTest`, `TtsRouterTest`, `GeminiTtsBackendTest`, `GoogleAiStudioTtsBackendTest`, `OpenRouterTtsBackendTest`/`OpenRouterTtsTransportTest` — Chirp row, Gemini default = Flash-Lite with a stored Flash choice kept, single-chunk prefetch), plus `DiagnosticDumpWriterTtsSectionTest` (TTFA section, no key material), `LanguageNeedsOnlineKeysTest` and `AndroidPostRestoreProbesTtsTest`.
- **TTS device follow-up suites:** `voice/online/TtsRouterPreviewTest.kt` (streamed previews supersede in-flight speech, whole-clause 10 s first-chunk deadline, `prewarmNetwork(sourceId)`, Google-setup failures go straight to local) and `ui/setup/OnlineSourceExpansionTest.kt` (Robolectric; model choice under the selected tile, Gemini tile text follows the key transport). `voice/online/OnlineTtsFailureTest.kt` pins the `GOOGLE_*` failure kinds and `LastOnlineTtsFailure`; tests that hit `OnlineTtsFailureNotifier` must call `LastOnlineTtsFailure.resetForTest()` (process-wide record) so cases do not leak into dump/header assertions.
- **Windows baseline (BUG-004):** the new MockWebServer suites run inside the same documented baseline — the latest full run's 21 failures are all BUG-004, so no failure beyond the baseline is attributable to these suites; only new failures block.
