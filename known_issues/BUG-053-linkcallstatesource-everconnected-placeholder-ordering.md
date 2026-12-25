# BUG-053 - LinkCallStateSource link-loss race guard depends on observing the initial placeholder false

- **Status:** OPEN (recorded 2026-12-24 during final W-24 re-review; Low, theoretical)
- **Found by:** W-24 final re-review (`v3ready-final-review-1.md`, Low 3)
- **Date:** 2026-12-24

## Description

The LNK-6 reset race guard in `assistant/phonelink/LinkCallStateSource.kt` tracks whether a real link session was ever seen (`everConnected`) so that a push published before any connection (bench / app-startup, TST-5) is accepted, while a late push arriving after a real session loss is rejected (`awaitingReconnect`). `everConnected` becomes true only after a `linkConnected` transition `false -> true` had its `false` observed (`sawDisconnected`), or when `onCallStatePush` runs while `linkConnected` is true (`LinkCallStateSource.kt:111-143`).

If the collector's first observed `linkConnected` value is `true` because a real session connected before collection started (rather than the gate's startup placeholder), then a subsequent `false` sees `sawDisconnected == false`, leaving `everConnected == false` and `awaitingReconnect == false`; a push racing that disconnect could then be accepted after `reset()`. `reset()` still clears the stored state before the push runs, so the stale state would only reappear for such a late push — narrow and not reproducible in tests. The KDoc at `:22-28` could also state the placeholder/ordering assumption more explicitly.

## Location

- `app/src/main/kotlin/com/bydmate/app/phonelink/LinkCallStateSource.kt:62-69,95-160` (`sawDisconnected`, `everConnected`, `awaitingReconnect`, `onLinkConnectedChanged`, `onCallStatePush`)

## Expected behavior

Any loss of a real live session should enable the awaiting-reconnect rejection regardless of whether the collector observed the gate's initial `false` placeholder, and the invariant should be documented at the class.

## Actual behavior

Detection relies on seeing the initial `false` (or on a push while connected); if the first observed value is `true`, the post-loss rejection state is not armed.

## Impact

Low/theoretical: only a `calls.state` push emitted during the same instant as a real session loss could repopulate call state while disconnected; the next reset/connection or calls-off clears it. No bench or unit-test failure.

## Reproduction

Requires a unit harness that sets `linkConnected` true before the collector starts, then emits false and a queued push; not reachable with the current provider ordering in production (the gate starts true, the manager's initial `LinkState` emission sets it false, then real connections go false -> true).
