# BUG-029 - NL cross-format contact number matching does not dedup national vs international forms

- **Status:** FIXED 2026-12-24 (production readiness W-20b; see Resolution)
- **Found by:** source plan `plans/assistant-car-test-fixes-plan.md` D6.3 / U-D
- **Date:** 2026-12-21

## Description

Contact matching/dedup (`ContactNormalizer.normalizeNumber` in `agent/contacts/ContactNormalizer.kt`, matching-only since the car-test fixes) does not treat a Dutch national number (`06…`) and its international form (`+316…`) as the same number. The same contact stored under both forms can surface as two distinct matches instead of one deduped result. Dialing is unaffected: every dial hop uses the raw stored number through `PhoneNumbers.dialString` (ADR-018), so this is a matching-quality gap only, never a wrong-number dial.

## Location

- `app/src/main/kotlin/com/bydmate/app/agent/contacts/ContactNormalizer.kt` (matching/dedup key derivation)
- `app/src/main/kotlin/com/bydmate/app/agent/contacts/CompositeContactsProvider.kt` (dedup of layer results)

## Expected behavior

`06…` and `+316…` (and `00316…`) forms of the same subscriber number dedup to one match during contact search.

## Actual behavior

Cross-format forms are not recognised as equal; dedup misses them.

## Impact

Low: duplicate-looking results for the same contact in NL phonebooks; the driver picks by ordinal/label as today, and dialing still uses the exact stored number.

## Reproduction

Store the same contact once with a national-format number and once with the `+31…` form (or find both forms across provider/vendor/PBAP layers), then search contacts by name and observe both forms returned.

## Resolution (2026-12-24, W-20b)

Dutch national and international forms now normalize to one matching key (`06.`, `+316.` and `00316.` forms of the same subscriber number dedup to one match), with the RU 10-digit guard preserved (`agent/contacts/ContactNormalizer.kt`). Since 2026-12-25 this covers Dutch landlines (`020 …` and `+31 20 …`) as well as mobiles. Dialing still uses the raw stored number.
