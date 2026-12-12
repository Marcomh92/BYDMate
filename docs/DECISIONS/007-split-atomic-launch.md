---
description: Why split panes launch atomically at their final bounds with a runtime fallback.
keywords: [atomic, bounds, split, launch]
status: Accepted
related: [006-split-dormant-sessions.md, 008-split-pane-overrides.md, ../features/SPLIT_SCREEN.md]
---
# ADR-007 Atomic split launch at final bounds

Status: Accepted

## Context

Cold split starts drew each app centered and then jumped it to its side: the task was born with default bounds and re-placed afterwards. The ROM may also silently ignore an `ActivityOptions` launch-at-bounds request.

## Decision

Split callers (`launchPaneLocked`, `changeApp` in `split/SplitSessionManager.kt`) request the atomic path (`LAUNCH_FLAG_ATOMIC_BOUNDS` on `TX_LAUNCH_FREEFORM`, `helper/HelperBinderProtocol.kt`): the daemon births `STANDARD` panes at their final bounds (`helper/LaunchFreeform.kt`). Resolution is capped at 9 s (1.5 s atomic + 7.5 s plain window) inside the 11.5 s placement grace and the 15 s TX budget. When the ROM ignores the atomic request, the attempt latches off for the boot and the plain resolve-and-place path runs. The reply carries the placed task id, validated as freeform on the target display (0 means the caller polls). `HelperClient.launchFreeform` keeps flags 0, so cluster projection keeps its settle-then-place behavior.

## Consequences

No centered-then-jump on ROMs that honor the request; one boot-latched fallback elsewhere. Cost: the extra poll windows and the validation rule live in the daemon launch path.

## Compliance

Capability probe with runtime fallback, never a model/firmware branch (`DPP-005`); window-management verbs only, no new write-to-car commands (`DPP-002`).
