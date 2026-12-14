# BUG-003: contact search misses ё/е folding

**Status: FIXED (2026-12-13)** — `ContactNormalizer.normalizeQuery` folds `ё`→`е` after lowercasing,
and `AndroidContactsProvider.buildSelection` folds the `DISPLAY_NAME` column the same way so the SQL
prefilter admits the row before ranking. Regression coverage: `ContactNormalizerTest` (both
directions) and the provider's prefilter tests (stored `Артём` / query `артем` and the reverse).
Verified by the dedicated test review: both tests fail if the fold is removed.

## Description

`ContactNormalizer` never folds `ё` to `е`, so a query typed with `е` cannot match a stored
name spelled with `ё` (and vice versa). Russian phone books routinely store `Артём`/`Алёна`
while drivers say `артем`/`алена` — those contacts are unreachable by name.

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/contacts/ContactNormalizer.kt`
  - `normalizeQuery`: lowercases and strips punctuation but keeps `ё` as-is.
  - `STEM_ENDINGS`: no `ё`-carrying ending (`ёй`, `ём`, …), and no `е`/`ё` folding anywhere.
  - `rank`/`score`: every tier compares the raw strings, so `ё ≠ е` at each one.

## Expected Behavior

Per the contacts contract: `ё/е` forms match a stored name — `rank([Артём], "артем")`
returns the contact, and `rank([Артем], "Артём")` returns the contact.

## Actual Behavior

Both return an empty list. Traced for `rank([Contact("Артём")], "артем")`:

- needle = `артем`; queryStems = `stemCandidates("артем")` = `{артем, арт}` (strips `ем`).
- name = `артём`; nameStems = `stemCandidates("артём")` = `{артём}` (`ём ≠ ем`, no strip).
- Intersection is empty, so tiers 85/35 miss; exact, prefix, word-prefix, and contains all
  compare `ё` against `е` literally and miss too. The contact is dropped.

The reverse direction fails symmetrically (`{артём}` vs `{артем, арт}`).

## Impact

Contacts whose names contain `ё` (Артём, Алёна, Семён, Пётр, Фёдор, …) are invisible to
`search_contacts`, `navigate_to_contact`, and number-first `place_call` resolution unless the
query spells the name with the exact same `ё/е` letter. The voice path is the worst hit:
recognition output rarely preserves `ё`.

## Reproduction

Failing test: `ContactNormalizerTest.yo and ye spellings resolve to the same stored name`
(`app/src/test/kotlin/com/bydmate/app/agent/contacts/ContactNormalizerTest.kt`).
Companion passing test `yo spelling is not mangled by normalization` proves `ё` survives
normalization — only the folding is missing.

## Suggested Fix (production owner decides)

Fold `ё`→`е` in `normalizeQuery` (both sides fold at once since stored names go through the
same function in `score`), or add the `ё`-carrying endings to `STEM_ENDINGS`. Either keeps
the MIN_STEM floor that prevents bare-ending matches.
