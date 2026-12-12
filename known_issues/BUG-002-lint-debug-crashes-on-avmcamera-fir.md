# BUG-002 — `:app:lintDebug` aborts on a lint-internal FIR crash in `AVMCamera.kt`

**Status:** OPEN (environment / toolchain, not an app defect)
**Found:** 2026-12-11, on the split-screen switcher follow-up working tree
**Environment:** JBR 21.0.11, Android SDK 34 platform / build-tools 36.0.0, `bash ./gradlew`

## Symptom

`./gradlew :app:lintDebug` fails after ~2 minutes with a lint analysis crash, not a lint finding:

```
Unexpected failure during lint analysis of AVMCamera.kt
(this is a bug in lint or one of the libraries it depends on)
Error while resolving org.jetbrains.kotlin.fir.declarations.impl.FirFileImpl
from RAW_FIR to ANNOTATION_ARGUMENTS
... LLFirModuleLazyDeclarationResolverKt.handleExceptionFromResolve
```

The crash is reported per file and then the task aborts, so no lint report is produced.

## Impact

The `CONTRIBUTING.md` PR gate (`:app:testDebugUnitTest :app:lintDebug :app:detekt`) cannot be run
locally in this environment, and CI's always-on lint leg may hit the same crash.

## Evidence it is unrelated to current work

- `AVMCamera.kt` is outside `app/src/main` and is not part of any change in this tree
  (`git diff --name-only HEAD` does not list it; `git status` is clean for it).
- `:app:compileDebugKotlin`, `:app:detekt` and the focused test suites pass on the same tree.
- `:app:assembleRelease` (including `lintVitalRelease`) succeeds, so the *vital* lint pass is fine —
  only the full `lintDebug` analysis crashes.

## Likely direction (unconfirmed)

Kotlin FIR / lint version skew in the AGP–Kotlin combination used by this fork. Worth checking
whether the crash reproduces on a pristine upstream checkout at the same commit; if it does, it is
an upstream/toolchain issue and should be raised with the dependency versions rather than patched
in app code.

## Workaround until fixed

Use `:app:detekt` + `:app:compileDebugKotlin` + the focused tests locally, and rely on CI for lint;
or pin the lint/Kotlin versions that avoid the FIR path.
