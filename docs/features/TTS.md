---
description: Speech-synthesis subsystem contract — local Sherpa voices, online streaming router, resume bounds, tuning.
keywords: [tts, voice, synthesis, streaming]
status: Current
related: [ASSISTANT.md, ../ARCHITECTURE.md, ../DECISIONS/012-online-tts-live-streaming.md, ../DECISIONS/010-dutch-assistant-language.md, ../DECISIONS/013-assistant-audio-output-media-policy.md, ../DECISIONS/017-opencode-go-and-chirp-tts.md]
---
# TTS (speech synthesis)

How the assistant's replies become audio: local Sherpa VITS voices and the online streaming router (`voice/`, `voice/online/`). Recognition and the agent loop are separate (`docs/features/ASSISTANT.md`, `docs/VOICE_COMMANDS.md`).

## Boundaries

In scope: local Dutch/Russian/English offline voices, online providers/models/streaming/reconnect, per-language tuning, phrase cache identity, settings/backup/diagnostics/strings for speech.

Out of scope: assistant text LLM provider changes; speech recognition (ASR); new car write commands; Room migration; Supertonic Dutch and MLS Dutch voices (dropped per owner); compacting legacy history.

## Pipeline

Assistant final replies reach TTS through `assistant/voice/SpeechSink.kt`, which enqueues whole messages on a `SpeechQueue` and forwards message-level events to the Stage (INV-411). When the "Speak agent replies aloud" toggle is off, `SpeechSink.start` returns null (read via `VoiceGate::ttsEnabled` on every start) and the Stage runs text-only — no false call-announcement failure is reported. The legacy voice-controller path chunks via `voice/online/SpeechSegmenter.kt` (provisional first clause before the sentence terminator; the deleted v1 `SentenceChunker` is gone, Phase C) → `voice/online/TtsRouter.kt` → online backends or local `voice/SherpaTtsEngine.kt`. The router owns text/segments/order/recovery; the engine owns frames/preroll/stall; backends own HTTP/decode/cancel; catalogs own data; UI renders descriptors.

- **INV-401 No whole-stream wall-clock cap in the streaming path.** Streaming clients are bounded per read (connect 15 s, first chunk 3.5 s, per-chunk idle 6 s); unary keeps a 35 s cap. Engine stall bound is 60 s, hang-rescue wait bound 15 min.
- **INV-402 Clause resume bound: 0 words skipped, ≤1 clause repeated.** Clauses are 20–40 chars on word boundaries (no split abbreviations/numbers); concatenating clauses reproduces the original text. Same-provider retry (free when unheard), then reconnects from the ledger resume point (2 per clause, 3 per reply); local speaks only the remainder after the bounds, or when the provider is unavailable/has no key. No unplayed remainder is dropped.
- **INV-403 `stop()`/barge-in cancels instantly.** In-flight streams and reconnects are cancelled; no resurrected speech; a device refusal after heard audio silences without local fallback.
- **INV-404 Phrase identity includes transport+locale+model+voice+format** (`PHRASE_FORMAT = 4`); audio never replays across providers or languages.
- **INV-405 Gemini precedence is Google-direct whenever the Google key exists**, for unary, streaming and identity alike; else OpenRouter. The diagnostic dump mirrors this (`gemini_transport=google|openrouter`) with no key material.
- **INV-406 Dutch tuning is per language/voice, versioned.** `TtsTuning.VERSION = 2`; the offline PCM cache key carries the version. Dutch int8 voices (pim/nathalie/alex/ronnie, 21 MB, sha-verified before untar) and rdh fp32 (67 MB, no published sha) are CC0 (nathalie notes Hi-Fi TTS attribution).

## Inter-message pause

Messages enqueued on one `SpeechQueue` in a turn (see `features/ASSISTANT.md`, AV-14; the v1 INV-318/319 output-message model is retired) are separated by a short natural pause rendered as silence through the audio path — never `delay()`, so `speaking`/`audible` stay true across the pause and the 400 ms media release grace (ADR-013) and 200 ms echo grace never flap.

- **INV-409 One 300 ms rendered silence between messages only.** `voice/TtsEngine.kt` owns the boundary: `SpeechQueue.endMessage()` (default no-op) plus `INTER_MESSAGE_PAUSE_MS = 300L`. No leading pause, no trailing pause on `finish()`; pause failure fails closed (remainder silenced). `voice/online/SpeechSegmenter.kt` flushes the message tail in `endMessage()` and increments `messageIndex` (clause ids/sentenceIndex/char offsets stay turn-global; text never lost/duplicated). Online (`voice/online/TtsRouter.kt`) orders `endMessage()` through the pending input channel; prefetch still starts the next message's first clause while the previous message's last clause plays (prosody `previousText` resets at the boundary); playback inserts the pause via `delegate.playPcmStream(silence, rate)` before the next message's first clause; `switchToLocal` handoff preserves boundaries via the offline `endMessage()`. Offline (`voice/SherpaTtsEngine.kt`) lazily arms the pause in `endMessage()` only when text was enqueued since the previous boundary; the next `enqueue()` posts a 300 ms zero-frame silence write on the tts worker before that sentence's synth task. `stop()`/supersede semantics unchanged.

