---
description: Why v3 writes to the driver's data run as AV-17 proposals on the extended v2 proposal model with idempotency, and why reminders split into phone-calendar time reminders and in-car reminders.
keywords: [proposals, confirm, reminders, idempotency, av-17, av-21]
status: Accepted
related: [016-assistant-v2-harness.md, 021-phone-link.md, 022-assistant-v3-harness.md, ../features/ASSISTANT.md, ../features/PHONE_LINK.md]
---
# ADR-023 Proposals and reminders

Status: Accepted

Implements AV-17 and AV-21 (recorded in ADR-022) on the v2 proposal model (ADR-016).

## Context

v2 already had a proposal model (`assistant/safety/Proposal.kt`: `Proposal`/`ProposalState`, reserved `CALENDAR_WRITE`/`MESSAGE_WRITE` kinds, gate ids `pr<n>`, a voice-armed confirmation window and a card-tap path) built for calls and car actions, which keep v2's "after yes, repeat the same call" convention. Writes to the driver's own data are different: a calendar create/move, a reminder save or an outgoing message carries text and must be idempotent — repeating the same model call after a "yes" cannot carry the exact text safely, and a retried write after a timeout must never duplicate a message or an event. Reminders also split by where they can fire: a time reminder must ring even when the car is off (only the phone calendar can do that), while place/car reminders need live car signals the phone does not have.

## Decision

1. **Extend the v2 proposal model; do not add a parallel one.** v3 adds states SUPERSEDED/DONE/UNKNOWN, the model-facing ref `x<n>`, normalized arguments, `op_key`, a card/event summary, `presentedTurnId`, the listening-window end and a 5-minute expiry. `ProposalRegistry` (`assistant/safety/ProposalRegistry.kt`) is a per-conversation index of `x<n>` refs over the gate's records, not a second store. The v3 write kinds are `CALENDAR_WRITE`, `MESSAGE_WRITE` and the new `REMINDER_WRITE`; their targets never pass the v2 presentation rule.
2. **AV-17 `confirm` rules.** Proposals are created only by VOICE/TYPED/CARD_ACTION turns and by app code delivering an initiative offer; AUTOMATION and SYSTEM model turns never create or confirm them. `confirm` executes the latest unresolved proposal only when the turn origin is VOICE or TYPED, the turn is untainted at confirm time, the proposal was presented in the immediately preceding completed turn and the current turn started in the listening window after it, and it is unexpired. A tap on the confirmation card's primary button runs it directly. Messages and calendar changes are always confirmed; reminders are confirmed unless "Ask before saving reminders" is off, and a reminder created in a tainted turn always becomes a proposal. Results are `done`/`already_done`/`outcome_unknown`; failures are `not_presented`/`superseded`/`tainted`/`expired`/`cancelled`/`failed`. Two confirmation conventions coexist on purpose and are stated once in System[0] (Appendix D): calls and car actions keep "after yes repeat same call"; driver-data writes use `confirm` (golden S80 pins the boundary).

   **Readiness amendments (2026-12-24, D-5/D-6/D-7/D-8).** The answer window starts when the spoken question has finished playing and is judged by when the driver's answer started, not when `confirm` runs; a typed answer has no 15 s limit, only the proposal expiry. A write outlives the tool call: it runs in its own job (`WriteRunner`), `confirm` returns `pending` when the write is unsettled at the tool deadline, the real result settles the proposal (success updates the card and adds an event; failure or `outcome_unknown` is spoken once), and no write reaches the model as a generic timeout. The spoken question and card say what will be written (D-7: repeat scope "only this one"/"the whole series", and each changed field for a change). Registering an app offer does not supersede the driver's open proposal — a new question replaces an old one only when asked; app offers wait while a proposal awaits an answer, is being sent, or has an unexpired failed or unknown outcome; after `outcome_unknown` a retry keeps the same `op_key`; a SYSTEM question disarms an older open confirmation (BUG-049).
3. **Idempotency.** Each write carries the proposal's `op_key` over the link (ADR-021); a retry replays the recorded outcome and never duplicates the event or message, and an uncertain outcome is reported as `outcome_unknown`, never retried with a fresh key.
4. **Two reminder families (AV-21, D-15).** Time reminders are ordinary recurring/one-time items in the phone calendar: the phone rings with the car off, and the car also announces them when on (`reminders_announce_in_car`). Car and place reminders live in the car (Room `reminders` table, migration 25→26, backed up as the driver's own data), run on the automation tick through the shared detectors (`data/automation/triggers/**`: approach, leave, car-start, park, thresholds) and `ReminderEngine` (`data/reminders/`), and fire at the configured distances (arrive 400 m, leave 200 m defaults) or on car-start/park/battery/odometer. A reminder says where it will fire and is never dropped: held delivery keeps its card visible and speaks as soon as allowed; car-off keeps it pending to the next start, marked earlier. Parking is noticed while the car can still talk (D-15): gear P followed by READY off, or 60 s in P, whichever comes first — not at power-off; pending (fired but unspoken) reminders are never purged by cleanup and are shown as "waiting to be announced"; restoring a backup that lacks the reminders table keeps the live table. Reminders are managed on the Automations screen's Reminders tab and through the `reminders` tool (ref kind `r`).
5. **New automation trigger kinds were not shipped.** The optional P10-U5 (automation trigger kinds `car_start`/`place_approach`/`park`) was skipped by architecture decision: the shared detectors serve reminders through `ReminderEngine`, and the automation rule-kind set is unchanged. A future unit may promote a detector to a rule kind; until then no such automation triggers exist.

## Consequences

- A prompt-injected or stale "yes" cannot spend a proposal: taint, supersession, expiry and the preceding-turn presentation are all checked at confirm time, not in the prompt.
- Retry-after-timeout is safe by construction (`op_key` + `outcome_unknown`), at the cost of the phone-side result cache the contract requires.
- Time reminders depend on the phone calendar being writable; without a paired phone the assistant offers car-only reminders instead of promising a phone alarm (AV-22).

## Compliance

- `confirm` is SENSITIVE/EXCLUSIVE and denied in AUTOMATION and SYSTEM turns; per-action tool policies (`reminders` list READ/ALLOWED, create SENSITIVE, cancel ACT; `calendar` read ALLOWED but result-tainted for others' events) are enforced by the executor, not by tool descriptions alone.
- Reminder texts and calendar-backed reminder content obey AV-16: car reminders are the driver's own backed-up data; phone-calendar reminder contents reaching the car are link content and stay memory-only.
- No new write-to-car commands (DPP-002); park/car-start detectors are read-only signal consumers.
