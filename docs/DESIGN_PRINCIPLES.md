---
description: Non-negotiable architectural rules of BYDMate and why each exists.
keywords: [safety, allow-list, fail-closed]
status: Current
related: [ARCHITECTURE.md, features/AUTOMATION.md]
---
# Design Principles

Rules below override convenience. Each carries an ID for cross-referencing from code reviews and other docs.

- **DPP-001 Safety over features.** The app never touches brakes, steering, cruise control, ADAS, or airbags — no commands for them exist. Rationale: a companion app must not move the car or fight driver assistance; see `README.md` ("Safety: Do No Harm").
- **DPP-002 Writes are allow-listed.** `VehicleApiImpl.doWrite()` resolves every write through `data/vehicle/WriteAllowlist.kt`; an unlisted action returns `VehicleWriteError.AllowlistMiss` and only logs. New write-to-car commands require owner approval via an issue first (`CONTRIBUTING.md`). Rationale: a single reviewable choke point beats per-callsite discipline.
- **DPP-003 Fail closed on unknown state.** Null or stale speed blocks gated actions (`SpeedUnknown` in `data/automation/ActionDispatcher.kt`); fault erase requires fresh P + standstill + recent scan. Rationale: acting on guesses moves glass and metal; refusing is always the safe default.
- **DPP-004 Scope discipline.** In scope: car data (trips, battery, charges), car control (automation, voice), factory-screen output (cluster, HUD, split). Out of scope: external services, own media players, embedding third-party apps, fixing stock head-unit apps — except when BYDMate itself (ADB restore) or a car function (NFC key, phone control, updates) needs it (`CONTRIBUTING.md`). Rationale: one maintainer; breadth kills the project.
- **DPP-005 One binary auto-adapts.** No switches per model or firmware; the app detects capabilities (fid catalog, reported features) and degrades honestly. Rationale: the fleet spans Leopard 3, Sea Lion 07, Song, Atto 3, Seal, Han, DM-i/DM-o hybrids across DiLink 3.0–5.1; per-model branches are unmaintainable and rejected in review.
- **DPP-006 Offline-first core.** Trips, charges, automations, local insights, and the Russian/English offline voice path need no internet; cloud features stay off until a key is entered by hand. Rationale: the car must work in a tunnel and abroad; what leaves the device is documented in `README.md` ("Data & Network").
