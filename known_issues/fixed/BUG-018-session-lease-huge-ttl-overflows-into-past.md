# BUG-018 — SessionSurfaceLease huge TTL overflows into the past

- **Status:** FIXED 2026-12-16
- **Found by:** U4 session-lease test creation (2026-12-16)
- **Date:** 2026-12-16

## Description

`SessionSurfaceLease.acquire(surfaceId, ttlMs)` computes the deadline as
`now + ttlMs.coerceAtLeast(1L)` without saturation. For a very large `ttlMs`
(e.g. `Long.MAX_VALUE`, the "effectively unbounded" value a caller would
naturally pass instead of `null`), the addition wraps to a negative
`expiresAtMs`, so the very next `isActive()`/`activeCount()` prune treats the
fresh lease as already expired. The token is dead on arrival despite the
caller asking for the longest possible bound.

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/SessionSurfaceLease.kt`, `acquire()`
  (deadline computation, line ~101: `ttlMs?.let { now + it.coerceAtLeast(1L) }`).

## Expected behavior

A lease acquired with `ttlMs = Long.MAX_VALUE` at `nowMs = 1_000` is still
active at `nowMs = 2_000` (and for any reachable monotonic instant): the
deadline saturates at `Long.MAX_VALUE` instead of wrapping.

## Actual behavior

`1_000 + Long.MAX_VALUE` overflows to a negative value; `pruneLocked` sees
`now >= expiresAtMs` immediately and removes the token. `token.isActive` is
false on the first query after acquisition.

## Impact

Low in current production wiring: every in-tree caller passes a bounded TTL
(card `ttlMs`, the 60 s choice TTL, the confirmation `timeoutMs`) or `null`,
so no live surface hits the overflow today. It is a latent trap in the public
coordinator API: the obvious "no practical expiry" spelling (`Long.MAX_VALUE`)
silently yields a dead lease, which would drop the session pin under a
pending surface — exactly the failure U4 exists to prevent.

## Reproduction

`SessionSurfaceLeaseTest` — ``a huge ttl does not overflow into the past``:
acquire with `ttlMs = Long.MAX_VALUE` at fake-clock 1_000, advance to 2_000,
assert the token is active. Fails with `AssertionError` at the `isActive`
assertion.

## Fix (2026-12-16)

Fixed in `SessionSurfaceLease.acquire()` with saturating deadline arithmetic inlined to keep
the class under detekt's function threshold. The `SessionSurfaceLeaseTest` regression
`a huge ttl does not overflow into the past` passes, and the 9 U4 test classes (189 tests)
plus detekt pass.
