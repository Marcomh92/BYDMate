---
description: Freeform split-screen contract — session states, toggle, dormancy/restore, persistence, and limits.
keywords: [dormant, toggle, pane, pill, focus]
status: Current
related: [ARCHITECTURE.md, DESIGN_PRINCIPLES.md, ADR-006, ADR-007, ADR-008, ADR-009, AUTOMATION.md]
---
# Split screen

Freeform two-pane layout (`app/src/main/kotlin/com/bydmate/app/split/`): a narrow pane (1/4–1/2 width) plus a wide pane, a control pill, and per-pane app pickers. `SplitSessionManager` owns the state machine and all daemon call ordering; `SplitOverlayController` owns the pill/restore windows; `SplitPreferences` owns persistence; `split/SplitPillMenu.kt` owns the popup-menu builders (`MenuItem`, `MenuDivider`). Overlay windows wrap content in `BYDMateOverlayTheme` and derive colours from `BydTheme.colors` (never hardcoded) — without the wrapper the overlay compiles but silently ignores appearance modes. Daemon-side placement lives in `helper/LaunchFreeform.kt` (`TX_LAUNCH_FREEFORM`); the app-side binder is `data/vehicle/HelperClient.kt`.

## Boundaries

In scope: freeform interaction model (`AUTO`, `TAP_FOCUS`, `RAISE_OTHER`), dormancy/restore, pre-split return, exit release semantics, post-exit guard, daemon launch placement (atomic start, budgets), narrow side/width settings, session-only swap, in-session app switcher (switch buttons and their Settings toggle, pane-scoped picker, process-lifetime overrides, settings switcher list), diagnostics dump fields.

Out of scope: `TaskOrganizer` or an embedded virtual-display engine (none exists); native 3:7 firmware split (deliberately untouched, no Dormant there, no switcher there); simultaneous interaction with both panes (one-at-a-time focus is the accepted model).

## Session lifecycle

| State | Meaning |
|---|---|
| `Idle` | No session. The watchdog does nothing (`tickLocked` runs on `Active` only) |
| `Active` | Both panes placed and watched. Holds the pair, narrow fraction, pane mode |
| `Dormant` | Off-screen but remembered: pane task ids, narrow fraction, end reason, maximized pane. A later press raises and re-bounds the same tasks instead of relaunching them |

Dormant is entered when a pane leaves the screen but its tasks survive: the firmware maximize button (`MAXIMIZED`, the other pane left freeform), a fullscreen cover, or the native split superseding ours. Native 3:7 sessions never enter Dormant — the firmware owns those panes. A `COVERED` dormancy keeps the backdrop up as its z-order anchor; when the covering app closes, the backdrop's own `onResume` restores the session (`split/SplitStageActivity.kt`), so the split returns instead of the launcher's controls on top.

## The single user gesture

Widget taps and the automation toggle action both funnel through `toggleByUser(alwaysStart)` (`SplitSessionManager.kt`); the two callers are `ui/widget/WidgetController.kt` and `data/automation/ActionDispatcher.kt`. The voice agent's `system_control` split_screen action does not use it — it calls explicit start/exit/mirror/swap verbs (`assistant/capabilities/system/SystemControlTool.kt`).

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
| Narrow side | Persisted independently of the pair | Settings → Screens & Widget → Split (subpage `SCREENS_WIDGET` → `SUBPAGE_SPLIT`, search entry `screens_split`) → "Narrow pane side" (Left \| Right), applies at next start |

Swap/mirror apply to the live session only and vanish at teardown or dormancy (`clearSessionPair`); a fresh start always uses the configured pair and side. The pre-split snapshot (the app in front before the split) expires after 8 h, is dropped when a start fails, and `exit()` raises it last — a launcher target via HOME keypress, a task via id.

## Diagnostics

The settings dump (`ui/settings/DiagnosticDumpWriter.kt`) reports the `feature_enabled:` line with the selected pane mode, narrow side, narrow fraction, and `switch_buttons=` (read live from the preference, so it describes what the last visibility sync used), plus, for a dormant session, the reason, maximized pane, and task ids — the on-car triage surface.

## In-session app switcher

One switch-app button per pane replaces a pane's app mid-session without losing the split and without touching the replaced app. Each button is a separate small `TYPE_APPLICATION_OVERLAY` window (`FLAG_NOT_FOCUSABLE`, icon-only) inside the pane's top-right area, left of the firmware caption; a pane-scoped picker reuses the split overlay window at that pane's bounds. The circle matches the pill button's own circle (56 px circle in a 72 px window, `split/SplitPillView.kt`), so the two affordances read as one family; placement against app captions is still an on-car gate (see Known limitations). Single owner of the installed-app list: `split/SplitAppCatalog.kt` (BYDMate excluded, one entry per package, sorted by label).

