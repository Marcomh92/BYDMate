# BUG-048 - initiative gap blocks the due phase of the same alert

- **Status:** FIXED 2026-12-24 (production readiness, D-3 initiative fixes; see Resolution)

**Severity:** Medium (PRO-02 family) · **Found:** W-19b test pass, 2026-12-24
**Failing test:** `GoldenReadinessFixtureTest.D3 the due phase of the same alert is not blocked by the gap`

## Description

D-3: "Leave in 10 minutes" (lead) and "Time to leave" (due) for the same event count as one
alert and don't block each other. `LeaveTimeMonitor` stamps both phases with the same
`alertKey` (`leave:<eventKey>`, `LeaveTimeMonitor.kt:718-719`) but different `dedupeKey`s
(`lead:<key>` / `due:<key>`).

`InitiativeEngine` honours the shared alert only for the per-drive maximum
(`alertKeyOf`/`exceedsPerDriveLocked`). The 10-minute gap hold (`gapHeldLocked`,
`InitiativeEngine.kt:726,732-736`) applies to **every** P2 item delivered after the last P2,
with no same-alert exemption. So the due phase is gap-held behind the lead delivery — and
because a leave-time item carries the 5-minute TTL (`LEAVE_TIME_TTL_MS`), it expires before
the 10-minute gap ends and is dropped. The driver hears "leave in 10 minutes" but never
"Time to leave".

## Expected vs actual

Expected: the due phase of the same alert is delivered inside the lead's gap (one alert).
Actual: held by `HoldReason.Gap`, then dropped `EXPIRED`.

## Impact

The at-leave-by alert is lost whenever the lead alert was spoken — the exact PRO-02 failure
("Time to leave" normally lost after "Leave in 10 minutes") in reduced form: deferral fixed
the drop for distinct alerts, but the same-alert pair still loses its second phase to TTL.

## Reproduction

`GoldenReadinessFixtureTest` D3 same-alert test, on a raw production-default
`InitiativeEngine`: deliver lead (alertKey `leave:e1`), submit due (same alertKey) at +60 s,
`tick()` returns null. Run:
`./gradlew :app:testDebugUnitTest --tests "*GoldenReadinessFixtureTest*"`

## Fix direction (production owner, W-08 lane)

Exempt an item from the gap hold when its `alertKeyOf` equals the last delivered P2 alert's
key (track the last delivered alert key alongside `lastP2DeliveredAtMs`), keeping the
per-drive maximum semantics unchanged. Do not special-case LEAVE_TIME in the monitor.

## Resolution (2026-12-24)

Fixed in the initiative engine's D-3 gap handling: an item inside the gap for the same alert as the last delivered item is no longer gap-held into expiry (the gap defers instead of dropping, and lead/due phases of one alert count as one alert). Pinned by `GoldenReadinessFixtureTest` (D3 same-alert case) on production engine defaults and the W-08 readiness suite (`InitiativeReadinessW08Test`).
