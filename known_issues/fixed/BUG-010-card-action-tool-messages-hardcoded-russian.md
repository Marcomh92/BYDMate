# BUG-010 - Card action tool messages are hardcoded Russian in non-RU locales

Status: FIXED 2026-12-16
Reported: 2026-12-15
Scope: `app/src/main/kotlin/com/bydmate/app/agent/nav/NavigationToolContributor.kt`, `app/src/main/kotlin/com/bydmate/app/agent/cards/CardActionExecutor.kt`, `app/src/main/kotlin/com/bydmate/app/voice/VoiceController.kt` (card action Toast)

## Summary

`CardActionExecutor.outcomeOf` joins `message` and `manual` from `navigation_start` /
`navigation_add_stop` results, and the card action Toast shows that text when present (localized
fallback strings are only used when the message is blank). `NavigationToolContributor` produces
those sentences from hardcoded Russian text constants, so in English/Dutch locales a tapped
"Start route" / "Add stop" card action shows a Russian Toast even though `card_action_done` and
`card_action_failed` are localized.

## Impact

Localization-only: non-Russian users see a Russian feedback Toast after tapping a card action that
returned a tool message. Navigation itself works; fallback paths are localized.

## Planned fix

- Localize the navigation contributor's user-facing status messages (or map a machine status code
  to localized strings in the voice layer / capture layer).
- Add a small test for English locale feedback on a card action with a tool message.

## Resolution

Fixed 2026-12-16 with additive machine tags: `NavigationToolContributor` keeps the Russian
model-facing `message`/`manual` unchanged and adds raw `reason`/`manual_reason` tags to its JSON.
`CardActionExecutor` carries them as `reasonTag`/`manualTag` on `CardActionOutcome.Ok/Failed`, and
`voice/CardActionFeedback.kt` maps the 18 tag values (plus the `waypoints_dropped_*` prefix) to
localized `nav_feedback_*` resources. `VoiceController.onCardAction` shows localized tag feedback
(reason + manual joined by space), falls back to the raw tool message only when non-blank and
untagged, then to `card_action_done` / `card_action_failed`. New RU+EN strings carry
`tools:ignore="MissingTranslation"`. Card action JSON never enters conversation history, so the
model-facing sentences stay stable.
