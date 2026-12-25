# BUG-047 - phonelink imports outside the ports/services adapter layer

- **Status:** FIXED 2026-12-24 (production readiness W-19b/W-20; see Resolution)

**Severity:** Low (architecture guard, TST-12) · **Found:** W-19b test pass, 2026-12-24
**Failing test:** `AssistantArchitectureTest.assistant sources do not import phonelink outside ports and services`
(plus the pre-existing protocol-internals test, which the same files also violate).

## Description

Plan TST-12 requires the architecture guard to ban all of `phonelink/` outside the ports.
Production currently imports concrete phonelink types — and in places protocol internals —
from the assistant capability tree, e.g.:

- `assistant/capabilities/messages/SendMessageTool.kt` imports
  `protocol.MessagesCodecs`, `protocol.SmsCodecs`, `protocol.ContactNumber`,
  `protocol.ContactNumberType` plus `phonelink.LinkContactsSource`, `LinkFailure`,
  `LinkMessagesSource`, `LinkResult`, `LinkStatus`, `PhoneRoute`, …
- `assistant/services/CalendarService.kt` imports `protocol.LinkTime` (services are the
  exempt adapter layer in the new guard, but the older protocol-internals test bans the
  whole assistant tree, so that test is red too).

## Expected vs actual

Expected (TST-12 / D-rules): capability code depends only on `assistant/ports` types;
concrete phonelink and protocol types stay behind the ports implemented in services.
Actual: capabilities import phonelink/protocol directly, so the port seam does not exist
for messages/calendar writes and a wire change ripples into capability code.

## Impact

Architecture drift only; no runtime behaviour change. Blocks the TST-12 guard from going
green and hides future protocol coupling.

## Reproduction

Run `AssistantArchitectureTest` (`./gradlew :app:testDebugUnitTest --tests "*AssistantArchitectureTest*"`):
`assistant sources do not import phonelink protocol internals` and
`assistant sources do not import phonelink outside ports and services` fail listing the files above.

## Fix direction (production owner)

Move the codec/number parsing behind port types (e.g. expose route/contact/send results as
port DTOs), replace `protocol.LinkTime` use in services with the injected phone-time source,
then delete the exemptions. Do not weaken the guards.

## Resolution (2026-12-24)

Implemented behind the ports layer: port-side type aliases and facades in `assistant/ports/` (`PhoneLinkPortTypes.kt`, `PhoneLinkContract.kt`, `LinkResultAccess.kt`, `CalendarTimeRules.kt`), the calendar port implementation moved to `assistant/services/LinkCalendarPort.kt`, and number-conversion helpers moved to `phonelink/LinkMessageNumbers.kt`. No `phonelink/**` import remains in `assistant/**` outside `assistant/ports/` (services adapter layer exempt), and no `phonelink.protocol.*` import remains anywhere in `assistant/**`; `AssistantArchitectureTest` guards both rules unweakened.
