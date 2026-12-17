# AGENTS.md

BYDMate is an Android (Kotlin 2.1 + Compose) companion app for BYD DiLink head units: trip and energy logging, automation, an offline-capable voice agent, cluster/HUD/split-screen output.

Gitnexus is disabled for this repo. Do **not** run `gitnexus analyze` here and do not use the GitNexus tools.

## Start here

- `docs/MASTER.md` — overview, structure, glossary, reading path.
- `docs/FORK_SYNC.md` — fork sync, signed release build, signing-key handling (this is a fork of `AndyShaman/BYDMate`).
- `CONTRIBUTING.md` (in Russian) — contribution scope and PR gates.

## Rules an agent gets wrong without this file

- **Write everything in English** — code, comments, commit messages, docs; only localized user-facing strings may differ.
- **Never add a write-to-car vehicle command without owner approval** — new commands are allow-listed; open an issue first (`CONTRIBUTING.md`).
- **Never gate behavior on one model or firmware** — the app auto-adapts; per-model switches are rejected in review.
- **Do not bump `targetSdk` past 29** — 29 preserves legacy storage access to `/storage/emulated/0/energydata/`; 30+ breaks trip history (`app/build.gradle.kts`).
- **Keep `:bydauto-stubs` compile-only** — stub BYD framework classes must never land in the APK (`app/build.gradle.kts`).
- **Release builds require `keystore.properties`** — `assembleRelease` fails unsigned by design; `-PallowUnsignedRelease` is CI-only, never for published APKs.
- **Speed-gated actions need a speed check** — windows, sunroof, unlock, frunk, and off-road modes carry limits; a new action in the same class must enforce them like the existing ones.
- **User-facing strings need Russian + English** — both `values/strings.xml` and `values-en/strings.xml`; other locales fall back to Russian. New RU+EN-only strings carry `tools:ignore="MissingTranslation"` so the frozen lint baseline stays clean.

## Commands

JDK 17 bytecode target (`jvmTarget = "17"`), but Gradle itself must run on **JDK 21** — `C:\Users\marco\.jdks\jbr-21.0.11` (`docs/FORK_SYNC.md` §4). Android Studio's bundled JDK 25 is rejected by Gradle 8.9 with the opaque `* What went wrong: 25.0.2`. Also set `ANDROID_HOME`. Run Gradle from the repo root (under Git Bash on Windows prefix with `bash`).

| Command | Purpose |
|---|---|
| `./gradlew :app:assembleDebug` | debug APK |
| `./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt` | PR gate (`CONTRIBUTING.md`); CI runs tests on PRs only, lint + detekt always |
| `./gradlew :app:testDebugUnitTest --tests "<ClassName>"` | single test class |
| `./gradlew :app:koverHtmlReportDebug` | coverage report only, no gate |

- **Lint and detekt baselines are frozen** — `app/lint-baseline.xml` and `config/detekt/baseline.xml`; only new findings fail.
- **Windows test baseline is not green** — 19 documented baseline failures (incl. `RuleShareTest` / `BackupManagerRestoreTest`, 3) plus 4 `WebhookTelemetryClientTest` network tests that fail fast (~5s, pre-existing loopback) instead of hanging are pre-existing; only new failures block (`docs/FORK_SYNC.md` §3, `docs/TESTING.md`).

## Git

- **This is a fork** — `origin` is `Marcomh92/BYDMate`, upstream `AndyShaman/BYDMate` has no remote by default; sync with a merge via a throwaway branch, never `reset --hard` away local work (`docs/FORK_SYNC.md` §2).
- **Feature work needs an issue first** — open a "feature proposal" issue and wait for approval before the PR; a bugfix PR attaches the log recording plus car model and firmware.
- **CHANGELOG.md entries are in Russian** — Keep a Changelog format, even though READMEs are in English.

# Bug Report Management

Bug reports live in `known_issues/`.

- **When fixing:** Check `known_issues/*.md`, read if found, mark **FIXED** with date after resolving, move to `known_issues/fixed/`
- **When creating:** Check `known_issues/` AND `known_issues/fixed/` for duplicates, use next `BUG-xxx` number, name: `BUG-xxx-short-description.md`
