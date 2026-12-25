# BUG-051 - Calendar-write proposal line for a third-party event is PHONE, not untrusted

- **Status:** FIXED 2026-12-25: lifecycle lines for changing or cancelling an appointment (and creating a third-party one) name it by its start, not its title (`assistant/safety/ProposalEventLines.kt` `lineSummary`), so no third-party text enters the events block. The spoken question and card keep the title; the line stays `PHONE`. A create keeps the title, which is the driver's own words. The sections below describe the behaviour before the fix.
- **Found by:** W-24 final re-review (`v3ready-final-review-1.md`, Low 1)
- **Date:** 2026-12-24

## Description

D-9 says third-party text goes only into untrusted blocks and taints the turn and the turn after it. A calendar-write proposal lifecycle line quotes the projected event title/place, and since the D-9 fix in W-24 all calendar-write proposal lifecycle lines are stamped `ContentOrigin.PHONE` (`assistant/safety/ProposalRegistry.kt:183-199`, `Proposal.kt:145-151`, consumed by `ConversationStore.kt`, `WriteRunner.kt`, `SensitiveActionGate.kt`). `PHONE` is phone content: it is never persisted, is cleared on switch-off and its phrases are tagged for revocation — but it is not rendered inside `<untrusted>` and does not taint the confirming turn.

Making these lines `THIRD_PARTY` instead was attempted and reverted: `TurnRunner.beginTurnContent` taints the driver turn that sees any `THIRD_PARTY` event, and AV-17(b) then refuses the confirmation (`evaluateConfirm(tainted=true)`), making calendar writes impossible (observed as `GoldenProductionReadinessTest` "NL correction nee toch elf uur makes a new proposal at eleven" timing out on `createdDrafts`). For an event whose title is itself third-party text (an invitation), that quote therefore appears in the trusted events block.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/safety/ProposalRegistry.kt:183-199` (`proposalContentOrigin` returns `ContentOrigin.PHONE` for calendar-write payloads)
- `app/src/main/kotlin/com/bydmate/app/assistant/core/PhoneContentPolicy.kt:131-137` (`eventContentKind` accepts `PHONE` proposal lines)
- `app/src/main/kotlin/com/bydmate/app/assistant/core/ContextAssembler.kt:467-488` and `TurnRunner.kt:217-223`

## Expected behavior

A proposal summary that quotes a third-party event title should be treated as third-party text: only inside an untrusted block and tainting following turns — without blocking the driver's own confirmation of the app's question.

## Actual behavior

The lifecycle line is `PHONE`: excluded from persisted stores, cleared on switch-off and phrase-tagged, but rendered as ordinary event text and non-tainting. Persistence/clearing protections hold; only the untrusted/taint half of D-9 is not met for this one quoted field.

## Impact

Low: privacy residual for third-party titles on calendar-write proposals (they never persist and are cleared on switch-off); no wrong action or data loss. The trade-off is required for AV-17 confirmations to work with the current per-turn taint model.

## Reproduction

1. Have a calendar event whose organizer is not the driver (`isThirdParty` true) with a distinctive title.
2. Ask the assistant to change or delete it; the proposal lifecycle line recorded in the conversation carries `PHONE`.
3. Inspect the events block of the next turn: the line appears without `<untrusted>`, and the following "ja" confirms normally.
