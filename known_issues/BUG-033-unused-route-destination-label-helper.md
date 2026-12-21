# BUG-033 - NavigationStateStore.routeDestinationLabel is production-dead but test-kept

- **Status:** OPEN (recorded 2026-12-21 during the assistant car-test fixes close-out; U-R nitpick N1)
- **Found by:** U-R final review N1
- **Date:** 2026-12-21

## Description

After Wave C routed both output chains (`route_status`, `<context route>`) through `RouteDestinationResolution.resolveRouteDestination`/`cleanDestinationLabel`, `routeDestinationLabel` in `app/src/main/kotlin/com/bydmate/app/agent/nav/NavigationStateStore.kt:137` has no production caller. Its only callers are tests (`RouteCoordinatesAndStateTest`). The helper keeps a subtly different contract — coordinate-shaped tracked labels pass through when facts are empty — which can mislead a maintainer who finds it referenced by tests.

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/nav/NavigationStateStore.kt:137`
- `app/src/test/kotlin/com/bydmate/app/agent/nav/RouteCoordinatesAndStateTest.kt`

## Expected behavior

One destination-resolution implementation serves production and tests; the dead helper is deleted.

## Actual behavior

The helper survives test-only, with looser coordinate-label semantics than the production resolver.

## Impact

Nitpick: dead code with a divergent contract; no runtime effect today.

## Reproduction

`grep routeDestinationLabel` — production callers: none; test callers: `RouteCoordinatesAndStateTest` only.
