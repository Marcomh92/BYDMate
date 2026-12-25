# BUG-050 - failed calendar travel answers are retried every refresh cycle (CAL-14/PRO-16)

- **Status:** FIXED 2026-12-24 (production readiness W-10/CAL-14 fix; see Resolution)

**Severity:** Medium (CAL-14/PRO-16 family) · **Found:** W-08..W-11 named-test pass, 2026-12-24
**Failing test:** `CalendarReadinessW10Test.CAL-14 a failed travel answer is not retried on the following refresh cycles`

## Description

CAL-14 requires attempts to be counted, not successes, and 4xx (403) answers not to be
retried. The snapshot ticker in `CalendarService` instead force-recomputes travel on every
10-minute cycle (`forceTravel = true` on the ticker path), so a failed travel answer is
re-asked on every cycle for as long as the event stays monitored. Non-forced rebuilds reuse
the previous entry (including the recorded failed attempt), but the forced path bypasses
that reuse unconditionally.

Note on the seam: `PortFailure` has no HTTP-status kind, so the test models a 403 with
`TravelTimeOutcome.Failure(PortFailure.FAILED)` — the outcome the calendar seam receives for
a backend failure. At this seam a 403 and a transient failure are indistinguishable, which
is itself part of the gap: the "do not retry 4xx" rule cannot be honoured per-attempt
without either counting attempts at this layer or carrying the client-error distinction up
from the Routes client (which already detects `HTTP 4xx` in `GoogleRoutesDetourClient`).

## Expected vs actual

Expected: after a failed travel answer for a monitored event, subsequent refresh cycles do
not re-ask until the event, its location, or the leave-by inputs actually change.
Actual: each of the six simulated 10-minute cycles issues fresh travel requests for both
monitored events despite the previous cycle's failure.

## Impact

Paid Google Routes requests repeat every 10 minutes per monitored event for the whole drive
whenever the backend keeps failing (e.g. a revoked key answering 403) — the exact waste
CAL-14 was filed to stop. Successful answers still refresh per cycle, which is intended for
traffic-aware leave times.

## Reproduction

`CalendarReadinessW10Test` CAL-14 failed-answer case: two located monitored events through
the shared `CalendarHarness` with a virtual-time service, travel outcome `Failure(FAILED)`,
six `LEAVE_BY_REFRESH_MS` advances — request count grows instead of staying at the initial
attempts. Run: `./gradlew :app:testDebugUnitTest --tests "*CalendarReadinessW10Test*"`

## Fix direction (production owner, W-10 lane)

Record the failed attempt in the snapshot entry (the non-forced path already reuses it) and
make the forced ticker honour a recent failed attempt for the same event+location — e.g.
skip the forced recompute while the previous entry has no leave time and its attempt is
younger than the refresh interval — or thread a client-error failure kind up from
`TravelTimeService` so 4xx answers settle as terminal for that event+location.

## Resolution (2026-12-24)

Fixed in `CalendarService.buildSnapshotLeave`: a recorded failed attempt (snapshot entry with no leave time for the same event/start/location) is reused on forced ticker refreshes instead of being recomputed every cycle; successful entries still refresh per cycle, and a changed event or location recomputes. The port seam still cannot distinguish HTTP 4xx from other `PortFailure`s, so every failure for the cached event+location counts as a recorded attempt at this layer. Pinned by `CalendarReadinessW10Test` (CAL-14 cases).
