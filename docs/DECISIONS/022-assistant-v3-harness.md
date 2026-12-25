---
description: Why assistant v3 adds SYSTEM turns, an initiative engine, AV-16..22 and amendments to AV-02/04/09/13/14/15, with the tool budget raised to 26,000 bytes and the System[0] ceiling to 6,144 bytes for the widest v3 variant.
keywords: [assistant-v3, harness, system-turns, initiative, av-16, budget]
status: Accepted
related: [016-assistant-v2-harness.md, 021-phone-link.md, 023-proposals-and-reminders.md, ../features/ASSISTANT.md, ../features/PHONE_LINK.md, ../ARCHITECTURE.md]
---
# ADR-022 Assistant v3 harness

Status: Accepted

Amends ADR-016 (AV-01..15 stand except where amended below). Builds on ADR-011 (session continuity, as amended by AV-08).

## Context

v2 made the assistant reactive-only: it spoke only after the driver spoke, its `SYSTEM` turn origin existed without callers and without denials (a SYSTEM turn could reach sensitive tools through the presentation rule), and link-shaped data (calendars, messages, call logs) had no trust boundary. v3 turns the harness into a personal assistant that knows the driver's day and phone: it must be able to notice and speak first (briefings, reminders, incoming messages and calls), read phone content without persisting it, and degrade honestly when no phone is paired — all within the byte-stable System[0]/schema discipline that makes provider prefix caching work (AV-08).

## Decision

The binding decisions are AV-16..22 plus the amendments below; the operating contract is `docs/features/ASSISTANT.md`.

| ID | Decision (short form) |
|---|---|
| AV-16 | Phone-link trust boundary: talk only to the paired phone (ADR-021); link content (message texts, events, call logs, calendar details) stays in memory only and is cleared at ignition off, after 10 min link-down, at 2 h age, and on unpairing. Link content never enters earlier-today/compaction digests (content-free marker instead), backups, preferences, the database, traces, **session transcripts and their export, the voice journal, or the phrase disk cache** — the stores v2 added are inside the same boundary, enforced by a sentinel persistence scan. |
| AV-17 | Proposals for the driver's data: calendar changes, reminder creation and outgoing messages are proposals (`x<n>`) executed only by `confirm` on the driver's untainted yes to the latest question, or by a card tap; idempotent via `op_key`. Recorded in full in ADR-023. |
| AV-18 | Message privacy: the screen shows only sender and app (never message text); read-outs are word-for-word in the driver's assistant voice (with the offline-voice option keeping text in the car); one-time codes are masked; message text reaches the model only per the `messages_ai_text` setting (default: only when the driver asks). Message text is untrusted and never persisted. |
| AV-19 | Quiet during calls: while a call rings or is active the assistant says nothing, except the incoming-call announcement when enabled. Held items wait (AV-21) or expire (proactive items only). |
| AV-20 | Proactive restraint: every proactive feature has its own setting, off by default; the initiative engine (`assistant/initiative/`) speaks first only when hold rules and rate limits allow — never during the driver's conversation, a call, a navigation prompt, an imminent maneuver or reversing — and proactive output only informs or offers; anything that acts runs after the driver's answer through the normal tools and gate. Everything the app says on its own is a recorded SYSTEM turn (AV-07). |
| AV-21 | Honest, never-lost reminders: a reminder states where it fires (phone calendar for time reminders, car only for car/place reminders); a held reminder shows its card and is spoken as soon as allowed, and survives car-off to the next start marked as earlier. The assistant never promises a delivery it cannot make. Recorded in full in ADR-023. |
| AV-22 | Degrade without the phone: tool and System[0] availability come from persisted pairing/capability/permission state at session start (AV-08), never from the live link; a link that drops mid-session makes link tools return `phone_unavailable` with `<context phone="off">`. Car/place reminders, PBAP call history and all v2 behavior keep working. |

Amendments to ADR-016:

| ID | Amendment |
|---|---|
| AV-02 | Screen ownership gains two owners: the notifier (message/missed-call strips, a second small window; the card window stays single) and the initiative engine (reminder/proactive cards). |
| AV-04 | Two-step gains AV-17 for writes to the driver's data. Calls and car actions keep the v2 presented-earlier rule unchanged; `confirm` never applies to them. |
| AV-09/AV-13 | Untrusted sources gain message text, calendar notes and fields of events organized by others. Taint blocks `confirm` and direct reminder creation as well as memory writes. Third-party text never enters `<context>` and is sanitized (control/format stripped, whitespace collapsed, length-capped) everywhere it is shown to the model. |
| AV-14 | Speech policy gains two app-speech kinds: word-for-word read-outs (messages, reminder texts) and initiative phrases (proactive alerts, incoming calls, "Reply?"). |
| AV-15 | Every new behavior is a setting in `AssistantSettings` (§4.13 keys, `assistant_` prefix in the `voice` file); settings that change tools, System[0] or `<context>` join `MODEL_FACING_KEYS` and apply from the next conversation. |

