# BUG-045 - Initiative dedupe treats a null dedupeKey as a shared key

- **Status:** FIXED 2026-12-23 (`InitiativeEngine.kt`: `dedupeKeyOf` returns null for a null `dedupeKey`; dedupe applies only to non-null keys; `InitiativeEngineTest` 25/25 pass; `:app:detekt` clean)
- **Found by:** P8-T1 tests, 2026-12-23
- **Location:** `assistant/initiative/InitiativeEngine.kt` - `dedupeKeyOf` (kind to dedupeKey.orEmpty()) and `duplicateReasonLocked`

## Description

`dedupeKeyOf` maps a null `dedupeKey` to `""`, so every P2 item of the same kind without an
explicit dedupe key shares one dedupe identity. While one is pending, a second distinct item
of that kind is rejected as `duplicate`; after one is delivered, `deliveredByKey` blocks any
later null-key item of that kind for the rest of the drive (until a start edge resets it).

## Expected behavior

Plan Section 4.8.4: dedupe is "per kind and entity" - the entity is the `dedupeKey`. An item
without a dedupe key has no entity identity to dedupe on and must not block distinct items.
Dedupe should apply only when `dedupeKey` is non-null.

## Impact

Proactive monitors that submit P2 items without a dedupe key (distinct ids/kinds instances,
e.g. two briefings or a briefing after another null-key briefing) silently lose all but the
first per kind per drive, with only a `duplicate` trace drop.

## Reproduction

`app/src/test/kotlin/com/bydmate/app/assistant/initiative/InitiativeEngineTest.kt`:
`P2 delivers earliest expiry first` submits two BRIEFING items with expiries +60s and +5s and
null dedupe keys; the second submission is rejected as duplicate and never enterspending, so
the earliest-expiry ordering cannot be observed. Marked `// KNOWN BUG (BUG-045)`.

## Resolution (2026-12-23)

`dedupeKeyOf` now returns `Pair<InitiativeKind, String>?`: `item.dedupeKey?.let { item.kind to it }`,
so an item without a dedupe key has no dedupe identity. `duplicateReasonLocked` returns null
immediately when the key is null (neither pending nor delivered history can mark it duplicate),
and delivery records `deliveredByKey` only for a non-null key. Dedupe for items with a key is
unchanged, including the running-late repeat rule when `lateByMs` grew by at least
`INITIATIVE_LATE_REPEAT_GROWTH_MS`; a start edge still clears `deliveredByKey`.
