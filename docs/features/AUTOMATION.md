---
description: Automation subsystem contract - WHEN-THEN rules, safety gates, sharing, and test runs.
keywords: [rules, triggers, cooldown]
status: Current
related: [DESIGN_PRINCIPLES.md, ARCHITECTURE.md]
---
# Automation

WHEN→THEN rules (`data/automation/`): parameter triggers fire vehicle commands and side actions. Up to 50 rules; evaluation and dispatch run in the background service (`service/TrackingService.kt`).

## Boundaries

In scope: triggers (SOC, speed, temperature, gear, doors/windows/trunk states, geofence places, time windows, steering-wheel keys, widget taps, voice phrases, `service_start` — the BYDMate service (re)start, screen-on gated, not a car start — internet, seat belts, rain, key-fob battery, lights, charging, climate — edge sources arrive as events, the rest by polling. The shared signal detectors in `data/automation/triggers/` (approach, leave, car-start, park, thresholds) serve assistant reminders (`data/reminders/`); they are not automation rule kinds — the optional reminder-style automation triggers were not shipped), vehicle commands (windows, climate, seats, sunroof, locks, body, light, mirrors, drive mode, fridge, heating), and side actions (notification, TTS, agent query, Telegram report, app launch/close, media, navigation route, URL, projection, split screen, sentry, hotspot, screen off/on, volume, Back/Home, Wait up to 24 h, Toggle).

Out of scope: anything DPP-002/DPP-003 forbids (power-off, CAN bus, shell — blocked on every dispatch path); module fault erase is not reachable from rules (manual-only in the Tech panel).

## Invariants

- **INV-101 Edge trigger.** A rule fires only on a false→true transition, not on every poll. A cabin already past the threshold at startup does not fire the rule — pair it with a "BYDMate startup" condition to re-check on boot (`README.md`, "Checking a Condition").
- **INV-102 Speed gates.** Sunroof opens blocked above 80 km/h, windows above 120 km/h, door unlock above 30 km/h, front-trunk open only at standstill, terrain/off-road modes only below 15 km/h (`DriveMode.TERRAIN_MAX_SPEED_KMH`, rounded up so 15.9 cannot slip). Enforcement: `data/automation/ActionDispatcher.kt`, `data/vehicle/DriveModeChannel.kt`.
- **INV-103 Unknown speed fails closed.** Null or stale speed blocks every gated action (`SpeedUnknown` family in `ActionDispatcher`); the rule logs instead of acting.
- **INV-104 Ask-before-run is a real gate.** With the toggle on, a Cancel/Run prompt waits 15 s (30 s via notification when overlay permission is missing); no answer cancels the action.
- **INV-105 Test runs use the same dispatch path.** The editor "Test run" button and the single-command green arrow dispatch through `ActionDispatcher.dispatch()` with the live snapshot — gates apply identically. Extra strictness: gated actions need a snapshot fresher than 10 s (`TEST_RUN_MAX_SNAPSHOT_AGE_MS`) with the service running; only triggers, cooldown, and confirmations are skipped.

## Shared reminder detectors (readiness corrections D-10/D-15)

The shared detectors in `data/automation/triggers/` serve assistant reminders (`data/reminders/ReminderEngine.kt`); they are still not automation rule kinds (decision O-5: no `car_start`/`place_approach`/`park` automation triggers).

- **Three power states (D-10).** Power is ON/OFF/UNKNOWN (`assistant/signals/PowerState.kt`). UNKNOWN blocks neither the link nor pairing and does not count as off; a gap in samples longer than 2 hours counts as off then on; READY dropping while power stays on is not a new drive and does not replay start-of-drive items or forget "be quiet".
- **Park is noticed while the car can still talk (D-15).** A park reminder fires when gear P is followed by READY going off, or after 60 s in P, whichever comes first — not at power-off, when speech is already held. If speech is no longer possible, the item is kept and introduced as an earlier reminder at the next start.
- **Reminder firing discipline.** Only a GPS fix better than 50 m and younger than 10 s arms, disarms or fires a place reminder; route-based firing requires the current guidance target to be that place and the car to have left it since the reminder was made; a cancelled, deleted or completed reminder cancels its already-queued announcement; pending reminders are never purged; finished rows are not refreshed by phone checks.

## Sharing and import

Rules export to `bydmate_rule_<name>.json` in Download with phone numbers, contact names, place links, URL credentials, and key-like URL parameters stripped; notification/phrase texts, agent prompts, and route points stay and must be reviewed before sending. Import previews the effective configuration and adds the rule turned off. See `README.md` ("Share and Import an Automation").

## Dependencies

Needs: live vehicle snapshot + fid catalog (`data/nativestack/`), `VehicleApi` allow-list (`data/vehicle/`), places store, Telegram/report path for report actions. Provides: `AutomationEngine` trigger evaluation to the log/journal UI.
