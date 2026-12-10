---
description: Freeform split-screen contract — session states, toggle, dormancy/restore, persistence, and limits.
keywords: [dormant, toggle, pane, pill, focus]
status: Current
related: [ARCHITECTURE.md, DESIGN_PRINCIPLES.md, ADR-006, ADR-007, AUTOMATION.md]
---
# Split screen

Freeform two-pane layout (`app/src/main/kotlin/com/bydmate/app/split/`): a narrow pane (1/4–1/2 width) plus a wide pane, a control pill, and per-pane app pickers. `SplitSessionManager` owns the state machine and all daemon call ordering; `SplitOverlayController` owns the pill/restore windows; `SplitPreferences` owns persistence. Daemon-side placement lives in `helper/LaunchFreeform.kt` (`TX_LAUNCH_FREEFORM`); the app-side binder is `data/vehicle/HelperClient.kt`.

## Boundaries

In scope: freeform interaction model (`AUTO`, `TAP_FOCUS`, `RAISE_OTHER`), dormancy/restore, pre-split return, exit release semantics, post-exit guard, daemon launch placement (atomic start, budgets), narrow side/width settings, session-only swap, diagnostics dump fields.

Out of scope: `TaskOrganizer` or an embedded virtual-display engine (none exists); native 3:7 firmware split (deliberately untouched, no Dormant there); simultaneous interaction with both panes (one-at-a-time focus is the accepted model).

## Session lifecycle

| State | Meaning |
|---|---|
| `Idle` | No session. The watchdog does nothing (`tickLocked` runs on `Active` only) |
| `Active` | Both panes placed and watched. Holds the pair, narrow fraction, pane mode |
| `Dormant` | Off-screen but remembered: pane task ids, narrow fraction, end reason, maximized pane. A later press raises and re-bounds the same tasks instead of relaunching them |

Dormant is entered when a pane leaves the screen but its tasks survive: the firmware maximize button (`MAXIMIZED`, the other pane left freeform), a fullscreen cover, or the native split superseding ours. Native 3:7 sessions never enter Dormant — the firmware owns those panes. A `COVERED` dormancy keeps the backdrop up as its z-order anchor; when the covering app closes, the backdrop's own `onResume` restores the session (`split/SplitStageActivity.kt`), so the split returns instead of the launcher's controls on top.

## The single user gesture

Widget taps and the automation toggle action both funnel through `toggleByUser(alwaysStart)` (`SplitSessionManager.kt`); the two callers are `ui/widget/WidgetController.kt` and `data/automation/ActionDispatcher.kt`. The voice agent's `split_screen` tool does not use it — it calls explicit start/exit/mirror/swap verbs (`agent/AgentTools.kt`).

| From | Press does |
|---|---|
| `Active` | Exit: releases the panes (see below); inside the double-tap window the press is `Suppressed`, never an accidental close |
| `Active` + `alwaysStart` (widget rule on platformized firmware) | Restart in place, never exit |
| `Dormant` | `restoreSplit()`: raise/re-bind the remembered tasks |
| `Idle` | Start the saved pair (`NoPair` when none was ever saved); inside 800 ms of an exit the press is `Suppressed` (post-exit guard, see below) |

## Exit releases; it does not kill

`exit()` performs no `setTaskWindowingMode`, `forceStop`, or `removeTask`: both pane tasks stay live freeform windows, the pre-split target (app task or launcher) is raised last, and the journal records `end EXIT` / `end EXIT <pair> (native)` plus `exit took <n>ms`. The next start re-attaches the same tasks through the raise path. Rationale: flipping a pane back to fullscreen relaunches its activity (media stops, UI state lost); leaving panes untouched preserves both apps.

A toggle press on `Idle` within 800 ms of an exit returns `Suppressed` — the companion key can emit a second DOWN, and a queued automation rule follows the same press. The guard is armed before the `Idle` state becomes observable; `alwaysStart` presses are suppressed too.

## Launch placement (daemon)

Resolution is capped at 9 s (1.5 s atomic window + 7.5 s plain window) inside the 11.5 s placement grace and the 15 s TX budget (`helper/LaunchFreeform.kt`). A best-effort atomic start (`ActivityOptions` + `IActivityManager.startActivityAsUser`, `STANDARD` panes only) births the task at its final bounds, so panes no longer draw centered and then jump; it latches off for the boot when the ROM silently ignores it. The early pin runs only on that atomic path; the cluster projection path keeps its settle-then-place behavior. `TX_LAUNCH_FREEFORM`'s reply carries the placed task id, validated as freeform on the target display (0 means the caller polls); a resolution budget exhausted after the app launched is logged. The split callers (`launchPaneLocked`, `changeApp`) request the atomic path; `HelperClient.launchFreeform` keeps flags 0, so cluster projection is unchanged.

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
- **INV-207 Exit releases, never kills.** Exit changes no pane windowing mode and force-stops nothing; panes stay live freeform windows and the next start re-attaches them through the raise path.
- **INV-208 Post-exit guard.** An `Idle` press within 800 ms of an exit is `Suppressed`, including `alwaysStart` presses; the guard arms before `Idle` becomes observable.
- **INV-209 COVERED keeps the backdrop anchor.** `restoreSplit(alreadyResumed)` skips the backdrop `show()` wait only on the backdrop's own `onResume` (already resumed; the deferred would time out after 2 s); every other entry (key toggle, pill restore, same-pair start) fronts the backdrop.
- **INV-210 Tracked task id is freeform-on-display or nothing.** The daemon reports a task id only when it is freeform on the target display; 0 means the caller polls. The atomic launch is a capability probe with a runtime fallback, never a model/firmware branch.

## Known limitations

- The pill/restore overlay needs the BYD daemon and display 1: it is not capturable off-car and was reviewed at code level only.
- `TAP_FOCUS` is verified on the owner's car; `STANDARD` pane survival on other firmware is unverified.
- No new write-to-car commands exist here; all new daemon verbs are window-management only (`DPP-002` unaffected).
