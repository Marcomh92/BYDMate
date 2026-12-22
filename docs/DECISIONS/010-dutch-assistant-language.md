---
description: Why Dutch ships on Google-direct Gemini transports with CC0 Piper voices and a first-class selectable recognizer (Parakeet default, Whisper options, cloud).
keywords: [dutch, gemini, google-direct, whisper, piper]
status: Accepted
related: [../ARCHITECTURE.md, 005-sherpa-pinned-aar.md, 012-online-tts-live-streaming.md, 020-stt-model-selection-and-routing.md]
---
# ADR-010 Dutch assistant language on Google-direct transports

Status: Accepted

## Context

Dutch was not selectable, so a Google-key user could get neither Dutch answers nor Dutch speech. Gemini understands Dutch natively; the missing surface was the language entry, Dutch prompt/overlay copy, speech output and recognition routing. The Google AI Studio key already existed in settings for chat; no new provider or preference was wanted.

## Decision

1. **Google-direct TTS is a transport of the existing `gemini` source, not a new source id** (`voice/online/GeminiTtsBackend.kt`, OpenRouter or `voice/online/GoogleAiStudioTtsBackend.kt` per call). **Amended 2026-12-14 (ADR-012): Google-direct takes precedence whenever the Google key exists** — for unary, streaming and phrase identity alike — because only Google-direct streams; OpenRouter is the fallback transport. No preference, backup, picker or `tts_source` ripple, and no silent-offline failure from picking a source without its key.
2. **Gemini TTS goes through `generateContent`** (documented unary path) in one isolated class; the request always names a BCP-47 locale (`nl-NL` for Dutch) because pronunciation is otherwise auto-detected.
3. **Dutch offline voices are `pim` (`nl_NL`, male) and `nathalie` (`nl_BE`, female)** (`voice/TtsVoiceCatalog.kt`, 21 MB int8 Piper archives from the k2-fsa tts-models release), chosen for CC0 licensing; `miro-high` (CC BY-NC-ND) and `dii-high` (CC BY-NC-SA) were rejected for app distribution. Both archives bundle `espeak-ng-data`, like the existing Russian Piper voices.
4. **The optional Dutch on-device recognizer is Whisper tiny** (multilingual, ~111 MB, sha-pinned, in `voice/AsrModelSpec.kt`), since no Dutch nemo/Canary model exists. `runnableForLanguage(NL)` returns null until it is installed, so a fresh install uses cloud recognition and the settings list does not nag for an optional download. **Amended 2026-12-22 (ADR-020): superseded** — Dutch is now first-class in the STT selector (`voice/AsrModelSpec.kt`, `voice/SttRoute.kt`): the NL baseline is Parakeet TDT v3 when installed, then Whisper large-v3-turbo as an explicit accuracy option, then the legacy Whisper tiny install, then cloud (online default OpenRouter `openai/whisper-large-v3-turbo`). Whisper tiny is a legacy stopgap, not "the Dutch model".
5. **Cloud recognition routes per utterance from the live configured state** (`voice/online/GoogleAiStudioSttClient.kt`, shared `voice/online/CallAwait.kt` helper): OpenRouter or Google, never a cached flag, so a cold start with only a Google key never tries OpenRouter first. `LanguageNeed.OPENROUTER_KEY` became `CLOUD_KEY` (either key satisfies it with the Gemini source; Seed still needs OpenRouter).
6. **`counterpart(voice, language)` keeps the current voice** when no opposite-gender voice speaks the new language, instead of falling back to a Russian voice that cannot speak it.

## Consequences

- Dutch works end to end on a Google key alone; Google-direct takes precedence (ADR-012), so existing installs that also hold an OpenRouter key switch transports without a settings change. Dutch recognition no longer depends on the Whisper-tiny install state: Parakeet/Whisper-turbo are selectable offline models and cloud remains available per ADR-020.
- Dutch has no offline NLU command pack: commands go through the agent like every other online-only language. Model downloads stay arm64-only, pinned and sha-verified, never bundled in the APK.
- The phrase-cache identity includes transport and locale, so audio never replays across providers or languages.

## Compliance

Do not add a new `tts_source` value to split Google-direct Gemini from OpenRouter Gemini; do not route recognition from a cached flag. New offline voices must be CC-licence-clean for app distribution (CC0/CC-BY preferred, NC/ND rejected).
