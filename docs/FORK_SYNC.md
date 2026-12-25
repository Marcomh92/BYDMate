---
description: Fork maintenance for this BYDMate fork — upstream sync, local delta, signed release build, and signing-key handling.
keywords: [fork, upstream, signing, release, apksigner]
status: Current
related: [ARCHITECTURE.md, DECISIONS/009-fork-divergence-register.md]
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

### Reading the ahead/behind numbers

GitHub's fork banner counts commits the fork has that upstream does not, so it grows
with every fork commit and never returns to zero. It is not a sync-distance gauge.

| Banner | Meaning |
|---|---|
| `N ahead, 0 behind` | in sync — every upstream commit is contained here |
| `N ahead, M behind` | upstream moved on; `M` is the signal to sync (§2) |

To establish which upstream version the fork contains, use the merge base — it cannot
drift and does not depend on commit counts:

```powershell
git fetch upstream --tags
git merge-base main upstream/main    # last upstream commit fully contained here
```

Expect that SHA to be the tag named in the newest merge commit subject
(`Merge upstream v5.0.0 into the fork`); `git describe --tags <sha>` names it. A merge
base newer than the subject means a sync landed without a matching message; older
means the message is stale.

What the fork owns (functional scope, not a file list): freeform split-screen sessions — pill and restore overlay with three fork-only glyphs, pane-scoped picker, per-pane switch-app buttons, the switcher-app editor (ordered multi-select), the split settings subpage (`SCREENS_WIDGET` → `SUBPAGE_SPLIT`) with its search-index entry, the extra nav route `split_switcher`, the `system_control` split_screen action (`assistant/capabilities/system/SystemControlTool.kt`), and the automation split-toggle side action. Plus the fork-only docs tree, ADRs and `known_issues/`, and the fork update-check endpoint (see §7).

Split documentation: root `README.md` carries the full fork picture; `README.en.md`
carries the split feature and the window-switching modes, but not the per-pane switch
buttons or the switcher-apps editor. That gap is deliberate — do not port the extra
fork material into `README.en.md`.

The `README.md` / `CHANGELOG.md` / `README.en.md` / `README.zh.md` / `CHANGELOG.en.md`
deltas are maintained alongside, but those five files are owned by the release process,
not by this guide.

Never enumerate the delta from memory — always compute it live with the
table above before syncing or describing the fork.

## 2. Upstream sync procedure

Invariant: secure all local work **before** contacting upstream.
Never `reset --hard` away local work.

