# BUG-010 - Card action tool messages are hardcoded Russian in non-RU locales

Status: OPEN (out-of-scope follow-up found during U5 review; new feature surfaces existing nav messages)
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

## Why it is recorded instead of fixed

Found during U5 production review. The message text lives in the existing navigation pack outside
the info-card diff, and AC5 explicitly requires message precedence ("result message when present,
else fallback"), so changing the nav pack was left as a focused follow-up.
