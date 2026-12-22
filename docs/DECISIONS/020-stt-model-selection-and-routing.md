---
description: Why speech recognition resolves through one pure resolver and per-language model/provider catalogs, with Dutch as a first-class offline language and an explicit model never silently falling back to cloud.
keywords: [stt, asr, resolver, parakeet, whisper, routing]
status: Accepted
related: [010-dutch-assistant-language.md, 005-sherpa-pinned-aar.md, ../features/ASSISTANT.md, ../PERFORMANCE.md, ../ARCHITECTURE.md]
---
# ADR-020 STT model selection and routing

Status: Accepted

## Context

Offline recognition was hard-wired per language: GigaAM for RU/EN, Canary for Spanish, and a Dutch-only "Download Whisper" card whose Whisper-tiny model reaches ~49–51% Dutch WER — untenable as the Dutch recognizer. The listening turn also ended on a hard-coded 800 ms of trailing silence, the dominant perceived delay, with no live transcription while speaking.

## Decision

1. **One pure resolver owns routing** (`voice/SttRoute.kt`): `SttRouteResolver` maps a per-language `SttSelection` to a `SttRoute` (Offline / Cloud / Unavailable). A valid explicit offline model is honored offline even when unready and never silently falls back to cloud; an invalid explicit model behaves like Auto. Auto uses the ready offline baseline only: ready baseline → Offline, otherwise cloud (explicit source if ready, else OpenRouter then Google), otherwise `Unavailable(NO_CLOUD_KEY)` — Auto never dead-ends on an unready local engine. Setup and language-needs use `SttRouteResolver.offlineTarget(language, selection, isReady)` instead of the runtime route, so offline-first setup still offers the missing local target download even though runtime Auto may use cloud. The cloud route exposes the ready local baseline as its fallback only when local fallback is enabled, ready and language-supported. Local fallback is retained intentionally as an accepted deviation (a review flagged it as unrequested scope): local fallback is part of the approved STT-selector design in this ADR and is a user-controllable toggle; removal would roll back intended functionality.
2. **Catalogs are the single source of truth.** Offline: `voice/AsrModelSpec.kt` (4 families: NeMo CTC, NeMo transducer, Canary, Whisper; Parakeet TDT 0.6B v3 int8 and Whisper large-v3-turbo int8 added; GigaAM v3 legacy, excluded from selectable candidates; `labelRes` carries the display label). Online: `voice/online/SttProviderCatalog.kt` (OpenRouter models auto/whisper-large-v3-turbo/parakeet-tdt-0.6b-v3/gpt-transcribe/gemini-3.5-transcribe/mai-transcribe-2 with FAST/QUALITY tiers; Google chat model; `SttProvider.labelRes`/`hintRes` and `SttModelOption.labelRes` carry labels and hints). `SttProviderCatalog.ALL` order is semantically the Auto provider priority (OpenRouter before Google); `voice/online/SttProviderRuntime.kt` (`OnlineSttClient` interface) replaces per-provider `when`s in `di/VoiceModule.kt`, and `voice/SttDecodePolicy.kt` builds provider config over `ALL`. Adding a model/provider is a catalog entry, not edits across the app. No new API keys or providers: key gates reuse the existing OpenRouter and Google AI Studio keys.
3. **Engines are cached per `SttEngineKey`** (Offline(spec) / Cloud(fallbackSpec)) in `voice/LanguageRoutedAsr.kt`. The readiness-independent `boundKey` cuts a live PCM flow only when the selection binding changes mid-session; a download finishing (readiness change) never cuts a session. Releases are deferred while a decode is in flight.
4. **Cloud decode policy** (`voice/SttDecodePolicy.kt`): the cloud engine decodes per utterance with a live `configured()` check per provider and falls back to the ready local model on cloud failure, preserving the original cloud failure when the fallback also fails or is blank. `LocalFallbackDecoder` caches one fallback recognizer behind readiness/load guards and a crash guard, released via the engine `onRelease` hook.
5. **Dutch is first-class** (`voice/AsrModelSpec.kt`): language baselines are RU/EN GigaAM v4, ES Canary, NL Parakeet TDT v3 when installed, then Whisper large-v3-turbo (explicit accuracy option), then the legacy Whisper tiny install, then cloud. This amends ADR-010 decision 4. The old GigaAM model card and the Dutch-only Whisper download card are removed; the wizard and language-needs follow the resolver.
6. **Preferences live in the existing `"voice"` file** (`assistant/core/AssistantSettings.kt`): `stt_offline_model_<lang>` (auto/cloud/model id, fail-closed against candidates), `stt_source`, `stt_model_<provider>`, `stt_local_fallback` (default on). None are model-facing (`MODEL_FACING_KEYS` unchanged); no Room or backup schema change, no new dependencies. `VoiceModelDownloads.deleteAsr` refuses a locked model and releases the running recognizer before deleting. The delete lock (`AssistantSettings.lockedSttSpecIds(prefs, isReady)`) covers explicit selections in every language plus every language's ready Auto baseline; an unready baseline stays unlocked because no downloaded model exists to protect. `sttBoundKeyFromPrefs` is a one-snapshot read, not a per-chunk API; the PCM-chunk path uses the generation-stamped `voice/SttBoundKeyCache.kt` (invalidated by a prefs listener).
7. **Turn endpoint is configurable**: `assistant_silence_threshold_ms` (default 800 ms, clamped 300–10000 ms) is consumed per listening session as the Silero VAD `minSilenceDuration` for local and cloud engines (`voice/GigaAmAsrEngine.kt`); `NoiseEndpointer.quietTailMs` derives from the threshold clamped to [300, 2000] ms and `VoiceController.windowResumeSilenceMs = max(1500, threshold + 200)` is captured per session.
8. **Live partials are pseudo-streaming, not true streaming.** `voice/LivePartialDecoder.kt` re-decodes an app-owned PCM buffer on a background coroutine (single-flight, first emit at ≥1 s of speech, ≥1 s cadence, 8 s buffer cap, changed non-shorter text only); the final decode never waits on a partial. Partials are gated to local CTC families only (`AsrModelSpec.partialsCapable`) and the `assistant_live_transcription` toggle (default on); `VoiceController` routes `Partial` only to the overlay hook — no timer, state, journal or utterance mutation. A true streaming `OnlineRecognizer` is deferred: no official RU+EN streaming asset exists, and a new bundled model asset would conflict with PER-003/ADR-005.

