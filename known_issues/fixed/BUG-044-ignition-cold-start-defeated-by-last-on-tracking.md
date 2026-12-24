# BUG-044 - Ignition cold-start/quickboot START edges defeated by powered last-on tracking

- **Status:** FIXED 2026-12-23 (`IgnitionSource.kt`: cold-start rule compares against the seeded `seededLastOnWallMs` baseline; `IgnitionSourceTest` 12/12 and `CarSignalsTrackerTest` 11/11 pass; `:app:detekt` clean)
- **Found by:** P8-T1 tests, 2026-12-23
- **Location:** `assistant/signals/IgnitionSource.kt` - `onTick` last-on tracking (lines 179-185) vs `countsAsStartLocked` (lines 209-217)

## Description

While powered, every tick overwrites the in-memory `lastOnAtWallMs` with the current wall time.
`countsAsStartLocked` then compares against that live-tracked value instead of the seeded
persisted last-on. Because `powered` is already true on the first ticks of the 3 s
`driveReady` hold, the seeded value (absent, >10 minutes old, or before a quickboot wake) is
destroyed before the hold completes, so the first drive-ready transition of an uptime counts
as a start in none of the plan's cold-start cases:

- first-ever on (no last-on history) - plan Section 4.8.6 / P8-U1 acceptance;
- quickboot wake after the last on;
- last-on older than `COLD_START_GAP_MS` (10 minutes) after a process restart.

Only the process-restart-mid-drive case behaves as specified (no start), because every case
currently yields no start.

## Expected behavior

Plan Section 4.8.6: "the first 'on' seen after a process start or a quickboot wake counts as
a start if no start is recorded in this uptime, and the last-on time is more than 10 minutes
old or a quickboot wake happened since then; a process restart mid-drive is therefore not a
new start." The cold-start comparison must use the last-on seeded at process start (persisted
value), not the value being tracked forward while powered.

## Impact

START edges from `CarSignalsTracker` (first drive of day, briefing, car-start reminders,
drive clock reset) can fail to fire on the first drive after a cold start or quickboot wake -
the exact cases the drive-start briefing and first-drive logic exist for.

## Reproduction

`app/src/test/kotlin/com/bydmate/app/assistant/signals/IgnitionSourceTest.kt`:
`powerState 2 becomes drive-ready only after the three second hold`,
`quickboot wake after the last on counts as a start`,
`a last-on older than the cold-start gap counts again after restart`.
All three fail with `start=false` at the ready tick; marked `// KNOWN BUG (BUG-044)`.

## Resolution (2026-12-23)

`IgnitionSource` now keeps two last-on values: `seededLastOnWallMs` is the cold-start baseline,
set only by `seedLastOnWall` (from the settings last-on value and the persisted last-state row's
`onTs`) and never moved by live tracking; `lastOnAtWallMs` stays the live-tracked value used for
persistence, the OFF clamp and the periodic `storeLastOn`. `countsAsStartLocked` compares the
seeded baseline (and the persisted last-off) against `lastOffAt()`, `COLD_START_GAP_MS` and
`lastBootAt()`, so the first `driveReady` transition of an uptime sees the persisted last-on:
absent, older than 10 minutes, off since, or booted since (quickboot wake) all count as a
start, while a mid-drive process restart with a recent last-on still does not. Hold rules,
persisted last-off updates, the START-wins-tick rule and last-on tracking/clamping are unchanged.
