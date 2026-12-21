# BUG-030 - Maps-started route destination not exposed; NL route words and capture parsing await the D4.4 capture

- **Status:** OPEN (recorded 2026-12-21 during the assistant car-test fixes close-out; capture-dependent)
- **Found by:** source plan D4.2/D4.3/D4.4; U-R final review
- **Date:** 2026-12-21

## Description

Two capture-dependent limits remain after the car-test fixes:

1. **Destination limit.** A route the driver started manually in Google Maps may expose no destination through navdata at all. `route_status`/`<context route>` then omit the destination with `destination_known:false` + `destination_reason:"not_exposed_by_navigator"` (honest by design, INV-308), and `add_stop` on such a route asks for the final destination (`needs_final_destination`, D2.6). No capture-to-destination parser exists, and none can be written until a capture shows whether the navigator exposes a parseable destination text.
2. **NL verification.** The NL hour/minute units and arrival words in `navdata/NavLanguageWords.kt` (and the NL arrival candidates in `NavManeuverCodes`) are table-driven and fail-closed, but unverified against real Google Maps NL strings. The NL test fixtures are synthetic until the owner's D4.4 capture (opt-in "Capture navigation texts (15 min)", local diagnostic dump only) supplies real texts.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/services/RouteDestinationResolution.kt` (shared destination resolver)
- `app/src/main/kotlin/com/bydmate/app/navdata/NavLanguageWords.kt`, `app/src/main/kotlin/com/bydmate/app/navdata/NavManeuverCodes.kt`, `app/src/main/kotlin/com/bydmate/app/navdata/NavRouteFacts.kt`
- `app/src/main/kotlin/com/bydmate/app/navdata/NavigatorTextCapture.kt` (capture ring feeding the diagnostic dump)

## Expected behavior

After the owner collects one D4.4 capture drive: NL units/arrival candidates confirmed or corrected against the captured strings, and a capture-to-destination parser added only if the capture shows a reliable destination text.

## Actual behavior

Until then: NL candidates stay unverified, and a Maps-started route without an exposed destination is reported as unknown rather than guessed.

## Impact

Low: answers stay honest (never fabricated); the NL driver may hear a missing destination or an unparsed arrival word in cases EN/RU already handle.

## Reproduction

Start a route manually in Google Maps, ask "waar rijden we heen?" — destination is omitted. Enable navigator text capture for one drive and inspect the `--- navigator text capture ---` dump section for the real NL strings.
