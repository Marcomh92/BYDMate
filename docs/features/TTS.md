---
description: Speech-synthesis subsystem contract — local Sherpa voices, online streaming router, resume bounds, tuning.
keywords: [tts, voice, synthesis, streaming]
status: Current
related: [ASSISTANT.md, ../ARCHITECTURE.md, ../DECISIONS/012-online-tts-live-streaming.md, ../DECISIONS/010-dutch-assistant-language.md]
---
# TTS (speech synthesis)

How the assistant's replies become audio: local Sherpa VITS voices and the online streaming router (`voice/`, `voice/online/`). Recognition and the agent loop are separate (`docs/features/ASSISTANT.md`, `docs/VOICE_COMMANDS.md`).

## Boundaries

In scope: local Dutch/Russian/English offline voices, online providers/models/streaming/reconnect, per-language tuning, phrase cache identity, settings/backup/diagnostics/strings for speech.

Out of scope: assistant text LLM provider changes; speech recognition (ASR); new car write commands; Room migration; Supertonic Dutch and MLS Dutch voices (dropped per owner); compacting legacy history.

## Pipeline

Agent/voice-controller text → `agent/SentenceChunker.kt` (provisional first clause before the sentence terminator) → `voice/online/SpeechSegmenter.kt` → `voice/online/TtsRouter.kt` → online backends or local `voice/SherpaTtsEngine.kt`. The router owns text/segments/order/recovery; the engine owns frames/preroll/stall; backends own HTTP/decode/cancel; catalogs own data; UI renders descriptors.

- **INV-401 No whole-stream wall-clock cap in the streaming path.** Streaming clients are bounded per read (connect 15 s, first chunk 3.5 s, per-chunk idle 6 s); unary keeps a 35 s cap. Engine stall bound is 60 s, hang-rescue wait bound 15 min.
- **INV-402 Clause resume bound: 0 words skipped, ≤1 clause repeated.** Clauses are 20–40 chars on word boundaries (no split abbreviations/numbers); concatenating clauses reproduces the original text. Same-provider retry (free when unheard), then reconnects from the ledger resume point (2 per clause, 3 per reply); local speaks only the remainder after the bounds, or when the provider is unavailable/has no key. No unplayed remainder is dropped.
- **INV-403 `stop()`/barge-in cancels instantly.** In-flight streams and reconnects are cancelled; no resurrected speech; a device refusal after heard audio silences without local fallback.
- **INV-404 Phrase identity includes transport+locale+model+voice+format** (`PHRASE_FORMAT = 4`); audio never replays across providers or languages.
- **INV-405 Gemini precedence is Google-direct whenever the Google key exists**, for unary, streaming and identity alike; else OpenRouter. The diagnostic dump mirrors this (`gemini_transport=google|openrouter`) with no key material.
- **INV-406 Dutch tuning is per language/voice, versioned.** `TtsTuning.VERSION = 2`; the offline PCM cache key carries the version. Dutch int8 voices (pim/nathalie/alex/ronnie, 21 MB, sha-verified before untar) and rdh fp32 (67 MB, no published sha) are CC0 (nathalie notes Hi-Fi TTS attribution).

## Providers

`voice/online/OnlineProviderCatalog.kt` is the single source of truth (providers, models, key gates, languages); picker, policy, diagnostics, language needs and post-restore probes derive from it.

| Source | Transport | Models |
|---|---|---|
| `gemini` | Google-direct `:streamGenerateContent` (L16 24 kHz mono) when the Google key exists, else OpenRouter unary | `gemini-3.8-flash-tts` (quality, default), `gemini-3.8-flash-lite-tts` (fast) |
| `seed` | OpenRouter unary | `bytedance-seed/seed-tts-3-0` |
| `minimax` | SSE streaming | `speech-2.8-turbo` |
| `elevenlabs` | `/stream` PCM 24000 | `eleven_flash_v2_5` (fast, default), `eleven_multilingual_v2` (quality) |

Provider/model/voice selection, the `elevenlabs` source + API-key pref/backup (`KeySlot.ELEVENLABS`), and `PHRASE_FORMAT` live under `voice/online/` and `voice/TtsVoiceCatalog.kt`.

## Settings, backup, diagnostics

New prefs (source, per-provider model, ElevenLabs key) stay in the `voice` prefs file, restore from backup, and are covered by post-restore probes and key intake. `DiagnosticDumpWriter` prints source, minimax provider, offline voice, gender, online voice and the effective model per provider — never key material. New strings exist in RU+EN (`app/src/main/res/values/strings.xml`, `app/src/main/res/values-en/strings.xml`).

## Dependencies

Needs: provider key (OpenRouter/Google/ElevenLabs/MiniMax) for the matching source; downloaded offline voice for local speech. Provides: spoken replies to `VoiceController`; TTS readiness to language needs and the setup wizard.

## Known gaps

- VITS per-language tuning has no direct test seam (accepted risk); `VoiceModule` catalog↔backend seam is untested.
- `RetryPolicy` backoff is 150→300→600 ms without jitter, and 600 ms applies only with custom bounds.
- On-device verification not performed (no adb device attached): real 4G disconnect mid-answer, barge-in during reconnect, Dutch listening A/B, two warm models RAM, single arm64 JNI lib packaging.
