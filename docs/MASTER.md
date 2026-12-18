---
description: Entry point for BYDMate documentation: overview, stack, structure, glossary, and reading path.
keywords: []
status: Current
related: [ARCHITECTURE.md, VOICE_COMMANDS.md, features/SPLIT_SCREEN.md, features/ASSISTANT.md, features/TTS.md]
---
# MASTER.md

BYDMate is an Android app for BYD DiLink: real-world consumption from the BMS, GPS tracks, automation, local AI analytics, a voice assistant in twelve languages, split screen, cluster projection, and HUD.

## Stack

Kotlin, Jetpack Compose (Material3), Android 10+. Gradle build. Vehicle data is accessed through the DiLink system interface and ADB.

## Structure

- `app/src/main/kotlin/com/bydmate/app/` — source: `split/` (split screen), `cluster/` (instrument cluster), `agent/` (voice assistant), `data/` (vehicle, trips, charging), `ui/` (screens and settings)
- `app/src/main/res/values*/` — strings; Russian and English are complete, other languages are partial (untranslated text falls back to Russian)
- `docs/` — project docs (`ARCHITECTURE.md`, `DESIGN_PRINCIPLES.md`, `PATTERNS.md`, `TESTING.md`, `PERFORMANCE.md`), `DECISIONS/` (ADRs), `features/` (subsystem contracts), plus `FORK_SYNC.md` and `VOICE_COMMANDS.md`
- Root `README.md` (English, primary), `README.en.md`, `README.zh.md`; `CHANGELOG.md` — version history

## Glossary

- **Pane** — one of the two halves of the split screen: narrow and wide
- **Pill** — the round indicator button over the split screen that opens the control menu
- **Cluster** — projecting the app onto the dashboard while driving
- **"Advanced" mode** — projection as a separate window on the cluster display (changes the system window-mode setting)
- **Native split** — split screen provided by the firmware, not by BYDMate windows
- **Dormant** — a split session off-screen but remembered (pane task ids kept), restorable without relaunching
- **Switcher** — the per-pane switch-app buttons plus the pane-scoped picker; a mid-session replacement is a process-lifetime override, never persisted
- **Allow-list** — the closed set of vehicle commands the app may send; anything else is refused (DPP-002)
- **Snapshot** — the latest vehicle-data sample held by the service; a missing or stale snapshot blocks gated actions (DPP-003)
- **Output message** — one shown-and-spoken unit of an assistant turn (`agent/AssistantOutput.kt`); a turn can yield several, separated by a 300 ms rendered pause (INV-318/319, INV-409)
- **Info card** — an ephemeral on-screen card under the assistant dialog for a weather, place, or contact tool result (`agent/cards/`); presentation-only, never history, 15 s TTL; during a TTS-enabled voice turn the card is held (`surface=deferred`) until the reply starts speaking (INV-320/321)
- **Session-surface lease** — a pending assistant surface (card, confirmation, choice, or two-step call) pinning the live session past its normal expiry/renewal until released (`agent/SessionSurfaceLease.kt`, ADR-014)
- **Route facts** — live Google Maps destination/remaining time/remaining distance/arrival reported to the assistant (`navdata/NavRouteFacts.kt`); facts expire after 90 s (`ROUTE_FACTS_TIMEOUT_MS`), distinct from the tracked route's 4 h freshness (`NavigationStateStore.MAX_ROUTE_AGE_MS`); unknown fields are omitted, never fabricated (INV-308)
- **Multiple matches** — model-first place ambiguity result (`status:"multiple_matches"` with option labels, no overlay/dial) resolved later via `selection` or an explicit `show_choices=true` overlay request (ADR-015)

## Where to start

1. `README.md` — features, installation, split screen, voice agent
2. `docs/ARCHITECTURE.md` — entry points, packages, data flow, car bridge
3. `docs/TESTING.md` — CI gates, commands, baselines, environment quirks
4. `CHANGELOG.md` — what changed between versions
5. `docs/VOICE_COMMANDS.md` — offline voice commands
6. `app/src/main/kotlin/com/bydmate/app/split/` — split screen: `SplitPreferences`, `SplitSessionManager`, the pill and menu (`docs/features/SPLIT_SCREEN.md` is the contract)
7. `docs/FORK_SYNC.md` — fork maintenance: upstream sync, signed release, signing key
