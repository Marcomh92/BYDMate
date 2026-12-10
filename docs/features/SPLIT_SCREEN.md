---
description: Freeform split-screen contract — session states, toggle, dormancy/restore, persistence, and limits.
keywords: [dormant, toggle, pane, pill, focus]
status: Current
related: [ARCHITECTURE.md, DESIGN_PRINCIPLES.md, ADR-006, AUTOMATION.md]
---
# Split screen

Freeform two-pane layout (`app/src/main/kotlin/com/bydmate/app/split/`): a narrow pane (1/4–1/2 width) plus a wide pane, a control pill, and per-pane app pickers. `SplitSessionManager` owns the state machine and all daemon call ordering; `SplitOverlayController` owns the pill/restore windows; `SplitPreferences` owns persistence.

## Boundaries

In scope: freeform interaction model (`AUTO`, `TAP_FOCUS`, `RAISE_OTHER`), dormancy/restore, pre-split return, narrow side/width settings, session-only swap, diagnostics dump fields.

Out of scope: `TaskOrganizer` or an embedded virtual-display engine (none exists); native 3:7 firmware split (deliberately untouched, no Dormant there); simultaneous interaction with both panes (one-at-a-time focus is the accepted model).

## Session lifecycle

| State | Meaning |
|---|---|
| `Idle` | No session. The watchdog does nothing (`tickLocked` runs on `Active` only) |
| `Active` | Both panes placed and watched. Holds the pair, narrow fraction, pane mode |
| `Dormant` | Off-screen but remembered: pane task ids, narrow fraction, end reason, maximized pane. A later press raises and re-bounds the same tasks instead of relaunching them |

Dormant is entered when a pane leaves the screen but its tasks survive: the firmware maximize button (`MAXIMIZED`, the other pane left freeform), a fullscreen cover, or the native split superseding ours. Native 3:7 sessions never enter Dormant — the firmware owns those panes.

## The single user gesture

Widget taps and the automation toggle action both funnel through `toggleByUser(alwaysStart)` (`SplitSessionManager.kt`); the two callers are `ui/widget/WidgetController.kt` and `data/automation/ActionDispatcher.kt`. The voice agent's `split_screen` tool does not use it — it calls explicit start/exit/mirror/swap verbs (`agent/AgentTools.kt`).

| From | Press does |
|---|---|
| `Active` | Exit (restores the pre-split app, see below); inside the double-tap window the press is `Suppressed`, never an accidental close |
| `Active` + `alwaysStart` (widget rule on platformized firmware) | Restart in place, never exit |
| `Dormant` | `restoreSplit()`: raise/re-bind the remembered tasks |
| `Idle` | Start the saved pair (`NoPair` when none was ever saved) |

## Persistence: menu pair vs session pair

| Store | Lifetime | Source |
|---|---|---|
| Menu pair | Persisted (`bydmate_split` prefs) | What the user picked in Settings; start-from-saved falls back to it |
| Session pair | In memory only, one process = one car power cycle | Last launched/swapped/adopted pair |
| Narrow side | Persisted independently of the pair | Settings → Split screen → "Narrow pane side" (Left \| Right), applies at next start |

Swap/mirror apply to the live session only and vanish at teardown or dormancy (`clearSessionPair`); a fresh start always uses the configured pair and side. The pre-split snapshot (the app in front before the split) expires after 8 h, is dropped when a start fails, and `exit()` raises it last — a launcher target via HOME keypress, a task via id.

## Diagnostics

The settings dump (`ui/settings/DiagnosticDumpWriter.kt`) reports the selected narrow side and, for a dormant session, the reason, maximized pane, and task ids — the on-car triage surface.

## Invariants

- **INV-201 One pane focused at a time.** `AUTO` + 1/3 is behavior-identical to the previous geometry.
- **INV-202 Native sessions never go Dormant.** Only freeform sessions are remembered.
- **INV-203 Restore re-attaches; force-stop is a cold start.** A restore raises live tasks on the healthy path; the force-stop escalation is journaled and is a cold start, not a re-attach.
- **INV-204 Session-only swap never persists.** Teardown/dormancy drops it; fresh starts use the configured pair and side.
- **INV-205 Pre-split snapshot expires.** 8 h max age; dropped on failed start.
- **INV-206 No accidental close.** A press inside the double-tap window of a start/restore never exits the session it just brought up.

## Known limitations

- The pill/restore overlay needs the BYD daemon and display 1: it is not capturable off-car and was reviewed at code level only.
- `TAP_FOCUS` is verified on the owner's car; `STANDARD` pane survival on other firmware is unverified.
- No new write-to-car commands exist here; all new daemon verbs are window-management only (`DPP-002` unaffected).
