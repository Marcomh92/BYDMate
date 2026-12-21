# BUG-035 - CruiseModeTest order-dependent Windows flake from unstubbed RuleDao.getAll

- **Status:** OPEN (recorded 2026-12-21 during the review follow-up on commit `4172d39d`; pre-existing, unrelated to the follow-up files)
- **Found by:** plan-author review of commit `4172d39d`
- **Date:** 2026-12-21

## Description

`CruiseModeTest` constructs a real `AutomationEngine`. Engine `init` calls `observeSteeringKeyCodes()` (`app/src/main/kotlin/com/bydmate/app/data/automation/AutomationEngine.kt:224`), which launches a coroutine collecting `ruleDao.getAll()` (`AutomationEngine.kt:229-231`). The test's `RuleDao` mock stubs only `getEnabled()` (`app/src/test/kotlin/com/bydmate/app/data/automation/CruiseModeTest.kt:67-69`, engine constructed at `:71-82`), so `getAll()` is unstubbed. In full-suite Windows runs the resulting failure surfaces order-dependently in the unrelated `CruiseModeTest`; the class passes in isolated reruns.

## Location

- `app/src/main/kotlin/com/bydmate/app/data/automation/AutomationEngine.kt:221-249` (`init` → `observeSteeringKeyCodes` → `ruleDao.getAll().collect`)
- `app/src/test/kotlin/com/bydmate/app/data/automation/CruiseModeTest.kt:59-85` (`setupEngine` mock stubs `getEnabled()` only)

## Expected behavior

`CruiseModeTest` is deterministic in full-suite and isolated runs: the mock answers every DAO call the engine makes during construction, including the `getAll()` flow collected by `observeSteeringKeyCodes`.

## Actual behavior

Under full-suite ordering on Windows the unstubbed `getAll()` call from the engine's init coroutine can fail the test; isolated reruns pass. The failure is attributed to construction side effects, not to cruise-mode logic under test.

## Impact

Low: test-only flake; no production behavior change. It pollutes the Windows baseline signal (the 21-failure BUG-004 set does not include it and stays unchanged), so a full-suite `CruiseModeTest` failure must be re-checked in isolation before being counted against a change.

## Reproduction

Run the full `:app:testDebugUnitTest` suite on Windows; if `CruiseModeTest` fails, rerun the class in isolation (`./gradlew :app:testDebugUnitTest --tests "CruiseModeTest"`) — also record the `AutomationEngine.observeSteeringKeyCodes` / `RuleDao.getAll` stack frames when it fails.
