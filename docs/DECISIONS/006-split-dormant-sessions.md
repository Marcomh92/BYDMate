---
description: Why phase 2 split uses Dormant sessions, restore-instead-of-relaunch, and session-only swap.
keywords: [dormant, restore, split]
status: Accepted
related: [../features/SPLIT_SCREEN.md, ../ARCHITECTURE.md, 007-split-atomic-launch.md, 008-split-pane-overrides.md]
---
# ADR-006 Dormant split sessions with restore instead of relaunch

Status: Accepted

## Context

On the car, freeform `RECENTS` panes share one root task, so only the top pane was focusable/tappable; the firmware's own split offers only a fixed ~59% layout and cannot be extended. Two behaviors hurt: re-summoning a covered split relaunched both apps (multi-second black screen), and the firmware maximize button destroyed the session with no way back.

## Decision

A session has three states — `Idle`, `Active`, `Dormant` (`split/SplitSessionManager.kt`). Dormant keeps the pane task ids so a later press raises and re-bounds the same tasks; the watchdog stops structurally because `tickLocked` runs on `Active` only. The firmware maximize button leaves a restore affordance instead of tearing down. Swap/mirror stay session-only and never persist, so a fresh start always uses the configured pair and side. `exit()` releases without killing: it changes no pane windowing mode and force-stops nothing, raises the pre-split app last (8 h snapshot, launcher targets via HOME keypress), and the next start re-attaches the same tasks. A `COVERED` dormancy keeps the backdrop as its z-order anchor, restored by the backdrop's own `onResume`.

## Consequences

Re-summoning a covered split re-attaches tasks instead of relaunching them; the pre-split app returns on exit. Cost: the state machine and restore path (raise/re-bind/force-stop escalation) are the most intricate part of the split code; the pill/restore overlay is not capturable off-car and was reviewed at code level only.

## Compliance

Native 3:7 sessions never enter Dormant (untouched firmware behavior). No model/firmware gates (`DPP-005`); no new write-to-car commands (`DPP-002`).
