# BUG-039 - Other locales keep stale Cloud Text-to-Speech wording for reworded TTS failure keys

- **Status:** OPEN (recorded 2026-12-21 during U2-E item-2 review round 1)
- **Found by:** U2-E production review (`assistant-improvements-U2-E-reviewer-1.md`)
- **Date:** 2026-12-21

## Description

U2-E reworded the four `tts_online_failed_google_*` failure strings (`..._api_disabled`, `..._billing_disabled`, `..._key_restricted`, `..._key_type`) in the Russian default (`app/src/main/res/values/strings.xml`) and English (`app/src/main/res/values-en/strings.xml`) resources to Gemini API / Generative Language API wording, per the item-2 design. The five other active locale files still carry the old Cloud Text-to-Speech translations for those four keys, so users on those locales see stale wording instead of the updated message (and do not fall back to Russian because translations exist).

## Location

- `app/src/main/res/values-be/strings.xml`
- `app/src/main/res/values-es/strings.xml`
- `app/src/main/res/values-pl/strings.xml`
- `app/src/main/res/values-pt/strings.xml`
- `app/src/main/res/values-zh/strings.xml`
- Keys: `tts_online_failed_google_api_disabled`, `tts_online_failed_google_billing_disabled`, `tts_online_failed_google_key_restricted`, `tts_online_failed_google_key_type`
- Related non-blocking note: `settings_tts_chirp_google_key_hint` still mentions Cloud Text-to-Speech in RU/EN (hidden debug setting hint; outside item-2 string scope).

## Expected behavior

Those locales either carry updated Gemini API wording for the four keys or omit the keys so Android falls back to the updated Russian default (matching the RU+EN-only string policy).

## Actual behavior

The four keys keep old Cloud Text-to-Speech translations in be/es/pl/pt/zh, while RU and EN now reference Gemini API.

## Impact

Low: stale wording in secondary locales only; no functional or crash impact. The failure semantics remain correct.

## Reproduction

Open the five locale string files and inspect the four `tts_online_failed_google_*` keys; switch app locale to one of be/es/pl/pt/zh and trigger the corresponding Google TTS setup failure.
