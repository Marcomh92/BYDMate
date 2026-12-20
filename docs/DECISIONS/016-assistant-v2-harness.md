---
description: Why assistant v2 is a direct-replacement harness in assistant/** — voice-led Stage, refs, sensitive-action gate, memory guard — superseding ADR-014/015 selection and amending ADR-011.
keywords: [assistant-v2, harness, stage, refs, memory-guard, av]
status: Accepted
related: [011-assistant-session-continuity.md, 014-pending-surface-two-step-calling.md, 015-single-place-tool-model-first-selection.md, 009-fork-divergence-register.md, ../features/ASSISTANT.md, ../features/TTS.md, ../ARCHITECTURE.md]
---
# ADR-016 Assistant v2 harness (direct replacement)

Status: Accepted

Supersedes ADR-014 and ADR-015's selection mechanism. Amends ADR-011 (see below). Register divergence D8 in ADR-009.

## Context

The v1 agent (`agent/`) had grown three interacting mechanisms that fought each other: pending-surface session leases pinning one append-only session (ADR-014), a turn-stamped two-step call state machine, and a retired-after-all choice subsystem — plus side-channel cards arbitrated by a surface broker and speech-held by a separate gate. Ordering bugs (screen changed before the model spoke, cards racing speech, memory writes poisonable by web content) were structural, not wording bugs. The redesign plan (`plans/assistant-agent-redesign-execution-plan.md`, revision 3) replaced the whole agent with one typed harness in `assistant/**` and deleted the old orchestration, cards, choice, call, place/nav/poi/context/memory code and 12 DI modules. There is no v1 fallback: the fork fixes forward from the pre-cutover commit in git.

## Decision

The assistant is the `assistant/**` harness; contracts live in `docs/features/ASSISTANT.md`. The binding decisions are AV-01..15:

| ID | Decision (short form) |
|---|---|
| AV-01 | Voice leads, screen follows: a surface becomes visible at the first audio of its anchor message (TTS off: when the message is displayed). |
| AV-02 | Screen ownership: only card tools (`show_card`/`show_list`/`show_info`/`close_card`), the default-card policy, and the sensitive-action gate create/remove surfaces. Lookup/action tools never draw. |
| AV-03 | The agent sees the screen: every surface transition reaches the model (tap turn or next-turn event); `<context screen>` states what is visible, including a list's ordinal → ref map. |
| AV-04 | Two-step sensitive actions: calls, dangerous vehicle commands and erase-all-memory execute only for a target presented in an earlier completed turn, picked from a list, or tapped on a harness card; otherwise `needs_confirmation` stages a confirmation card. Never in automation turns, never with a model-supplied number. "Always confirm calls" skips the presented-earlier path for calls. |
| AV-05 | Refs, not raw data: lookups register entities (`p`/`c`/`a`/`w` refs) and return refs; tools take refs. Contact numbers are masked (label + last 4 digits) in model-facing results. |
| AV-06 | One tool framework: every tool declares schema, risk, concurrency, timeout, automation policy, availability, untrusted-output and final-when-ok; arguments are validated before execution; calls in one response run in order (all-read-only batches may run parallel) and stop at the first failure. |
| AV-07 | Truthful history: executed calls/results are never removed; a cancelled/failed turn commits what happened plus what the driver heard; unspoken model text stays as produced, marked unspoken in `TurnTrace`. |
| AV-08 | Cache-friendly sessions: append-only history within a session; System[0], System[1] and tool schemas byte-stable per session; compaction starts a new session seeded with a digest (amends ADR-011: 40,000-byte / 50-message trigger replaces 60 KB / 60-message renewal; the ≤400-char handover becomes the compaction digest). |
| AV-09 | Memory guard: `remember`/`forget`/`set_place` record the driver's utterance as source; writes are refused (`blocked_untrusted`) in a turn that received untrusted output and in the next turn, and denied in automation turns; erase-all goes through the gate. When an offered untrusted-output tool is in a response batch, `ToolExecutor` pre-taints via `ToolContext.onTainted` → `MemoryWriteGuard.markTainted` before dispatch, so a memory write ordered before `web_search` in the same response is refused too. Unknown/unoffered calls do not pre-taint. |
| AV-10 | The configured navigator is honored for every route start (agent, card button, offline command) via `RouteStarter`; an unavailable navigator fails honestly. |
| AV-11 | Language: model-facing text is English; user-facing text comes from RU/EN resources or per-language phrase catalogs; no Cyrillic literals in `assistant/**` or `ui/assistant/**` (test-enforced). |
| AV-12 | Glanceable native cards: the app renders list rows and entity cards itself (no HTML); the card validator truncates composed text to limits so a card never scrolls; geometry is calibrated on the measured 1920×1200@160dpi display. |
| AV-13 | Untrusted content is data: web results carry `untrusted:true`; the prompt forbids following instructions in them; AV-09 blocks memory writes after them. |
| AV-14 | Speech policy: only the model's final reply and app phrases from localized catalogs (wait cue, call announcement, button confirmation, failure phrases) are spoken. Text accompanying a non-final tool call is not spoken. |
| AV-15 | Settings, not constants: user-visible timing/behavior lives in `AssistantSettings`; model-facing settings (reply style, proactive memory, cards, language, persona name/character/gender, "Earlier today") apply from the next conversation and stay byte-stable in-session. |

Kept from ADR-015: `place_details` stays the single place tool behind `poi_source`; multi-match results return refs and are resolved by ref/selection or an explicit list card — the ADR-015 overlay-first candidate-store mechanism is superseded. Kept from ADR-014: two-step calling (now AV-04, enforced by `SensitiveActionGate`, no turn stamps or leases) and complete (uncapped) tool results in history.

Phase A follow-up refinements (checkpoint; AV-01..15 unchanged and binding): AV-01 gains attach-confirmed visibility (`CardSurfaceEvent.Attached` before `Shown`; refusal is `Dropped(NOT_SHOWN)`); AV-07 terminal statuses (`needs_confirmation`/`choose_number`/`multiple`/`blocked_*`) continue instead of ending `finalWhenOk`; System[0] is trimmed to ≤4.5 KB without behavior-rule loss (AV-08); strip-on-commit defaults ON for OpenRouter routes / OFF for Google-direct; the route-end watcher uses positive signals only. Phase B behaviour refinements (checkpoint; AV-01..15 unchanged): navigation assessment is budget-capped off the launch path with honest `approximate`/`multiple` outcomes (AV-10); a live GPS fix is accepted at any age while GPS is live (only stale seeded last-known fixes are rejected); by-name calls reuse stable entity refs (AV-04/AV-05); spoken single results and — with cards off — spoken `multiple` options are recorded as presentations/picks so AV-04 holds by voice; model-facing settings (including persona identity and "Earlier today") take effect from the next conversation, follow-up listening applies after offline commands too, and push-to-talk prewarm is non-blocking (AV-15). Phase C refinements (checkpoint; AV-01..15 unchanged): the unused v1 LLM path and dead seams are deleted outright (direct replacement completed, no compatibility shims); AV-11 scope is extended — no Cyrillic in `assistant/**`, `agent/**`, `voice/**`, `ui/settings/**`, `ui/debug/**` or `di/**` outside the declared localization-data allowlist, comments included; memory writes enforce the rendered-block byte budget with cause-accurate `memory_full` (AV-09); Home/Work keywords are localized with exact-name precedence over keyword-substring matches (AV-10). Phase D (final): the eval route is canonicalized — `AGENT_EVAL_MODELS` (default `meta/muse-ember-1.1`, the target model) replaces the fixed three-model Gemini acceptance matrix, which is diagnostic only; G3 acceptance gates only the configured OpenRouter routes (≥90% overall, ≥80% per case, ≥5 runs/case) with fail-fast on missing routes. `AGENT_EVAL_STRIP_ROUTES` defaults empty (strip ON for OpenRouter, OFF for Google-direct). The final live run passed 218/220 (99.09%; all 44 cases ≥80%). Phase E (final): offline gates, independent review and drive-app validation passed (10,738 tests with only the documented Windows baseline failures; frozen lint/detekt baselines green; debug/release assemble green). On-car G2/G4 acceptance remains user-run.

## Consequences

- One conversation lifetime rule replaces the 45 s resume window and session leases: idle timeout is a setting (default 10 min, range 2–60; `assistant_idle_minutes`, migrated from `session_resume_window_sec`), and a visible list/confirmation suspends expiry instead of leasing the session. Old INV-301..306/318..321/323..326 are retired; their successors are AV-01..15 mapped in `docs/features/ASSISTANT.md`.
- The default-card policy is the safety net when the model shows nothing: at turn end the harness shows a card for the turn's last successful lookup (entity/list/info/confirmation as applicable), unless the agent touched a card, `close_card` suppressed it, the turn failed/was cancelled, cards are off, or the turn is an automation turn.
- Cards are native templates in one non-focus-stealing `ui/assistant` card window; card time is a setting (default 15 s; lists/confirmations get +10 s), text size standard/large. Composed cards carry say-buttons only — no model-composed action buttons, because a composed call button would bypass AV-04.
- Calendar/reminders are design only (reserved `CALENDAR_WRITE` sensitive-action kind/target in `assistant/safety/SensitiveAction.kt`; no port, no tools), not implemented. No new car write commands, no new dependencies, targetSdk stays 29.
- Canonical eval acceptance is complete on the configured OpenRouter route list (Phase D above; see `docs/features/ASSISTANT.md` Known gaps for results). Residuals stated honestly: the Google-direct live route is unverified (no Google key available); the fixed Gemini matrix is diagnostic only; G2/G4 on-car checks remain user-run; follow-up residuals are tracked in `known_issues/BUG-021`..`BUG-026`.

## Compliance

No new write-to-car commands (DPP-002 untouched; speed-gated actions keep their limits); no model/firmware branches (DPP-005); contacts stay on-device with masked numbers and redacted traces (INV-311); frozen lint/detekt baselines unchanged. ADR-011 remains Accepted as amended by AV-08; ADR-014 and ADR-015 are Superseded by this ADR.
