# BUG-015 — POI path leaks Russian status words and prefix into EN UI

- **Status:** FIXED 2026-12-16
- **Found by:** final documentation review of the BUG-010/011/012/013 fix (2026-12-16)
- **Date:** 2026-12-16

## Description

Two POI-path strings bypass the BUG-012 display-layer localization: `PoiPresentation.kt` builds
the on-route detail as `"сегодня $hours · $detour"` (hardcoded Russian prefix), and
`BraveSearchClient.CLOSED_TODAY = "закрыто"` flows into Brave POI/place today-hours. In
English/Dutch locales these Russian words appear in POI UI and choice details.

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/poi/PoiPresentation.kt` — `"сегодня $hours · $detour"`.
- `app/src/main/kotlin/com/bydmate/app/agent/BraveSearchClient.kt` — `CLOSED_TODAY`.

## Expected behavior

POI detail prefix and closed-today status go through the same display-layer localization as
`place_details` (RU+EN string resources; model-facing JSON keeps stable raw tokens).

## Impact

Localization-only: EN/NL drivers see Russian words in on-route POI details. Search, ranking, and
detour figures are unaffected.

## Resolution

Fixed 2026-12-16 at the presentation layer: new pure template `agent/poi/PoiDisplayWords.kt`
(`poiDisplayWords(strings)` from the injected app-language `AppStrings`) is resolved in
`PoiToolContributor` and passed to `PoiPresentation`, localizing all 8 `PoiKind` overlay titles
(new `poi_choice_title_*`), the today-hours prefix (reused `place_choice_today_hours`), the
closed/open-24-7 status words (reused `card_place_closed` / `card_place_open_24_7` via
`OpeningHoursDisplay.localize`), the traffic/estimate detour wording (new
`poi_choice_detour_traffic` / `poi_choice_detour_estimate`), and the under-minute/minutes/metres/km
units (reused `card_place_*`). Raw labels, hints, result JSON, and `BraveSearchClient.CLOSED_TODAY`
stay model-facing and unchanged; RU display output is byte-identical. New RU+EN strings carry
`tools:ignore="MissingTranslation"`.
