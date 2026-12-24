---
description: Accepted upstream divergences D1-D9 the fork keeps on purpose across syncs.
keywords: [fork, upstream, divergence, sync]
status: Accepted
related: [../FORK_SYNC.md, ../features/SPLIT_SCREEN.md, 006-split-dormant-sessions.md]
---
# ADR-009 Permanent fork divergences from upstream

Status: Accepted

## Context

The fork (origin `Marcomh92/BYDMate`) absorbs upstream (`AndyShaman/BYDMate`) via merge, currently tag v5.0.0 as version identity `5.0.0-fork.N` (`versionCode 538+`, `app/build.gradle.kts`). Each sync surfaces diffs that look like conflicts but are deliberate fork choices. Without a written record, a future syncer "resolves" them toward upstream and silently deletes fork behavior.

## Decision

The nine divergences in `docs/FORK_SYNC.md` §7 are permanent. Syncs preserve them; only an explicit new ADR retires one. In summary: **D1** split-screen UI/behavior differs from upstream, including the deliberate deletion of upstream's `dismissReplacedTask` (present at v4.7.1 and v5.0.0, absent from the fork) — a lost-looking upstream hunk that must not be restored, because the fork releases the replaced task rather than re-windowing it (`INV-212`); **D2** extra `split_switcher` route + split subpage + search entry; **D3** English `README.md`/`README.en.md`, with the fork's per-pane switch buttons and switcher-apps editor documented only in `README.md`; **D4** `Automation` as the RU-search assertion, which also means `guide_ru` ships English prose by design; **D5** `5.0.0-fork.N` / `538+` version identity; **D6** fork-only docs/ADRs/`known_issues/`; **D7** fork update-check endpoint with upstream-hosted model-asset URLs; **D8** assistant v2 is fork-owned: the `assistant/**` harness (ADR-016) directly replaced upstream's `agent/` design, so upstream agent changes are ported by hand into the harness shape, never merged as `agent/` code; **D9** assistant v3 phone link is fork-only: the `phonelink/**` car role of the BYDMate Link Protocol v1.0 (`docs/LINK_PROTOCOL.md`, ADR-021), SYSTEM turns/initiative engine, proposals and phone capabilities (calendar, reminders, messages, calls) have no upstream equivalent and must not be deleted by a sync as fork-unused code — the phone app is a separate project coupled only by the contract; the fork update checker additionally matches the exact `BYDMate-v<version>.apk` asset name (D7 hardening).

## Consequences

Future merges keep D1–D9 even when upstream touches the same lines (D4 is expected to conflict every sync; D8 means upstream agent changes need hand-porting into `assistant/**`; D9 means upstream lacking any phone-link code is expected, not a deletion target). Cost: the syncer must know this register exists — `docs/FORK_SYNC.md` §1 points at it.

## Compliance

No new write-to-car commands (`DPP-002`); no model/firmware branches (`DPP-005`). Update checks query fork releases because upstream APK signatures cannot update this fork (see §7 D7).
