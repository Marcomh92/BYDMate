---
description: Why OpenCode Go is a fourth fixed LLM slot and Chirp 3: HD a REST TTS source on the existing Google key, and how TTFA is measured.
keywords: [opencode-go, chirp, ttfa, session-header]
status: Accepted
related: [../features/ASSISTANT.md, ../features/TTS.md, 011-assistant-session-continuity.md, 012-online-tts-live-streaming.md, 016-assistant-v2-harness.md]
---
# ADR-017 OpenCode Go connection slot and Chirp 3: HD TTS source

Status: Accepted

## Context

Two provider additions were requested without new dependencies, new keys, or gRPC: OpenCode Go as an LLM connection, and Chirp 3: HD as an online TTS source. The app calls providers directly with user-entered keys (DPP-006), keeps `targetSdk` at 29, and measures latency on-device rather than assuming a provider's marketing tier is faster in the car.

## Decision

1. **OpenCode Go is a fourth fixed connection slot** (`opencode_go`, base `https://opencode.ai/inference/go/openai/v1`, default model `glm-5.3-flash`; keys `opencode_go_api_key` / `opencode_go_model` in `agent/LlmConnections.kt`). Resolver order is OpenRouter, Google, OpenCode Go, custom; OpenRouter remains the default primary and OpenCode Go is never the default. The slot is configured when its key is non-blank. Only the existing chat-completions wire carries OpenCode Go traffic; responses-, messages- and generateContent-native Go models are a documented gap, not translated server-side by assumption.
   - `LlmRequestHeaders.forConnection` (`agent/LlmRequestHeaders.kt`) sends headers only for this slot: `x-opencode-session: ses_<session id without hyphens>` (capped at 256 chars; a fresh UUID when no id is supplied) and `User-Agent: BYDMate/<VERSION_NAME> (Android; voice-assistant)`. Every other slot gets an empty map, so existing requests stay byte-identical.
   - Session identity follows where the cacheable prefix restarts (ADR-011, AV-08): assistant turns use `conversation.id` (a new conversation on idle expiry, model-facing settings change, or compaction gets a new id); detached automation runs get one fresh UUID per run, stable across their rounds; one-shot calls (connection check, key-intake probe) get a fresh id per call. Body `session_id` stays OpenRouter-only; OpenRouter detached runs now also carry a body `session_id` — an accepted side effect (sticky routing within the run).
   - `LlmWire.providerExtras` sends only `stream_options.include_usage=true` when streaming; no `reasoning_effort` (acceptance on the chat route is undocumented, and the settings card says the reasoning setting does not apply). `cachesStaticPrefix` stays OFF; strip-on-commit is ON (`LlmStripPolicy.Default` = OpenRouter or OpenCode Go), because a multi-upstream gateway carries the same cross-turn replay risk as OpenRouter.
   - Failures keep the existing rules: 429/5xx retry once; 401/402/403 are non-retryable and fall back. Key intake classifies 401 as an invalid key, 402/403 as a plan/model/allowance problem, 429 as limited. OpenCode Go provides no STT, TTS, or native web search; its key counts toward none of those and not toward setup cloud-key logic. The model picker is fed by `agent/OpenCodeGoModels.kt` (`GET https://opencode.ai/inference/go/v1/models`, tolerant filter, pinned 14-model fallback). The settings card notes the coding-agent/usage-window scope.
2. **Chirp 3: HD is a new `chirp` TTS source over Cloud Text-to-Speech REST** (`POST https://texttospeech.googleapis.com/v1/text:synthesize`, `voice/online/CloudTtsChirpBackend.kt`), one unary request per clause (`LINEAR16`, 24 kHz WAV decoded via `WavCodec`, header rate authoritative, resampled on mismatch). The backend reports streaming capability and delivers each clause as a single chunk, so clause N+1 is synthesized while clause N plays; the first-chunk deadline (3.5 s), retry/reconnect and local-fallback bounds (INV-401..403) apply unchanged. `voiceIdentity = "chirp|texttospeech|<fullVoiceName>|linear16|24000"`; `PHRASE_FORMAT` is unchanged (INV-404).
   - **No new key.** Chirp authenticates with the existing Google (Gemini) API key (`x-goog-api-key`, `KEY_GOOGLE_API_KEY`); no new key slot or backup entry. Assumption: the key works when the Cloud Text-to-Speech API is enabled for that key's Google Cloud project — the settings hint says so, and a rejected key makes clauses fail into the usual router fallback. A 403 `SERVICE_DISABLED` maps to a clear, redacted message.
   - `CHIRP_LANGUAGES = ru, en, es, pl, ro, uk, ar, de, tr, nl` (Arabic locale `ar-XA`); KK and UZ have no Chirp 3: HD voices and fall back through the existing `TtsSourcePolicy` rule. Voices reuse the shared Gemini star names; the single model is `chirp3-hd` (quality, unary on the wire).
   - **Rejected.** gRPC `StreamingSynthesize` (OAuth/service-account secret on the car plus a gRPC/protobuf or hand-built HTTP/2 client, against the no-new-dependencies rule and PER-002; its stream limits also conflict with the clause/resume model). An EU relay backend between the app and Google (DPP-006: the app calls providers directly with user keys; the relay's OAuth/embedded-secret benefits do not apply). LINEAR16 streaming is refuted (streaming takes PCM); Gemini 3.8 through Cloud Text-to-Speech is refuted (Gemini API is the only API-key route).
3. **Gemini TTS defaults to Flash-Lite.** The `gemini` source default model is `gemini-3.8-flash-lite-tts`; a stored user choice is never overwritten. Model labels in Settings name each model and tier. Gemini 3.8 models need `v1beta`; streamed audio is headerless `audio/l16` 24 kHz 16-bit mono, unary audio is WAV; the models are not on Cloud Text-to-Speech.
4. **TTFA is measured on-device.** `TtsRouter` logs one Info line per reply under the `TtsRouter` tag (`ttfa source=<id> identity=<voiceIdentity> first_chunk_ms=<T3-T0> reply_ttfa_ms=<T4-T0>`; T0 = first clause enqueued, T3 = first chunk of the currently active clause, T4 = first audio written). `TtsLatencyStats` (`voice/online/TtsLatencyStats.kt`) keeps the last 50 replies per identity (max 64 identities); `DiagnosticDumpWriter` prints count/p50/p90. A phrase-cache-hit first active chunk is logged but excluded from the percentiles, so percentiles compare live provider latency; prefetched next-clause chunks do not count as T3 until their clause becomes active (then they are adopted with their real arrival time). Offline fallback is not counted. The identity carries no key material.

## Consequences

- OpenCode Go models that need the responses/messages/generateContent wires are unreachable until a future change adds those wires; the picker exposes only chat-completions-eligible models.
- Chirp exposes only the first clause's synthesis latency; whether REST prefetch keeps up is a D4 measurement question, not an assumption.
- Free-tier Google keys let Google use spoken input and allow human review, while billing-enabled keys do not; the Settings hint and README state this.

## Compliance

INV-401..404 hold for Chirp; AV-08 prefix stability is untouched (the header changes with the conversation, exactly where the prefix restarts); requests for OpenRouter, Google and custom slots stay byte-identical except the documented OpenRouter detached-run body `session_id`; no keys or header maps in logs or diagnostics; no new dependencies; `targetSdk` stays 29.