## Consequences

### Positive

- Dutch works offline with a ~7.86% WER model (Parakeet v3) instead of Whisper tiny (~49–51%); Whisper large-v3-turbo (~5.68% WER) is an optional accuracy tier; online OpenRouter whisper-large-v3-turbo is the cheap NL cloud default.
- The silence endpoint is user-tunable (slider 300–10000 ms plus manual entry), removing the hard-coded 800 ms delay for drivers who pause less.
- Routing is one pure function with one cache key — setup wizard, language-needs, settings UI and runtime cannot disagree about which model serves a language.

### Negative

- Parakeet (466 MiB archive) and Whisper large-v3-turbo (538 MiB archive) are large downloads; see PER-003 budgets.
- Pseudo-streaming partials re-decode whole buffers and stop past the 8 s cap; they do not exist for transducer/Canary/Whisper/cloud engines.

### Neutral

- ADR-010 is amended, not superseded: its Google-direct transport and voice decisions stand; only the Dutch recognizer decision changes.
- Legacy GigaAM v3 installs keep running until v4 arrives but are no longer selectable; an explicitly selected v3 survives `migrateRussianAsr`.

## Compliance

- New recognition models/providers enter through `voice/AsrModelSpec.kt` / `voice/online/SttProviderCatalog.kt` and the resolver — no per-language routing scattered in callers.
- An explicit model selection must never silently fall back to cloud; cloud access requires the Auto/Cloud choice, a configured key, or the local-fallback policy above.
- New model downloads stay arm64-only, pinned and sha-verified, never bundled in the APK (PER-003, ADR-005).
