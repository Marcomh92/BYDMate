---
description: Why BYD framework stubs are compile-only and never packaged.
keywords: [bydauto, apk, classpath]
status: Accepted
related: [../ARCHITECTURE.md]
---
# ADR-002 bydauto-stubs stays compileOnly

Status: Accepted

## Context

Push listeners subclass hidden BYD framework classes that exist only on the head unit (`:bydauto-stubs` module).

## Decision

The stubs are `compileOnly` for the app and `testImplementation` for unit tests (`app/build.gradle.kts`). Nothing from the stubs module may land in the APK.

## Consequences

The APK stays free of shadow framework classes (no conflicts with the real ones on-device), while unit tests can still load the push-listener classes on the JVM via the test-runtime substitute.

## Compliance

New dependencies on `:bydauto-stubs` must keep the `compileOnly` configuration; any `implementation(...)` reference to it fails review.
