---
description: Why mid-session pane replacements are process-lifetime in-memory overrides applied at the pair-read boundary.
keywords: [override, switcher, split, session]
status: Accepted
related: [006-split-dormant-sessions.md, 007-split-atomic-launch.md, ../features/SPLIT_SCREEN.md]
---
# ADR-008 Process-lifetime pane overrides for the in-session app switcher

Status: Accepted

## Context

The split pair is persisted (`SplitPreferences` menu pair) and a session pair lives in memory for one process. The app switcher lets the driver replace one pane's app mid-session; persisting that replacement would silently rewrite the user's configured pair, while re-launching the replaced app elsewhere (or killing it) would destroy its state.

## Decision

A replacement is recorded as a process-lifetime in-memory override keyed by pane role (`split/SplitPaneOverrides.kt`), applied as a mask at the `SplitPreferences.getLastPair()` read boundary (the restore/next-start path). `SplitSessionManager.start(pair)` launches an explicitly supplied pair verbatim and is never rewritten. The replaced task is left running freeform — never force-stopped, never flipped to fullscreen — and z-order is re-asserted over the fresh pane. Any settings menu-pair change (`saveMenuPair`) or `clearMenuPair` drops all overrides; a replacement resolving both roles to one package is ignored.

## Consequences

Mid-session swaps survive re-summons within the process but never leak into the configured pair; a restart always opens the configured pair. Cost: the mask must be re-applied on every `getLastPair()` read, and same-package guarding lives in the override function plus the picker's data-level exclusion (`INV-213`, `INV-214`, `INV-215`).

## Compliance

Memory-only by design — no prefs writes, no model/firmware branch (`DPP-005`); window-management verbs only, no new write-to-car commands (`DPP-002`).