## Speech-start notification

- **INV-410 Audio start means first audible write, once per speech unit.** `voice/TtsEngine.kt` adds default no-op-safe callbacks — 3-arg `speak(text, onAudioStarted)` / `playPcm(samples, sampleRate, onAudioStarted)` (engines that cannot report a start report a true enqueue immediately) and `SpeechQueue.setSpeechStartListener` (default no-op, null clears). `voice/SherpaTtsEngine.kt` fires on the first audible write of a `playPcm` call / queued sentence and notifies its queue listener; `voice/online/TtsRouter.kt` notifies on online streaming first-frame progress, whole-clause `playPcm` playback, and local-fallback queue starts, swallowing listener failures so TTS never breaks. `assistant/voice/SpeechSink.kt` forwards these events to the Stage (`assistant/stage/StageSpeech.kt`), which anchors card visibility to message audio start (AV-01) with a 4 s stall fallback; the legacy single-utterance path additionally bounds the wait with a 10 s watchdog (very slow synthesis may therefore report late/flush early).

- **INV-411 Message-level events on every queue path.** `SpeechQueue` message ids start at 0 and advance by one per `endMessage()` boundary; `setMessageListener` delivers `onMessageAudioStart(id)`, `onMessageAudioEnd(id)` and `onDrained()` in order on both paths — online (`voice/online/TtsRouter.kt` `OnlineSpeechQueue`, including local-fallback forwarding) and offline (`voice/SherpaTtsEngine.kt` `QueuedSpeech`). Listener failures are swallowed so TTS never breaks; `SpeechSink.stop()` detaches the listener before stopping the queue, so no event arrives after cancel.

## Providers

`voice/online/OnlineProviderCatalog.kt` is the single source of truth (providers, models, key gates, languages); picker, policy, diagnostics, language needs and post-restore probes derive from it.

| Source | Transport | Models |
|---|---|---|
| `gemini` | Google-direct `:streamGenerateContent` (L16 24 kHz mono) when the Google key exists, else OpenRouter unary | `gemini-3.8-flash-lite-tts` (fast, default), `gemini-3.8-flash-tts` (quality) |
| `chirp` | Cloud Text-to-Speech REST `text:synthesize`, one unary request per clause delivered as a single stream chunk (prefetch) | `chirp3-hd` (quality, unary on the wire, 24 kHz) |
| `seed` | OpenRouter unary | `bytedance-seed/seed-tts-3-0` |
| `minimax` | SSE streaming | `speech-2.8-turbo` |
| `elevenlabs` | `/stream` PCM 24000 | `eleven_flash_v2_5` (fast, default), `eleven_multilingual_v2` (quality) |

Provider/model/voice selection, the `elevenlabs` source + API-key pref/backup (`KeySlot.ELEVENLABS`), and `PHRASE_FORMAT` live under `voice/online/` and `voice/TtsVoiceCatalog.kt`.

- **Chirp 3: HD (`chirp`, ADR-017).** `voice/online/CloudTtsChirpBackend.kt` calls Cloud Text-to-Speech REST `POST https://texttospeech.googleapis.com/v1/text:synthesize` once per clause (plain `input.text`; `voice.languageCode`/`name`; `audioConfig.audioEncoding="LINEAR16"`, `sampleRateHertz=24000`) and decodes the base64 WAV via `WavCodec` — the WAV header rate is authoritative (24000 expected), a mismatch is resampled. The backend reports streaming capability and delivers each clause as one chunk, so the router prefetches clause N+1 while clause N plays; the 3.5 s first-chunk deadline and the retry/reconnect/local-fallback bounds (INV-401..403) apply unchanged. Authentication reuses the existing Google (Gemini) API key (`x-goog-api-key`, `KEY_GOOGLE_API_KEY`): no new key slot and no new backup entry. Assumption: the key works when the Cloud Text-to-Speech API is enabled for that key's project — the Settings hint says so, a rejected key fails its clauses into the usual fallback, and a 403 `SERVICE_DISABLED` maps to a clear message. Errors are bounded and redacted. `voiceIdentity = "chirp|texttospeech|<fullVoiceName>|linear16|24000"` (locale map includes `ar-XA` for Arabic); `PHRASE_FORMAT` is unchanged (INV-404). `OnlineProviderCatalog.CHIRP_LANGUAGES = ru, en, es, pl, ro, uk, ar, de, tr, nl`; KK and UZ have no Chirp 3: HD voices, so `TtsSourcePolicy` falls back there like any unsupported provider. Voices reuse the shared Gemini star names. Log tags `CloudTtsChirp:*`.
- **Gemini 3.8 facts.** Models need `v1beta`; streamed audio is headerless `audio/l16` (24 kHz, 16-bit, mono), unary audio is WAV; the models are not on Cloud Text-to-Speech — the Gemini API is the only API-key route (Vertex/Agent Platform are OAuth-only). The default model is Flash-Lite (`gemini-3.8-flash-lite-tts`); a stored user choice is kept, and model labels name each model and tier. Free-tier Google keys let Google use spoken input and allow human review; billing-enabled keys do not (the Settings hint states this).

