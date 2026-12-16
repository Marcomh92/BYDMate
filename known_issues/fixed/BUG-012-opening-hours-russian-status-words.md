# BUG-012 — Opening-hours status words are Russian-only on EN cards and choice rows

- **Status:** FIXED 2026-12-16
- **Found by:** integrated production review (assistant info cards)
- **Date:** 2026-12-15

## Description

`OpeningHoursParser` returns Russian status words `"закрыто"` / `"круглосуточно"` for closed and
always-open schedules. Those words flow into the `place_details` JSON `hours` field, the place
card's hours row (`CardOverlayContent.kt`), and the choice-row detail (`"сегодня …"` in
`PlaceDetailsToolContributor.kt`). In English/Dutch locales the localized label is shown around a
Russian status word (for example `Today: закрыто`).

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/place/OpeningHoursParser.kt` — `ALWAYS` / `CLOSED`.
- `app/src/main/kotlin/com/bydmate/app/ui/overlay/CardOverlayContent.kt` — place hours row.
- `app/src/main/kotlin/com/bydmate/app/agent/place/PlaceDetailsToolContributor.kt` — choice detail.

## Expected behavior

Card and choice-row status words are localized through RU+EN string resources (like the other
`card_*` strings), while the model-facing JSON retains a stable representation.

## Impact

Localization/consistency issue on non-Russian locales; behavior and data are otherwise correct.
Deferred from the info-cards task as a Low severity polish item.

## Resolution

Fixed 2026-12-16 at the display layer: `OpeningHoursParser` output tokens (`закрыто`,
`круглосуточно`, time ranges) stay unchanged so model-facing `place_details` JSON keeps stable
`hours`/`hours_status`; new `OpeningHoursParser.statusOf` plus `OpeningHoursDisplay` map raw
tokens to localized labels. `PlaceDetailsToolContributor` injects `AppStrings` and localizes the
choice-row detail (`place_choice_today_hours`, `card_place_closed`/`card_place_open_24_7`) before
the 60-byte clip; `CardOverlayContent.kt` localizes the card hours row statuses before
`card_place_hours`. RU output is byte-identical, EN is shorter.
