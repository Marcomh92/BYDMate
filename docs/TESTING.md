---
description: Test infrastructure, CI gates, baselines, and environment quirks for BYDMate.
keywords: [robolectric, kover, baseline, flaky]
status: Current
related: [ARCHITECTURE.md, PATTERNS.md]
---
# Testing

## CI matrix (`.github/workflows/ci.yml`)

| Event | `testDebugUnitTest` | `lintDebug` | `detekt` |
|---|---|---|---|
| Push to `main` | skipped (PR-only) | runs | runs |
| Pull request | runs | runs | runs |

Rationale in the workflow file: pushes to `main` already passed locally before release; the unit suite (11,334 tests in the latest Windows full run below) is too slow to re-run on the CI runner. Failure uploads `app/build/reports/` (14-day retention).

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

Not green by default; only failures beyond this list block a change (`docs/FORK_SYNC.md` §3):

- `RuleShareTest` / `BackupManagerRestoreTest` (`data/automation/`, `data/backup/`): 3 known failures on Windows (POSIX permission semantics and timing-sensitive latches).
- `WebhookTelemetryClientTest` (`data/remote/`): 4 network-request tests fail fast on the pre-existing Windows loopback issue (~5 s each; bounded `takeRequest(5, TimeUnit.SECONDS)` plus `@Test(timeout = 60_000)` on all 7 tests — the class no longer hangs) and 3 non-network tests pass.
- `PendingReportsTest` (`helper/offreport/`): fails on `Files.getPosixFilePermissions` on Windows — environmental, file untouched.
- Extended pre-existing list (more classes than the bullets above): `known_issues/BUG-004-windows-test-baseline-gaps.md` is the authoritative record. Latest full-suite run (2026-12-18, assistant-reported-bugs validation): `:app:testDebugUnitTest` ran 11,334 tests, 23 failed (exactly the documented Windows baseline: 19 BUG-004 failures including `SettingsViewModelTest` 3, plus the 4 fail-fast `WebhookTelemetryClientTest` loopback failures above), 2 skipped; all targeted/new classes pass; `:app:lintDebug` and `:app:detekt` passed on the frozen baselines (detekt 0 findings) — do not claim the full suite is green, and only failures beyond this baseline block a change. The previous baseline (2026-12-18 shipped tree) was 11,240 completed / 23 failed / 2 skipped; the run before that (2026-12-17) was 11,060 completed / 23 failed / 2 skipped.

## Theme and background gates

- `ui/theme/ThemeColorGuardTest.kt` pins the v5 theme system across `ui/` + `split/`: all guarded sources discovered (≥ 100 files, sorted), no legacy top-level colour imports or wildcard theme imports, no raw `Color(0x…)` literals, no raw `Color.White`/`Color.Black` outside the physical allowlist (`ui/components/QrCode.kt`, `ui/settings/DonateDialog.kt`, `split/SplitPillView.kt`), no legacy top-level colour vals left in `ui/theme/Color.kt`, no `ModalBottomSheet` anywhere in `ui/`, plus Design System v5 dialog/back-button invariants.
- `ui/theme/CodexR1Batch2ThemeAndBgTest.kt` pins palette behavior (incl. `splitPillColors` Light-vs-Dark), `ThemeModeController` publication/priority and stale-signal clearing, background-store import/observation, and header status.
- `data/docs/InAppDocsAssetsTest.kt` pins the four generated assets; its RU search asserts `Automation`, not `автоматизация`, because the RU guide is generated from the English README — a deliberate fork divergence (see `docs/FORK_SYNC.md` §5), not a test bug.

## Split-screen contract tests

Split behavior is pinned by `SplitPhase3ContractTest`, `SplitPhase2ContractTest` plus `SplitSessionManagerTest`, `SplitSessionManager37Test`, `WidgetSplitTapTest`, and `ActionDispatcherSplitToggleTest` (`app/src/test/.../split/`, `ui/widget/`, `data/automation/`). The focused set for the switcher work (13 classes: the switcher work's 7 new plus 6 repaired test classes, one of which is the settings switcher ViewModel test; 251 tests) is green with 0 failures/errors/skipped; `:app:compileDebugUnitTestKotlin` and `:app:detekt` are green on the frozen baselines. The full Windows unit suite is not green: the `RuleShareTest` / `BackupManagerRestoreTest` failures and the 4 fail-fast `WebhookTelemetryClientTest` loopback failures are pre-existing and out of scope — only new failures block a change. Compare any other post-change failures against the baseline above instead of assuming a green suite.