SYSTEM turns and the initiative engine: SYSTEM turns are denied sensitive tools, memory writes, `confirm` and default cards explicitly (gate, memory guard, registry, card policy); template SYSTEM turns spend no LLM round and composed ones run one round without tools. The initiative engine owns priority, hold rules (voice session, call, maneuver, reversing, and navigation only while a prompt actually plays), rate limits, dedupe and expiry; car signals enter through `assistant/signals/` (`IgnitionSource.driveReady` trip semantics vs the three-state `PowerState` session semantics).

**Readiness amendments (2026-12-24, D-1..D-16 in `plans/assistant-v3-production-readiness-plan.md` §3; where the readiness plan and this ADR differ, the readiness plan wins).** AV-20 hold rules corrected: D-2 navigation holds speech only while a guidance prompt is playing plus 1 s (route-active is not a hold; ≤20 s per item), D-3 the gap between proactive alerts (default 10 min) defers instead of dropping, never extends an item's expiry, and is skipped by a due "time to leave", the at-start alert and running-late, D-10 three power states (unknown blocks nothing, >2 h sample gap reads as off then on), D-14 start-of-drive items wait ≤60 s for the first phone refresh. AV-16 corrected by D-9: phone content is recognised by origin marks (`ContentOrigin`, `PhoneContentPolicy.isLinkContentTrigger = hasUntrusted`), not trigger names, and marked content never reaches transcript/journal/digest/phrase-cache/route-plan stores; the phrase cache bypass for phone content and the appointment route plan storing coordinates only (O-3) are part of AV-16. AV-19 corrected by D-16: voice answering is deliberate (explicit phrases or bare yes/no only, after the announcement, while ringing, no other active call) and defaults off for new installs until the car gate passes (O-1). AV-17 corrections are recorded in ADR-023 (D-5/D-6/D-7/D-8); AV-21 gains D-15 (parking noticed while the car can still talk). Decision defaults O-2..O-7 (one clear place match, coordinates-only appointment routes, running-late for externally started routes, no new automation triggers, no Dutch UI, eval on the driven model only) are recorded in `docs/features/ASSISTANT.md`.

Budgets (raised together with their guards in P14-U2): the tool-schema budget rises from 20,000 to **26,000 UTF-8 bytes** for 33 tools (measured 23,536 bytes; descriptions ≤600 chars; per-capability subsets pinned), and the System[0] ceiling rises from 4,608 to **6,144 bytes for the widest v3 variant** (measured 6,137 bytes). The Appendix D "Your day and phone" section is included per capability — heading, Reminders, Proposals and `<system_trigger>` lines always (car reminders need no phone); Calendar, Messages and Calls lines only with their persisted capability — and its shipped wording is trimmed slightly from the plan text to fit the ceiling. Availability is decided at session start from persisted state, so schemas stay byte-stable in-session (AV-08).

## Consequences

- The model-facing surface grew (7 new tools: `calendar`, `calendar_change`, `reminders`, `messages`, `send_message`, `call_history`, `confirm`; entity kinds `e`/`r`/`t`; context attributes `next`/`unread`/`phone`/`call`/`screen` strip entry) while staying inside explicit budgets; a budget change now requires changing the guard, the tool-count assertions and this ADR together.
- SYSTEM denial is structural, not prompt-level: even a composed SYSTEM round cannot confirm a proposal, write memory or draw a default card.
- Link content has more forbidden stores than v2 knew about (transcripts, journal, phrase cache); the sentinel scan is the regression net, and new stores must opt out explicitly.
- G5/G6/G7/G8 device and live-eval gates remain user-run and pending; this ADR records the design decision, not on-car proof.

## Compliance

- No new write-to-car commands (DPP-002); speed gates unchanged; no model/firmware branches (DPP-005); no new dependencies or modules; targetSdk stays 29.
- `assistant/**` reaches the phone only through capability ports; `phonelink/protocol` internals are not imported (ADR-021).
- AV-16 clearing and the content-free digest/transcript markers are enforced by `AssistantV3PersistenceScanTest` and the golden suite, not by convention alone.