| Rule | Behavior |
|---|---|
| Visibility | One predicate owns it (`SplitOverlayController.switchButtonsAllowedNow()`, consumed by both `syncLogicToView()` and `syncSwitchButtons()`): picker closed AND live freeform `Active` session AND non-native panes AND BYDMate itself not foregrounded AND the Settings toggle on. `Idle`/`Dormant` and native sessions therefore never show buttons. Closing a picker re-runs the whole predicate, so it cannot resurrect buttons the toggle hid |
| Settings toggle | Settings → Screens & Widget → Split → "Switch buttons on the windows" (trace id `split_switch_buttons`), inside the freeform-only block after the Window-switching hint and before the narrow-pane width row; persisted as `switch_buttons` in the `bydmate_split` prefs (`SplitPreferences.getSwitchButtonsEnabled()`, default on). Read live on every visibility sync, so it takes effect without a restart — while Settings is open our own app is foregrounded and the buttons are already hidden, and the foreground 1→0 edge re-syncs them with the new value (contrast the interaction mode / width / side rows, which apply at the next split start and say so). While the buttons are off, the pill menu still changes either pane's app |
| Picker | Opened from a switch button or from the pill menu's "app on the left/right" items — the same pane-scoped picker in both cases (`PickerMode.ChangePane`, `paneScoped = true`): semi-transparent scrim inside the target pane only, icon+label grid in the configured order, Cancel button, system-back dismissal. Follows pane-bound changes (mirror/fraction move) while open. The pane-closed recovery picker deliberately stays full-screen: it has no Cancel and its job is the whole dead pane |
| Back key | A pane-closed picker (dead pane, `closedPkg` set) restores the closed app; a voluntary picker (switch button, pill menu) only dismisses. No Cancel button on the pane-closed picker: dismissing it would leave an empty pane |
| Replacement | Launched in the pane's bounds through the atomic path; the replaced task is left running freeform exactly where it is — never force-stopped, never flipped to fullscreen. Z-order is re-asserted over the fresh pane; same-task restores skip the re-assert |
| Persistence | None. Overrides are keyed by pane role (`split/SplitPaneOverrides.kt`), mask the pair at the `SplitPreferences.getLastPair()` read boundary (restore/next-start path), and die with the process. `SplitSessionManager.start(pair)` launches an explicitly supplied pair verbatim; a settings menu-pair change or `clearMenuPair` clears overrides |
| Settings list | Ordered multi-select of all launcher apps (`ui/settings/SettingsSplitSwitcherScreen.kt`, route `split_switcher` reached via `onNavigateToSwitcherApps`, `ui/settings/SplitSwitcherAppsViewModel.kt`), persisted as an ordered CSV (`switcher_apps` in `bydmate_split` prefs). Empty selection means all apps; the picker shows the selection in its order, falling back to all apps when every selected package is gone. Uninstalled packages are filtered at read time; their stale entries stay stored but are skipped when reordering, so a move always changes the visible order by one row |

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
- **INV-211 Picker keeps input focus; only outside touches pass through.** A pane-scoped picker carries `FLAG_NOT_TOUCH_MODAL` and never `FLAG_NOT_FOCUSABLE`: BACK delivery needs focus, and adding `FLAG_NOT_FOCUSABLE` would silently break back-key dismissal. The legacy full-screen picker stays touch-modal.
- **INV-212 changeApp never kills or flips the replaced task.** No `setTaskWindowingMode`, no `forceStop`, no `removeTask` on the replaced pane; it keeps running freeform and is buried by the z-order re-assert.
- **INV-213 Pane overrides are memory-only and read-boundary-only.** Overrides never reach the prefs file; they apply only at the `getLastPair()` read, never inside `start(pair)`. `saveMenuPair`/`clearMenuPair` drop them.
- **INV-214 No two panes track one app task.** A replacement resolving both roles to the same package is ignored; the configured pair stands.
- **INV-215 Same-package exclusion is data-level.** The picker list excludes the other pane's package in `SplitOverlayController`, not only in the grid: two panes never open the same app.
- **INV-216 Reorder steps over stale entries.** `moveUp`/`moveDown` swap with the nearest installed neighbour; uninstalled packages stay stored but never absorb a move.
- **INV-217 Toggle-off survives picker close.** The switch-button predicate is single-sourced (`switchButtonsAllowedNow()`): closing a picker re-runs the full gate including the `switch_buttons` preference, so a toggle-hidden button never comes back until the toggle is re-enabled.
- **INV-218 Overlay windows carry their own theme.** Pill, switch-button, and picker windows wrap content in `BYDMateOverlayTheme` and read `BydTheme.colors`; `SplitPillMenu.kt` holds the popup-menu builders so `SplitPillView.kt` stays under the detekt file-level function-count signature (project rule: fix code, never regenerate the frozen baseline).

## Known limitations

- The pill/restore overlay needs the BYD daemon and display 1: it is not capturable off-car and was reviewed at code level only.
- The per-pane switch button and pane-scoped picker are not renderable off-car and are an explicit on-car release gate (unresolved: caption collision, scrim coverage, 20%-narrow-pane header/grid) — visual completeness is not claimed.
- `TAP_FOCUS` is verified on the owner's car; `STANDARD` pane survival on other firmware is unverified.
- No new write-to-car commands exist here; all new daemon verbs are window-management only (`DPP-002` unaffected).
- The pill's glyph strokes follow `splitPillColors(...).hamburgerLine` (`textPrimary` at 0.70 alpha in dark, 0.78 in light) rather than the pre-v5 flat white at 0.75. The 0.05 delta in dark is deliberate — it keeps the swap, switch-app and hamburger glyphs on one stroke colour — and the light-palette move from white to dark ink is the visibility fix v5's theme system requires.
- The "Switcher apps" settings row is intentionally gated to freeform mode (`if (!nativeMode && !split37Firmware)`). Native 3:7 mode has no switcher-apps surface. The gate predates the v5 sync and is not a merge artifact; do not un-gate it to "restore reachability".
