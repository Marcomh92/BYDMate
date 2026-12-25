# BUG-052 - Message and reminder proposal lifecycle lines stay CAR although their summaries quote contact data

- **Status:** FIXED 2026-12-25: `proposalContentOrigin` marks message writes, and reminder writes that carry a place or contact label or go to the phone calendar, as `PHONE`; message lines are classified as message content, so switching messages off and ignition off clear them. The sections below describe the behaviour before the fix.
- **Found by:** W-24 final re-review (`v3ready-final-review-1.md`, Low 2)
- **Date:** 2026-12-24

## Description

`proposalContentOrigin` (`assistant/safety/ProposalRegistry.kt:187-199`) marks only `CALENDAR_WRITE` proposals with phone content when their summary/arguments contain a calendar payload; it returns `ContentOrigin.CAR` for every other sensitive action (`ProposalRegistry.kt:192,213-221`). `MESSAGE_WRITE` proposal summaries quote the recipient/contact name (and message text) from phone data (`assistant/capabilities/messages/SendMessageTool.kt:361,419`), and reminder/contact-backed proposals can quote similar data. Those lifecycle lines therefore keep the default `CAR` origin: they are trusted, not cleared or phrase-tagged on switch-off, and are eligible for persistence like car-originated events.

D-9 requires every event built from message, call or phone-contact data to carry a phone-content mark and never reach a persisted store. This predates the W-24 origin work (it was the pre-existing default CAR origin) and was rated Low by the final reviewer because message-write confirmations are governed by their own proposal/confirmation records.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/safety/ProposalRegistry.kt:183-221` (`proposalContentOrigin`, `proposalPhoneContentKind`)
- `app/src/main/kotlin/com/bydmate/app/assistant/capabilities/messages/SendMessageTool.kt:361,419` (proposal summary quoting contact/message text)

## Expected behavior

A proposal lifecycle line whose summary or arguments quote contact/message data should carry `ContentOrigin.PHONE` (or `THIRD_PARTY` for external message text) so it is excluded from persisted stores, cleared on switch-off and its phrases tagged/revoked.

## Actual behavior

Only calendar-write payloads are detected; message/reminder proposal lines stay `CAR`, so they are neither phone-marked nor cleared/phrase-tagged.

## Impact

Low: a residual D-9 persistence/purge gap for message/reminder proposal summary lines; no incorrect action, no confirmation bypass.

## Reproduction

1. With a phone contact whose name is a sentinel, produce a `MESSAGE_WRITE` proposal from `send_message`.
2. Inspect `ProposalRegistry` registration / the recorded lifecycle event: `contentOrigin` is `CAR`, not `PHONE`.
3. Persistence scan / switch-off eviction does not treat the sentinel line as phone content.
