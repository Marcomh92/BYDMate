# BUG-031 - v1 automation dialer builds tel: URI without encoding the number

- **Status:** OPEN (recorded 2026-12-21 during the assistant car-test fixes close-out; outside the plan's D6.2 hop list)
- **Found by:** U-R final review (S1); execution-plan cross-unit follow-up note
- **Date:** 2026-12-21

## Description

The v1 automation dial path builds its intent with `Uri.parse("tel:$phone")` at `app/src/main/kotlin/com/bydmate/app/data/automation/ActionDispatcher.kt:1435`. A stored number containing `#` (or other URI-significant characters) would be truncated/misparsed as a fragment — the same hazard the car-test fixes removed from the assistant dial hops by routing every hop through the shared `telUri` (`agent/call/CallStarter.kt`, `Uri.encode(number, "+")` / `Uri.fromParts`). Unchanged from before the car-test fixes; the plan's D6.2 hop list covered assistant hops only.

## Location

- `app/src/main/kotlin/com/bydmate/app/data/automation/ActionDispatcher.kt:1435` (`dial` action)

## Expected behavior

The automation dialer dials the exact stored number in dialable form, with `#` encoded, like every assistant dial hop.

## Actual behavior

`Uri.parse("tel:$phone")` interpolates the raw payload phone; a `#` in the number starts a URI fragment and the dialed number is truncated.

## Impact

Low: requires a `#`/`*` service-code-style number in an automation dial action; ordinary numbers are unaffected.

## Reproduction

Create an automation dial action whose phone payload contains `#` (e.g. a service code), trigger it, and observe the dialer receiving a truncated number.
