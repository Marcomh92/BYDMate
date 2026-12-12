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

Rationale in the workflow file: pushes to `main` already passed locally before release; the ~3.5k-test suite is too slow to re-run on the CI runner. Failure uploads `app/build/reports/` (14-day retention).

## Commands

| Goal | Command |
|---|---|
| All unit tests | `./gradlew :app:testDebugUnitTest` |
| Single test class | `./gradlew :app:testDebugUnitTest --tests "<ClassName>"` |
| Lint | `./gradlew :app:lintDebug` |
| Static analysis | `./gradlew :app:detekt` |
| Coverage report | `./gradlew :app:koverHtmlReportDebug` |
| Full PR gate | `./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt` |

## Scale and runtime config (`app/build.gradle.kts`)

- Test heap is `2g` per worker — the default 512 MB OOMs near the end of the Robolectric suite on RAM-constrained runners.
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
- `WebhookTelemetryClientTest` (`data/remote/`): hangs here — `takeRequest()` blocks with no timeout, so anything breaking loopback turns a failure into a hang.
- `PendingReportsTest` (`helper/offreport/`): fails on `Files.getPosixFilePermissions` on Windows — environmental, file untouched.

## Split-screen contract tests

Split behavior is pinned by `SplitPhase3ContractTest`, `SplitPhase2ContractTest` plus `SplitSessionManagerTest`, `SplitSessionManager37Test`, `WidgetSplitTapTest`, and `ActionDispatcherSplitToggleTest` (`app/src/test/.../split/`, `ui/widget/`, `data/automation/`). The focused set for the switcher work (13 classes: the switcher work's 7 new plus 6 repaired test classes, one of which is the settings switcher ViewModel test; 251 tests) is green with 0 failures/errors/skipped; `:app:compileDebugUnitTestKotlin` and `:app:detekt` are green on the frozen baselines. The full Windows unit suite is not green: the `RuleShareTest` / `BackupManagerRestoreTest` failures and the `WebhookTelemetryClientTest` hang are pre-existing and out of scope — only new failures block a change. Compare any other post-change failures against the baseline above instead of assuming a green suite.
