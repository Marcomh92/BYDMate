---
description: Why Google Maps multi-stop runs as legs or native behind google_multistop_mode, why waypoints never combines with dir_action=navigate, and why business phones are visible to the model while contacts stay masked.
keywords: [av-05]
status: Accepted
related: [../features/ASSISTANT.md, ../ARCHITECTURE.md, 016-assistant-v2-harness.md]
---
# ADR-018 Google Maps multi-stop strategies, business phones to the model, dial string never rewritten

Status: Accepted

## Context

- **Multi-stop guidance does not honour `waypoints` + `dir_action=navigate`.** The in-car test (2026-12-20, Dutch voice, Google Maps) showed both "add a stop" and a fresh start with a stop plus final destination keeping a single stop, while the assistant reported success. Research evidence: Google documents `waypoints` as ignored where unsupported and says not to depend on `waypoints` or `dir_action=navigate` on every product; the AAOS documentation says multi-destination trips open the route overview without auto-start; ABRP field reports (2022/2025) show Maps keeping a single stop. No documented phone-app form starts multi-stop guidance without a tap.
- **Dialing rewrote numbers.** The dial path handed the matching/dedup normalizer's output to the dialer, so a Dutch `06…` number was dialed as `+7…` and an international `0031…` number gained a spurious prefix.
- **Business phones were invisible.** AV-05 masked every number model-side, so a backend-verified Brave business phone could not be read aloud or shown in the model-facing detail view even when Brave returned one.

## Decision

1. **Invariant D2.1: no launch ever carries `waypoints` together with `dir_action=navigate`** (`agent/nav/GoogleMapsUris.kt`): `waypoints` is appended only for a preview start (`startGuidance=false`), `dir_action=navigate` only for a guidance start; a guidance start with stops drops them and the provider reports the drop count. A plain single destination keeps the documented auto-start form in both modes.
2. **Both multi-stop strategies exist behind `google_multistop_mode`** (owner decision, 2026-12-20; `legs` default, `native`; blank/unknown reads as `legs`; shown only when Google Maps is the configured navigator; other navigators unchanged):
   - `legs` (`assistant/services/GoogleRoutePlan.kt`, `assistant/services/RouteLegAdvancer.kt`): sequential single-destination guidance — launch to the first stop, record the full tracked plan, advance leg by leg on positive signals only, relaunched through the same `RouteStarter` path.
   - `native` (`media/GoogleMapsStartButton.kt`): open the directions preview with all stops (`startGuidance=false`, no `dir_action`) and press Google Maps' Start button; guidance confirmed inside the confirmation window reports `started`, otherwise the result is `preview_shown` with `stop_count` (intermediate stops, excluding the final destination) — never a failure and never a claimed start. The tracked plan persists app-privately (`agent/nav/RoutePlanPersistence.kt`) and a process-restart restore is confirmed only when same-family guidance is seen inside 180 s (4 h freshness).
3. **AV-05 scope clarification.** Contact numbers stay masked model-side (label + last 4 digits) with no exception. A **business** place phone is public directory data returned by the place provider: when backend-verified, the trimmed number is visible to the model in the single-match/detail view only (`ModelViews.placeDetail` in `assistant/entities/ModelViews.kt`); summaries keep `has_phone` only, and place cards may show the dialable number as a display line. Calls stay ref-only (AV-04): exposing a business number to the model creates no dial path and model-supplied numbers remain refused.
4. **The dial string is never rewritten.** Every dial hop passes the raw stored number through `PhoneNumbers.dialString` (`assistant/core/PhoneNumbers.kt`: leading `+` kept, leading `00`→`+`, digits/`*`/`#` kept, separators dropped, never a country code added or replaced) and the shared `telUri` encodes `#`. `ContactNormalizer.normalizeNumber` is matching/dedup only and is never dialed.

## Consequences

- `legs` depends on positive watcher signals and precision-gated anchors; a missed signal stalls at the current target rather than skipping a stop. `native` depends on the accessibility Start button and degrades honestly to `preview_shown`.
- A route started manually in Google Maps may expose no destination at all; resolution omits it (`destination_known:false`) instead of parsing or guessing (see `known_issues/BUG-030`).
- NL route-fact words ship table-driven but unverified until the owner's D4.4 capture validates real Maps strings (BUG-030).

## Compliance

INV-308/310/311/312/315/327 and AV-04/05/10 hold; no new dependencies; `targetSdk` stays 29; frozen lint/detekt baselines untouched (new reason-commented `@Suppress` annotations are recorded in `known_issues/BUG-034`). Operating contract: `docs/features/ASSISTANT.md`.
