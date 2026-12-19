---
description: Why place_details is the single place tool behind poi_source, why multi-match selection is model-first, and why the place_details_enabled toggle was retired.
keywords: [place-details, poi-source, model-first, multiple-matches]
status: Superseded
related: [014-pending-surface-two-step-calling.md, ../features/ASSISTANT.md, ../ARCHITECTURE.md, 016-assistant-v2-harness.md]
---
# ADR-015 Single place tool and model-first selection

Status: Superseded by ADR-016 (the single `place_details` tool behind `poi_source` is kept; the candidate-store/`show_choices` selection mechanism is replaced by entity refs and `show_list`)

## Context

Two place tools (`place_details` and a separate Brave-pack `brave_place_search`) confused model routing, and a `place_details_enabled` toggle (effective only with a Brave key) hid one of them through frozen-schema invalidation. Multi-match lookups also forced an on-screen choice list immediately, even when the model could resolve the ambiguity from context in the same conversation.

## Decision

- **One place tool.** `place_details` is the only place-details tool; `brave_place_search` was removed from the Brave pack (now 4 tools), schema, routing, card eligibility, and descriptions. Brave remains reachable for places only through an explicit backend selection.
- **One selector.** `poi_source` is the only place-call/place-details backend selector: `auto` = Google with a Maps key else OSM (never hidden Brave; auto Google failure may fall back to OSM per INV-322); explicit `google`/`osm`/`brave` fail honestly when unavailable. The stored alias `brave_place_search`→`brave` is still read for old backups.
- **Toggle retired, intent migrated.** The `place_details_enabled` settings toggle (UI/search/state/setter/strings) was removed; the legacy key stays readable for old backups and `SettingsRepository.migrateLegacyPlaceDetailsToggle()` migrates a stored `false` to `poi_source=brave` only when no explicit place source is set. Frozen session schema invalidation now occurs only when `brave_api_key` changes (amends ADR-014).
- **Model-first ambiguity.** A multi-match place lookup without `show_choices=true` returns `{ok:true, status:"multiple_matches", options:[labels], hint:...}` and stores complete candidates in `PlaceCandidateStore` with no overlay and no dial. The model selects via `selection` (ordinal/label/name/address/branch/city/original query; `selection_unmatched` keeps the snapshot) or requests the overlay with `show_choices=true` (`awaiting_selection`/`spoken_only`). `call_place` accepts the same optional `selection`/`show_choices` and never accepts a phone/number. Overlay/answer selection resolves from cached candidates with zero backend call.

## Consequences

One fewer tool and one fewer invalidation trigger shrink the frozen schema surface (52 keyed / 48 keyless / 35 detached exposure, under the ≤30,000 UTF-8-byte ratchet). The model resolves most ambiguity without interrupting the driver; the overlay remains available on request or on a genuinely ambiguous spoken answer. Two-step calling (no same-turn dial), pending-call TTL/consume-once, session leases/cards, and the INV-305 `[choice: ...]` note format are unchanged.

## Compliance

Explicit backend promises are never silently broken; `auto` never selects Brave; no model-supplied place phone is ever dialed; history stays append-only; no new write-to-car commands (DPP-002 untouched).
