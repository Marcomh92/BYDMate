---
description: Why pending assistant surfaces hold a session lease, why place/contact calls are two-step turn-stamped flows, and why tool results are no longer capped on append.
keywords: [session-lease, two-step-calling, candidate-reuse, brave]
status: Superseded
related: [011-assistant-session-continuity.md, ../features/ASSISTANT.md, ../ARCHITECTURE.md, 016-assistant-v2-harness.md]
---
# ADR-014 Pending-surface session lease and two-step calling

Status: Superseded by ADR-016 (assistant v2: Stage + `SensitiveActionGate` replace session leases, the surface broker and turn-stamped pending calls; the uncapped-append rule survives as AV-07/AV-08)

## Context

Three assistant behaviours conflicted with each other:

- A driver answering a slow on-screen surface (choice list, confirmation, actionable card, pending call) after the inactivity window or past the session budget lost the conversation the surface belonged to, because stale-clear/renewal ran regardless of the pending surface.
- Calling a place or a contact in one turn let the model dial a number it supplied or guessed, with no place to check the target first.
- The once-on-append 1,200-byte tool-result cap silently clipped grounding and place/contact results, so the model answered from truncated data while history claimed completeness.

## Decision

- **No append cap (amends ADR-011).** Tool results are appended complete in `agent/AgentOrchestrator.kt`; no global byte cap, no artificial field-length clipping, and no `"truncated":true` rewriting in the Brave/Exa/place/contact/choice/POI/context contributors. The 60 KB / 60-message session renewal budget remains the only size boundary.
- **Pending-surface lease.** Thread-safe `agent/SessionSurfaceLease.kt` (tokens keyed by surface id, saturating monotonic TTLs; a lease `Slot` acquires the replacement token before releasing the prior one) defers stale-clear and budget renewal in `AgentOrchestrator.clearStaleHistory` while any lease is active. Visible actionable cards and shown confirmations hold unbounded leases until terminal release (queued confirmations likewise unbounded from acceptance), so a delayed timer cannot expire the session underneath a still-visible surface; choice surfaces and pending calls acquire leases; automation origin never acquires one. Normal expiry resumes once leases reach zero.
- **Single-foreground surface broker.** `agent/cards/CardSurfaceArbiter.kt` arbitrates one foreground surface by priority `CONFIRM > CHOICE > CARD_ACTIONABLE > CARD_INFO` with an unbounded FIFO queue for cards behind the foreground (card-vs-card replacement preserved; choices never queued). Queued cards hold `card-queue:<id>` leases, actionable queued cards take `card:<id>` before releasing the queue lease, and pending call refs survive the wait and are revalidated before display. `ChoiceSessionManager` depends only on the `agent/choice/ChoiceSurfaceArbiter` port (implemented by the broker, bound in `di/CardPresenterModule.kt`); `ConfirmOverlayManager` keeps its own FIFO and joins via visibility/foreground/release hooks. Surface results expose `surface` (`shown|deferred|queued|unavailable|failed`) plus an English hint; `deferred`/`queued`/`failed` mean no card is on screen yet.
- **Speech-delayed cards (amends the surface set above).** During a TTS-enabled voice turn, `CardEmissionGate.SpeechHold` (`agent/cards/CardEmissionGate.kt`) holds every eligible card kind before arbitration and returns `surface=deferred`: cards release on the next speech-unit audio start after acceptance (epoch release), a successful silent turn flushes the remainder, cancellation/stop discards them, and natural auto-close flushes only the closing turn's hold. Held cards take the unbounded `card-queue:<id>` lease at acceptance. `sealAcceptance` ends late accepts; a later publish then shows immediately and may race ahead of still-held cards. Choice lists and confirmations stay immediate; machine keys/statuses are unchanged.
- **Two-step calling.** `call_place{query, city?}` and `call_contact{contact, phone_index?, number?}` (`agent/place/PlaceCallFlow.kt`, `agent/contacts/ContactCallFlow.kt`, dispatchers in `agent/call/`) resolve a backend-verified target on the first turn, create the turn-stamped, consume-once pending call (60 s TTL) before the Place/Contact card is published, and show the card. Only a later turn, a card tap, or an overlay confirmation dials, once. Place candidates are reused from the in-memory `agent/place/PlaceCandidateStore.kt` snapshot without a second API lookup. Card auto-hide at the 15 s card TTL keeps the pending call and its separate lease alive; replacement by a card carrying the pending surface's own Call/CallContact ref preserves the pending record, and a dead/missing ref fails honestly (`expired`) without mutating state.
- **Keyed schema invalidation.** A Brave key change invalidates the frozen session schema/system cache once, without rewriting history. (Amended by ADR-015: the `place_details_enabled` toggle was removed, so a `brave_api_key` change is now the only invalidation trigger.)

## Consequences

Full tool results cost more session budget, so renewal with a handover note (ADR-011) happens sooner on search-heavy conversations; that is the accepted cost of honest grounding. A session can live past its resume window while a surface is pending, and a pending call can outlive its card by up to the 60 s pending TTL.

## Compliance

Automation turns never place calls and never acquire leases; contact/call trace data stays redacted with no PII logs; history stays append-only; no new write-to-car commands (DPP-002 untouched) and no model/firmware branches (DPP-005).
