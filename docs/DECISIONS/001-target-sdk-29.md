---
description: Why targetSdk stays at 29 despite newer compile SDK.
keywords: [storage, energydata, legsdk]
status: Accepted
related: [../PERFORMANCE.md]
---
# ADR-001 Keep targetSdk at 29

Status: Accepted

## Context

Trip history is read from `/storage/emulated/0/energydata/` on the DiLink head unit. Min SDK is 29, compile SDK is 34, and the Play-invisible sideload distribution means `ExpiredTargetSdkVersion` lint is disabled.

## Decision

`targetSdk` stays at 29 (`app/build.gradle.kts`, with the rationale in a code comment). It is not bumped alongside `compileSdk`.

## Consequences

`requestLegacyExternalStorage` keeps working on DiLink Android 12, so `listFiles()` on the energydata directory keeps returning trip data. Bumping to 30+ would silently break trip history with no replacement API on this head unit.

## Compliance

Any PR raising `targetSdk` must prove energydata access still works on-device; otherwise it is rejected.