```powershell
# One-time: register the original repo (Git Bash: same command, same URL)
git remote add upstream https://github.com/AndyShaman/BYDMate.git

# Each sync, with local work secured per the invariant above:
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
- In-progress work that is not ready to commit goes to the stash:
  `git stash push -m "pre-sync"` before fetching and `git stash pop` after —
  or commit first. Stash-then-forget loses work; the branch flow above is
  preferred because the work stays visible.

## 3. Post-sync verification

Environment first — no Gradle call works without it:

- Set the documented JDK before any Gradle invocation. Gradle 8.9 rejects the JDK bundled with Android Studio (currently 25.0.2) with the useless message `* What went wrong: 25.0.2`, which names no cause; an unset `ANDROID_HOME` with no `local.properties` fails with `SDK location not found`. The values live in §4 prerequisites; export them in the same shell that runs Gradle.

After every sync, in order:

1. Compile: `bash ./gradlew :app:assembleDebug` (compile gates: `:app:compileDebugKotlin` and `:app:compileDebugUnitTestKotlin`).
2. Run unit tests: `bash ./gradlew :app:testDebugUnitTest`, plus the docs-generator suite separately: `bash ./gradlew :buildSrc:test` — it never runs under `:app:testDebugUnitTest`.
3. Lint + detekt (`bash ./gradlew :app:lintDebug :app:detekt`): both baselines stay frozen — a finding is fixed in code, never silenced by regenerating a baseline (the v5.0.0 merge extracted `split/SplitPillMenu.kt` for exactly this reason; see `docs/ARCHITECTURE.md`).
4. Rebuild the signed release (section 4) and verify its signature (section 5).

Known baseline caveats (pre-existing, environment-specific — not caused by the
fork, do not present the suite as green):

- `RuleShareTest` and `BackupManagerRestoreTest` (`app/src/test/kotlin/com/bydmate/app/data/`,
  `automation/` and `backup/`): 3 known failures on Windows.
- `WebhookTelemetryClientTest` (`app/src/test/kotlin/com/bydmate/app/data/remote/`):
  the 4 network-request tests fail fast (~5 s each, pre-existing Windows loopback
  issue; bounded request wait plus a 60 s JUnit timeout — the class no longer
  hangs) and the 3 non-network tests pass. See `docs/TESTING.md` for the full
  baseline counts (latest full run: 19 failures / 12,115 tests, 2026-12-22).

Compare post-sync failures against that baseline: only **new** failures block the
push to `origin`.

Reference: the v5.0.0 merge re-verified a scoped suite — the whole
`com.bydmate.app.split` package plus `ClusterProjectionAlignTest`,
`ClusterProjectionFreeformSplitInUseTest`, `DiagnosticDumpWriterSplitSectionTest`,
`SplitSwitcherAppsViewModelTest`, `WidgetSplitTapTest`,
`ActionDispatcherSplitToggleTest` (51 classes / 668 tests, 0 failures) — with a
per-class comparison against the pre-merge baseline showing an exact match. The
Windows baseline failures above were excluded from that scope by design.

On-car verification: **passed 2026-12-12** on the vehicle against the signed release
APK (`5.0.0-fork.1`, versionCode 538) — the app behaved as expected and the
dual-window feature was preserved in full across the v5.0.0 merge. This is the gate
no automated test can cover: the overlay/pill and per-pane switch-button paths are
not capturable off-car. Re-run the checklist after any future sync that touches
`split/` or the theme system.

The three known off-car gaps (caption collision, scrim coverage, 20%-narrow-pane
header/grid) remain unresolved and cosmetic — docs must still not claim **those**
are verified (see `docs/features/SPLIT_SCREEN.md` Known limitations).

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

Verified result (v5.0.0 upstream merge): `:app:assembleRelease` finished `BUILD
SUCCESSFUL`. `apksigner verify` on it: `Verifies`, APK Signature Scheme v2
`true`, one signer, `CN=BYDMate`, RSA 4096, certificate SHA-256
`29a1f826cdd43f6b5f32ea7d8f22cc50fa10fee56b8b651ffd94a5037d943d2d` — the
section-6 identity, unchanged from the fork's reference APK. `arm64-v8a` is the
only ABI. `:bydauto-stubs` contributes zero entries to the APK. All four
generated docs assets (`guide_ru.json`, `guide_en.json`, `changelog_ru.json`,
`changelog_en.json`) are inside the APK. New signing identity: installs signed
with a different key need uninstall/reinstall.
Always re-verify after rebuilding — section 5 is a required step, not optional.

## 5. Verifying the signature

```powershell
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --verbose --print-certs app\build\outputs\apk\release\BYDMate-v<version>.apk
# Git Bash: $ANDROID_HOME/build-tools/36.0.0/apksigner verify --verbose --print-certs <apk>
```

Expected (verified for the v5.0.0-merge artifact): `Verifies`, APK Signature Scheme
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

## 7. Permanent divergence register (fork choice, not merge mistake)

Accepted divergences from upstream. Future syncs must preserve these; a diff
showing one of them is the fork working as intended, not a conflict to
"resolve" toward upstream.

| ID | Divergence | Files / pointers |
|---|---|---|
| D1 | Split-screen UI/behavior differs from upstream | `split/`, `docs/features/SPLIT_SCREEN.md`, ADRs 006–008. Includes the fork's deliberate deletion of upstream's `dismissReplacedTask` — present at `v4.7.1:1609` and `v5.0.0:1609`, absent from the fork tip. Exit and replacement release the old task instead of flipping it to `FULLSCREEN` (INV-212), so a replaced pane task is never re-windowed. A future sync will show this as a lost upstream hunk: do not restore the function |
| D2 | Extra nav route (`split_switcher`) + split settings subpage + search-index entry | `ui/navigation/AppNavigation.kt` (`ROUTE_SPLIT_SWITCHER`), `ui/settings/SettingsSearchIndex.kt` (`SUBPAGE_SPLIT`, `screens_split`), `docs/ARCHITECTURE.md` (Navigation) |
| D3 | `README.md` stays English and carries the fork's complete split documentation, including the in-session per-pane switch buttons and the switcher-apps editor. `README.en.md` is upstream's file: it documents the split feature and the window-switching modes, but not those two later additions, and its Releases/Issues links still point at upstream | Root `README.md`, `README.en.md` — do not port fork-specific text into `README.en.md`, and do not "fix" its upstream links; it is upstream's file |
| D4 | `InAppDocsAssetsTest` RU search asserts `Automation`, not `автоматизация`, because the RU guide is generated from the English README | `app/src/test/.../data/docs/InAppDocsAssetsTest.kt` — resurfaces as a merge conflict at every upstream sync; keep the English query. Accepted cost of D3: `guide_ru` ships English prose. That is the deliberate trade-off (a maintained `README.ru.md` was rejected), not a bug |
| D5 | Version identity `5.0.0-fork.N`, `versionCode 538+` | `app/build.gradle.kts` (`versionName`, `versionCode`) |
| D6 | Fork-only docs tree, ADRs, `known_issues/` | `docs/`, `known_issues/` |
| D7 | Update checker targets fork releases; model-asset URLs stay upstream | `service/UpdateChecker.kt` queries `Marcomh92/BYDMate` releases (upstream APKs are signed with a different key and cannot update this fork). `AsrModelSpec.kt`, `TtsModelManager.kt`, `TtsVoiceCatalog.kt` deliberately still point at `AndyShaman/BYDMate/releases/download/...` — hosted model payloads, not APKs. That distinction must not be "fixed" later |
| D8 | Assistant v2 is fork-owned: the `assistant/**` harness directly replaced the upstream `agent/` design | `assistant/`, `ui/assistant/`, `di/Assistant*Module.kt`, `docs/features/ASSISTANT.md`, ADR-016. Upstream `agent/` changes are ported by hand into the v2 tool/Stage shape; a sync diff showing the fork's `assistant/` where upstream has `agent/` orchestration is the fork working as intended, not a conflict to resolve toward upstream |
| D9 | Assistant v3 phone link is fork-only: the `phonelink/**` car role of the BYDMate Link Protocol, SYSTEM turns/initiative, proposals and phone capabilities have no upstream equivalent | `phonelink/`, `assistant/initiative/`, `assistant/signals/`, `data/reminders/`, `assistant/capabilities/{calendar,reminders,messages}/`, `ui/assistant/strip/`, `docs/LINK_PROTOCOL.md`, `docs/features/PHONE_LINK.md`, ADRs 021–023. The phone app is a separate project coupled only by the contract (`docs/LINK_PROTOCOL.md`); a sync must not delete `phonelink/` as "unused by upstream" or reintroduce upstream-side phone handling. The fork update checker matches the exact `BYDMate-v<version>.apk` asset name, so a same-repo release asset with another name is never installed as an update |
| D10 | One layout tree for the side menu and the bottom bar, and live split-screen resizing | `ui/navigation/AppNavigation.kt` (`Surface` with one `AppNavHost` instead of upstream's separate `Row` and `Scaffold` branches), `MainActivity.kt` (`localizedConfig` keyed on the whole configuration). Keep both on a sync: with two `AppNavHost` calls the open page is lost on every resize |

## 8. Invariants that hold and stay held

`targetSdk = 29` never raised · `:bydauto-stubs` `compileOnly` and absent from the APK · arm64-only ABI · release builds fail without `keystore.properties`, `-PallowUnsignedRelease` is CI-only · lint and detekt baselines frozen, never regenerated to silence a finding · user-facing strings need `values/` and `values-en/` (RU+EN-only strings carry `tools:ignore="MissingTranslation"` so the frozen lint baseline stays clean).
