# BUG-011 — OpeningHoursParser week-wrap never crosses Saturday into Sunday

- **Status:** FIXED 2026-12-15
- **Found by:** U2 `place_details` test suite (`OpeningHoursParserTest.week-wrapping range covers the weekend`)
- **Date:** 2026-12-15

## Description

`OpeningHoursParser.parseDays` walks a wrapping weekday range (e.g. `Fr-Mo`) forward with
`nextDay`, but `nextDay` does not wrap Saturday back to Sunday: it maps `SUNDAY -> MONDAY`
and otherwise returns `day + 1`, so `nextDay(SATURDAY) == 8` — a day value that never occurs.
The bounded 7-step walk therefore collects `{6, 7, 8, 9, 10, 11, 12}` instead of
`{Fri, Sat, Sun, Mon}`. Any OSM `opening_hours` rule whose range crosses Saturday into Sunday
(`Fr-Mo`, `Sa-Su`, `Th-Tu`, …) matches nothing, and a place that is actually open today is
reported `"закрыто"` instead of today's hours.

## Location

`app/src/main/kotlin/com/bydmate/app/agent/place/OpeningHoursParser.kt` — `nextDay()`:

```kotlin
private fun nextDay(day: Int): Int = when (day) {
    Calendar.SUNDAY -> Calendar.MONDAY
    else -> day + 1
}
```

The special case is backwards: the wrap that matters is `SATURDAY -> SUNDAY`.

## Expected behavior

`OpeningHoursParser.today("Fr-Mo 10:00-20:00", sunday)` returns `"10:00–20:00"`;
`... (monday)` returns `"10:00–20:00"`.

## Actual behavior

Both return `"закрыто"` (the rule parses fine but matches no weekday, so the fully-parsed
schedule path yields `CLOSED`).

## Impact

Weekend hours for places whose OSM tag uses a wrapping range are shown as closed on the
place card and spoken to the driver. Non-wrapping ranges (`Mo-Fr`, `Mo-Su`, single days)
are unaffected.

## Reproduction

Run `:app:testDebugUnitTest --tests "com.bydmate.app.agent.place.OpeningHoursParserTest"`:
`week-wrapping range covers the weekend` fails with
`expected:<[10:00–20:00]> but was:<[закрыто]>`.

## Resolution

Fixed `nextDay()` in `app/src/main/kotlin/com/bydmate/app/agent/place/OpeningHoursParser.kt`: the
special case now wraps `Calendar.SATURDAY -> Calendar.SUNDAY` (previously `SUNDAY -> MONDAY` plus
`day + 1` produced day 8 from Saturday). Wrapping ranges now include every weekday in the range.
While verifying this fix, `today()` also learned later-matching `off`/`closed` override semantics
so `Mo-Su 09:00-18:00; Su off` remains closed on Sunday now that `Mo-Su` includes Sunday.
