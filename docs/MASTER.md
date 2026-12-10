---
description: Entry point for BYDMate documentation: overview, stack, structure, glossary, and reading path.
keywords: []
status: Current
related: [VOICE_COMMANDS.md]
---
# MASTER.md

BYDMate is an Android app for BYD DiLink: real-world consumption from the BMS, GPS tracks, automation, local AI analytics, a voice assistant in ten languages, split screen, cluster projection, and HUD.

## Stack

Kotlin, Jetpack Compose (Material3), Android 10+. Gradle build. Vehicle data is accessed through the DiLink system interface and ADB.

## Structure

- `app/src/main/kotlin/com/bydmate/app/` — source: `split/` (split screen), `cluster/` (instrument cluster), `agent/` (voice assistant), `data/` (vehicle, trips, charging), `ui/` (screens and settings)
- `app/src/main/res/values*/` — strings; Russian and English are complete, other languages are partial (untranslated text falls back to Russian)
- `docs/` — documentation for developers and users
- Root `README.md` (English, primary), `README.en.md`, `README.zh.md`; `CHANGELOG.md` — version history

## Glossary

- **Pane** — one of the two halves of the split screen: narrow and wide
- **Pill** — the round indicator button over the split screen that opens the control menu
- **Cluster** — projecting the app onto the dashboard while driving
- **"Advanced" mode** — projection as a separate window on the cluster display (changes the system window-mode setting)
- **Native split** — split screen provided by the firmware, not by BYDMate windows

## Where to start

1. `README.md` — features, installation, split screen, voice agent
2. `CHANGELOG.md` — what changed between versions
3. `docs/VOICE_COMMANDS.md` — offline voice commands
4. `app/src/main/kotlin/com/bydmate/app/split/` — split screen: `SplitPreferences`, `SplitSessionManager`, the pill and menu
5. `docs/FORK_SYNC.md` — fork maintenance: upstream sync, signed release, signing key
