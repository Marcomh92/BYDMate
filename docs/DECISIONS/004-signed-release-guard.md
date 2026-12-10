---
description: Why release builds fail without signing config and how the key is handled.
keywords: [signing, keystore, apksigner]
status: Accepted
related: [../FORK_SYNC.md]
---
# ADR-004 Signed-release guard

Status: Accepted

## Context

Published APKs must be signed with the stable fork identity (subject `CN=BYDMate, O=BYDMate, C=RU`) so installs update in place. CI and fresh clones have no signing key.

## Decision

`app/build.gradle.kts` fails `assembleRelease`/`bundleRelease` when root `keystore.properties` is absent. The escape hatch `-PallowUnsignedRelease` exists for CI only and must never produce a published APK. Key material (`bydmate-release.jks`, `keystore.properties`) is gitignored and documented in `docs/FORK_SYNC.md` §6.

## Consequences

An unsigned release can never be published by accident; every published artifact carries the same signing identity, verifiable with `apksigner verify --print-certs`.

## Compliance

Release verification (rebuild + signature check per `docs/FORK_SYNC.md` §3–§5) is part of every sync.
