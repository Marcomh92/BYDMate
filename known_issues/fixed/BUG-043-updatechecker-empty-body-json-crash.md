# BUG-043 - UpdateChecker empty response body crashes JSONObject parsing instead of failing cleanly

- **Status:** FIXED 2026-12-23 (`UpdateChecker.kt:90-91`: empty/whitespace-only body now throws `IOException("Empty response from GitHub")`; KDoc updated; `UpdateCheckerAssetSelectionTest` 9/9 pass)
- **Found by:** `:app:testDebugUnitTest --tests "com.bydmate.app.service.UpdateCheckerAssetSelectionTest"` gate run (P9-T1), after fixing the test's response construction (see below)
- **Date:** 2026-12-23

## Description

`UpdateChecker.checkForUpdate` guards an empty GitHub response with a null check only:

```kotlin
response.body?.string() ?: throw IOException("Empty response from GitHub")
```

A real wire-empty HTTP body is not null — OkHttp delivers it as the empty string `""`. The guard therefore does not fire, and execution falls through to `JSONObject(body)` at the next line, which throws `org.json.JSONException` ("A JSONObject text must begin with '{' at character 0"). Every other failure path in `checkForUpdate`/`selectApkUrl` throws an `IOException` with a precise message; an empty body is the one failure that escapes as an unchecked JSON exception with an unrelated message.

The originally written test (`UpdateCheckerAssetSelectionTest`, null-body interceptor response) could not even reach this code: OkHttp's `RealInterceptorChain` rejects a 200 response with no body (`IllegalStateException: interceptor ... returned a response with no body`). The test construction was fixed to a faithful wire-empty `""` body, which exposed the production gap above.

## Location

- `app/src/main/kotlin/com/bydmate/app/service/UpdateChecker.kt:89-92` (null-only guard, then unchecked `JSONObject(body)`)
- Exposing test: `app/src/test/kotlin/com/bydmate/app/service/UpdateCheckerAssetSelectionTest.kt` — `an empty GitHub response body fails instead of parsing` (marked `KNOWN BUG (BUG-043)`)

## Expected behavior

An empty (or whitespace-only) GitHub response body fails with `IOException("Empty response from GitHub")`, matching the intent of the existing guard at UpdateChecker.kt:89 — e.g. treat an empty string like a null body (`response.body?.string()?.takeIf { it.isNotEmpty() } ?: throw ...`), or catch the JSON parse failure and rethrow as that `IOException`.

## Actual behavior

A wire-empty body propagates `org.json.JSONException` out of `checkForUpdate` instead of the intended `IOException("Empty response from GitHub")`. Current callers catch broad `Exception` (`SettingsViewModel.checkForUpdate`, AppNavigation auto-check), so the app does not crash — the user instead sees a generic/offline-style failure rather than the precise empty-response message, and any future caller catching only `IOException` would miss it.

## Impact

Low: an empty GitHub API body is rare (GitHub returns JSON or an HTTP error status), and both current callers swallow broad exceptions. The defect breaks the `checkForUpdate` failure contract (all failures are `IOException` with stable messages, pinned by `UpdateCheckerAssetSelectionTest`).

## Reproduction

Run `./gradlew :app:testDebugUnitTest --tests "com.bydmate.app.service.UpdateCheckerAssetSelectionTest"` — `an empty GitHub response body fails instead of parsing` fails with `org.json.JSONException` escaping `checkFailure` (which catches only `IOException`). The test carries a `KNOWN BUG (BUG-043)` comment and must be kept until the production fix lands.
