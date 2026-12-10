---
description: Fork maintenance for this BYDMate fork — upstream sync, local delta, signed release build, and signing-key handling.
keywords: [fork, upstream, signing, release, apksigner]
status: Current
related: []
---
# Fork sync, local delta, and signed releases

Maintainer guide for this fork (`origin` = `https://github.com/Marcomh92/BYDMate.git`,
upstream = `https://github.com/AndyShaman/BYDMate.git`).
Covers: what the fork changes, how to sync with upstream without losing those
changes, how to build the signed release APK, and how to handle the signing key.

Out of scope: feature behavior (see `README.md`, `CHANGELOG.md`), voice commands
(see `docs/VOICE_COMMANDS.md`).

## 1. Remotes and local fork delta

No `upstream` remote is configured by default. Listing the delta requires it
(see section 2). Once added:

| Question | Command |
|---|---|
| Commits the fork adds on top of upstream | `git log upstream/main..HEAD --oneline` |
| Files the fork changes vs upstream | `git diff upstream/main...HEAD --stat` |
| Uncommitted work (staged or not) | `git status --short` and `git diff --cached --stat` |

Current known delta (split-screen fork work; staged but **uncommitted** at the
time of writing):

- Split-screen interaction modes (Auto / Tap to focus / Button switch), a
  "Switch window" pill action raising the other pane, narrow-pane width presets:
  `app/src/main/kotlin/com/bydmate/app/split/` (`SplitPreferences.kt`,
  `SplitSessionManager.kt`, `SplitOverlayController.kt`, `SplitMenuLogic.kt`,
  `SplitPillView.kt`), settings wiring in `app/src/main/kotlin/com/bydmate/app/ui/settings/`
  (`SettingsSplit.kt`, `SettingRows.kt`, `DiagnosticDumpWriter.kt`).
- Russian/English strings for the new UI: `app/src/main/res/values/strings.xml`,
  `app/src/main/res/values-en/strings.xml`.
- 5 new test classes: `app/src/test/kotlin/com/bydmate/app/split/`
  (`SplitFocusOtherMenuTest`, `SplitFocusOtherPaneTest`, `SplitGeometryFractionTest`,
  `SplitPaneModePrefsTest`, `SplitPaneModeResolutionTest`).
- Matching `README.md` / `README.en.md` / `README.zh.md`, `CHANGELOG.md`,
  `docs/MASTER.md`, `docs/VOICE_COMMANDS.md` edits.

Re-run the commands above before every sync — the table is the source of truth,
the list is a snapshot.

## 2. Upstream sync procedure

Invariant: local work is committed or stashed **before** contacting upstream.
Never `reset --hard` away local work.

```powershell
# One-time: register the original repo (Git Bash: same command, same URL)
git remote add upstream https://github.com/AndyShaman/BYDMate.git

# Each sync, from a clean tree (git status --short shows nothing):
git fetch upstream --tags

# Safer branch flow: merge upstream into a throwaway integration branch first
git checkout -b sync-upstream
git merge upstream/main
# ... resolve conflicts, keeping fork behavior (section 1) ...
git checkout main
git merge sync-upstream
git branch -d sync-upstream
git push origin main
```

Notes:

- Prefer merge over rebase for the sync: merge preserves the fork's history and
  makes conflict resolution reviewable. Rebase (`git rebase upstream/main`) is
  acceptable on a private feature branch, never on shared `main`.
- Conflicts: resolve in favor of the fork's files from section 1 unless the
  upstream change is a bug fix the fork also needs; when in doubt, keep both and
  verify with section 3.
- If the tree is dirty, `git stash push -m "pre-sync"` before fetching and
  `git stash pop` after — or commit first. Stash-then-forget loses work; the
  branch flow above is preferred because the work stays visible.

## 3. Post-sync verification

After every sync, in order:

1. Compile: `bash ./gradlew :app:assembleDebug`
2. Run unit tests: `bash ./gradlew :app:testDebugUnitTest`
3. Rebuild the signed release (section 4) and verify its signature (section 5).

Known baseline caveats (pre-existing, environment-specific — not caused by the
fork, do not present the suite as green):

- `RuleShareTest` and `BackupManagerRestoreTest` (`app/src/test/kotlin/com/bydmate/app/data/`,
  `automation/` and `backup/`): 3 known failures on Windows.
- `WebhookTelemetryClientTest` – `blank secret sends no Authorization header`
  (`app/src/test/kotlin/com/bydmate/app/data/remote/`): hangs in this environment.

Compare post-sync failures against that baseline: only **new** failures block the
push to `origin`.

## 4. Signed release build

Prerequisites (Windows):

- `JAVA_HOME=C:\Users\marco\.jdks\jbr-21.0.11`
- `ANDROID_HOME=C:\Users\marco\AppData\Local\Android\Sdk`
- Root `keystore.properties` present (gitignored; see section 6). Without it the
  Gradle guard in `app/build.gradle.kts` fails the release with
  "keystore.properties not found - release build would be UNSIGNED"
  (override `-PallowUnsignedRelease` exists for CI only — never use it for a
  published APK).

Build (Git Bash on Windows; Linux/macOS: `./gradlew :app:assembleRelease`):

```bash
bash ./gradlew :app:assembleRelease
```

Output: `app/build/outputs/apk/release/BYDMate-v<version>.apk` (name pattern set
in `app/build.gradle.kts`; `versionName` lives there too).

Verified result: `:app:assembleRelease` for v4.7.1 finished `BUILD SUCCESSFUL`,
producing `app/build/outputs/apk/release/BYDMate-v4.7.1.apk` (41,091,376 bytes).
Always re-verify after rebuilding — section 5 is a required step, not optional.

## 5. Verifying the signature

```powershell
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --verbose --print-certs app\build\outputs\apk\release\BYDMate-v4.7.1.apk
# Git Bash: $ANDROID_HOME/build-tools/36.0.0/apksigner verify --verbose --print-certs <apk>
```

Expected (verified for the v4.7.1 artifact): `Verifies`, APK Signature Scheme
v2 `true`, exactly one signer. Any other outcome means the APK is not
installable as an update — do not publish it.

## 6. Signing-key handling

- Keystore file: root `bydmate-release.jks` (PKCS12, RSA 4096, alias `bydmate`,
  created 2026-12-10, validity 10,000 days).
- Passwords live **only** in root `keystore.properties`
  (`storeFile=../bydmate-release.jks`, `storePassword`, `keyAlias=bydmate`,
  `keyPassword`).
- Both files are gitignored (`.gitignore`: `/keystore.properties`, `*.jks`).
  Never commit, paste, or log the password, private key material, or the
  keystore itself. This document deliberately contains none of them.

Stable signing identity (independent of any single build — record this, not an
APK hash, which changes with every build):

| Field | Value |
|---|---|
| Subject | `CN=BYDMate, O=BYDMate, C=RU` |
| Certificate SHA-256 | `29a1f826cdd43f6b5f32ea7d8f22cc50fa10fee56b8b651ffd94a5037d943d2d` |
| Public key | RSA 4096 bits |

Backup: keep at least two offline copies of `bydmate-release.jks` **and**
`keystore.properties` (encrypted USB drive, password manager). Losing the key
is unrecoverable: future APKs signed with a new key cannot update an installed
build — every user must uninstall and reinstall, and the app ships under a new
signing identity.