## TTFA measurement (ADR-017)

- **INV-413/TTFA log.** `TtsRouter` logs one Info line per reply under the `TtsRouter` tag: `ttfa source=<id> identity=<voiceIdentity> first_chunk_ms=<T3-T0> reply_ttfa_ms=<T4-T0>` — T0 is the first clause enqueued, T3 is the first chunk of the currently active clause (a prefetched next-clause chunk counts only once its clause becomes active, adopted with its real arrival time), T4 is the first audio written. `voice/online/TtsLatencyStats.kt` is an app-scoped ring (last 50 replies per identity, max 64 identities); `DiagnosticDumpWriter` prints count/p50/p90 per identity (and an empty marker when none). A phrase-cache-hit first active chunk is logged but excluded from the percentiles, so percentiles compare live provider latency; offline fallback is not counted. The identity carries no key material.

## Assistant output route and gain

Assistant speech leaves the shared media channel: `voice/VoiceAudioPrefs.kt` owns `assistant_volume` (0..100, default 100) and `assistant_output_route` (`auto|voice|nav|notifications`, default `auto`) in the `voice` prefs file. `voice/SherpaTtsEngine.kt` resolves ordered `AudioTrack` candidates — AUTO uses the BYD voice stream 17 (non-legacy) / navigation stream 14 (Android 10 build) primary plus the accessibility fallback usage; an explicit route prepends Voice 17, Navigation 14, or Notifications usage (`USAGE_NOTIFICATION_EVENT` = 10) and appends the AUTO chain deduped. First resolvable candidate wins; all-fail keeps the `"audio track bad state"` failure. Gain applies once per track via `AudioTrack.setVolume` (clamped, non-finite sanitized); `voice/VoiceEarcon.kt` scales its tone volume by the same gain and picks the earcon stream from the route (AUTO 17/14, VOICE 17, NAV 14, NOTIFICATIONS `STREAM_NOTIFICATION` 5, `STREAM_MUSIC` fallback). Committing volume/route in Settings calls `ttsEngine.reload()`.

- **INV-407 Unknown prefs fail closed.** `fromPref(null/unknown)` returns `AUTO` / `DUCK`; volume is clamped 0..100 with non-finite gain sanitized; volume adjustments never raise media above the saved restore level. A manual `STREAM_MUSIC` change during a volume hold ends the hold, and the adopted level becomes the new restore level.
- **INV-408 Gain is digital attenuation relative to the chosen stream.** Independent assistant volume comes from the separate stream's system slider plus the 0..100 % gain; the gain never amplifies above the stream volume.
- **INV-412 Never duck the stream TTS plays on.** `voice/AssistantMediaCoordinator.kt` never ducks the stream TTS plays on (primary-first stream detection; the accessibility stream constant is 10 in `voice/VoiceAudioPrefs.kt`); firmware-owned voice duck stays orthogonal (skipped while the firmware duck owns media handling). Speaking edges are debounced/latched across clauses and messages (`ReplyTrackedTtsEngine` in `voice/TtsEngine.kt` latches a reply), so one reply is one hold.

## Settings, backup, diagnostics

New prefs (source, per-provider model, ElevenLabs key, plus `assistant_volume`, `assistant_output_route`, `media_on_listen`, `media_on_speak`) stay in the `voice` prefs file and restore from backup with no schema or backup-code change; post-restore probes and key intake cover the ElevenLabs key. Chirp adds no pref beyond the shared source/model choice: it reuses the Google key (no new key slot, no new backup entry). The online TTS card shows the current assistant language as a read-only row linking to the existing language subpage (no new language pref), plus two hints: Chirp uses the Google key and needs the Cloud Text-to-Speech API enabled for that key's project, and free-tier Google keys let Google use spoken text while billing-enabled keys do not. `DiagnosticDumpWriter` prints source, minimax provider, offline voice, gender, online voice and the effective model per provider, plus the TTFA percentiles (see TTFA measurement) — never key material. New strings exist in RU+EN (`app/src/main/res/values/strings.xml`, `app/src/main/res/values-en/strings.xml`).

## Dependencies

Needs: provider key (OpenRouter/Google/ElevenLabs/MiniMax) for the matching source; downloaded offline voice for local speech. Provides: spoken replies to `VoiceController`; TTS readiness to language needs and the setup wizard.

## Known gaps

- VITS per-language tuning has no direct test seam (accepted risk); `VoiceModule` catalog↔backend seam is untested.
- `RetryPolicy` backoff is 150→300→600 ms without jitter, and 600 ms applies only with custom bounds.
- On-device verification not performed (no adb device attached): real 4G disconnect mid-answer, barge-in during reconnect, Dutch listening A/B, two warm models RAM, single arm64 JNI lib packaging.
