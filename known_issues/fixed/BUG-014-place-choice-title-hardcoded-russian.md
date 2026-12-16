# BUG-014 — Place choice overlay title is hardcoded Russian in non-RU locales

- **Status:** FIXED 2026-12-16
- **Found by:** final documentation review of the BUG-010/011/012/013 fix (2026-12-16)
- **Date:** 2026-12-16

## Description

`PlaceDetailsToolContributor.CHOICE_TITLE = "Уточните место"` is a hardcoded Russian string that
reaches the choice overlay title for `place_details` multi-match in English/Dutch locales. The
choice-row detail was localized by the BUG-012 fix, but the overlay title was out of scope and
still shows Russian.

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/place/PlaceDetailsToolContributor.kt` — `CHOICE_TITLE`.

## Expected behavior

The choice overlay title is localized through RU+EN string resources (like the other `card_*`
strings), while the model-facing tool JSON stays unchanged.

## Impact

Localization-only: EN/NL drivers see a Russian title above otherwise localized place choice rows.
Place lookup itself works.

## Resolution

Fixed 2026-12-16: the hardcoded `CHOICE_TITLE` is removed; `PlaceDetailsToolContributor`
resolves the overlay title from the injected app-language `AppStrings`
(`R.string.place_choice_title` — RU `Уточните место`, EN `Clarify the place`). The model-facing
choice result JSON and status are unchanged.
