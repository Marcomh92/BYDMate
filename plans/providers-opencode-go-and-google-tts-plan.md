# New providers: OpenCode Go (LLM), Chirp 3: HD (TTS), Gemini 3.8 Flash-Lite TTS default

Status: PLANNED (rev 2, owner decisions applied). Base: `main` @ `c20b2aae`. Date: 2026-12-20.
Binding context:
- `docs/features/ASSISTANT.md`, `docs/features/TTS.md`;
- ADR-010, ADR-011, ADR-012, ADR-013, ADR-016 (AV-01..AV-15);
- `docs/PATTERNS.md`, `docs/TESTING.md`.

This plan wins where it differs from them, and Phase D records each such change in the docs.

**Implementable offline.** Phases A–E need no API key and make no live call. Every external fact is pinned below from research done 2026-12-20. Phase F, live verification, is optional and runs last.

## 0. Summary

| Request | State today | What this plan does |
|---|---|---|
| OpenCode Go LLM provider | Not present. | Adds a fourth fixed LLM connection slot, `opencode_go`. It uses OpenAI chat-completions and sends a stable `x-opencode-session` header and an app User-Agent. |
| Gemini 3.8 Flash TTS / Flash-Lite TTS | Shipped as the two models of the `gemini` TTS source. They stream over Google-direct `:streamGenerateContent?alt=sse` (headerless L16 24 kHz mono) with an OpenRouter unary fallback (`voice/online/GoogleAiStudioTtsBackend.kt`, `OnlineProviderCatalog.kt:51-52`). The default is Flash. | **Default becomes Flash-Lite** (owner decision). Model labels name each model. The model, voice and current language show together in Settings. Adds TTFA measurement. |
| Chirp 3: HD | Not present. | Adds a new `chirp` TTS source over Cloud Text-to-Speech REST `text:synthesize`, **authenticated with the existing Google (Gemini) API key**. One request per clause, prefetched one clause ahead. No gRPC, no new key. |

## 1. Owner decisions (2026-12-20)
1. **OpenCode Go scope risk is accepted.** OpenCode says Go "is designed for OpenCode and other coding agents" and that "Traffic is monitored for abuse". Build it anyway:
   - the settings card carries a one-line note that Go is intended for coding agents, has 5-hour and weekly usage windows, and that OpenCode may limit other use;
   - it is never the default primary slot.
2. **Chirp uses the same Google API key as Gemini.** That key is `SettingsRepository.KEY_GOOGLE_API_KEY`, entered under the Google connection. There is no new key slot, key field or backup entry. Assume Cloud Text-to-Speech accepts that key through `x-goog-api-key` when the Text-to-Speech API is enabled for the key's project. The hint text says so. A rejected key makes clauses fail and the router falls back as usual (D2). Phase F checks the assumption.
3. **Gemini TTS defaults to Flash-Lite** (`gemini-3.8-flash-lite-tts`). The owner selects:
   - the source (Gemini or Chirp, plus the existing ones);
   - the Gemini model (Flash-Lite or Flash);
   - the voice.

   Language stays the existing assistant language (`voice_language`). No new language setting: the online TTS card shows the current language with a link to change it (D3).

## 2. Pinned facts (from research; Phase F re-checks the ones marked F)

**OpenCode Go**
- Base for this slot: `https://opencode.ai/inference/go/openai/v1`. Chat endpoint: `{base}/chat/completions`, with `Authorization: Bearer <key>`.
- Go text requests require the `x-opencode-session` header. The docs' only example value is `ses_...`. Send `ses_` + the hex of the session UUID, without hyphens (F).
- OpenCode asks clients for their own User-Agent, not a library default. OkHttp's default is `okhttp/x`.
- Model list: `GET https://opencode.ai/inference/go/v1/models` returns `{ "data": [ ... ] }`. The per-model fields seen are `id`, `type` (`chat` | `decision` | `embedding`), `capabilities` (tools), `api` (per-family base URLs), `recommended_api` (`chat-completions` | `responses` | `messages` | `interactions` | ...), and `go` (`training`, `zdr`, `limited_regions`, `monthly_usage`). The exact nesting is unverified (F), so the parser is tolerant (A3).
- Chat-completions-native Go models with tools, no training, and not region-limited. This is the pinned fallback list:
  `glm-5.3`, `glm-5.3-flash`, `glm-5.3-fast`, `glm-5.4`, `kimi-k3`, `kimi-k3.1-pro`, `kimi-k3.1-pro-fast`, `mimo-v2.6-flash`, `mimo-v2.6-pro`, `minimax-m3.1-flash`, `minimax-m4`, `hy4`, `hy4-flash`, `step-5`.
  - Excluded: `deepseek-*` and `longcat-2.5` (they need "Global" regions); free and contributor models (403 outside OpenCode, or they train on data); and responses-, messages- or interactions-native models (`muse-ember-1.1`, `gpt-*-luna`, `grok-4.7`, `claude-haiku-5-5`, `qwen*`, `minimax-m3`, `gemini-4-argon`).
- **Default model: `glm-5.3-flash`.** It is chat-native with tools, a flash tier, and has a 60 USD/month Go cap. The user can change it in the picker (F: measure).
- Errors: `401` key; `402` balance; `403` model access, plan or policy; `410` deprecated; `429` rate or usage limit (passes `Retry-After`); `5xx` provider. Error bodies on the chat route are undocumented.
- Prompt cache: keyed by the session header. No `cache_control` is documented for the chat route, so none is sent.
- `reasoning_effort` acceptance on the chat route is undocumented, so it is **not sent** (F).

**Gemini 3.8 TTS**
- `gemini-3.8-flash-tts` and `gemini-3.8-flash-lite-tts` need `v1beta`. Streamed audio is `audio/l16`, headerless, 24 kHz, 16-bit, mono. Unary audio is WAV. The current backend already matches all of this, so there is no transport change.
- The models are not on Cloud Text-to-Speech, and are OAuth-only on Vertex / Agent Platform. The Gemini API is the only API-key route.
- Free-tier keys let Google use the input and allow human review. Billing-enabled keys do not.

**Chirp 3: HD**
- REST: `POST https://texttospeech.googleapis.com/v1/text:synthesize` (global host). Body:
  - `input.text`;
  - `voice.languageCode` and `voice.name`;
  - `audioConfig.audioEncoding = "LINEAR16"` and `sampleRateHertz = 24000`.
  - The response is `{ "audioContent": "<base64 WAV>" }`, a RIFF header plus PCM.
- Streaming (`StreamingSynthesize`) is gRPC and OAuth only. It is not used.
- Voices are named `<locale>-Chirp3-HD-<Star>` and use the same 30 star names as the Gemini voices.
- Cloud TTS locales per app language:
  - RU `ru-RU`, EN `en-US`, ES `es-ES`, PL `pl-PL`, RO `ro-RO`, UK `uk-UA`, AR `ar-XA`, DE `de-DE`, TR `tr-TR`, NL `nl-NL`;
  - KK and UZ have no Chirp 3: HD (F).
- Errors come in the Google envelope `{ "error": { "code", "message", "status", "details" } }`. A disabled API returns 403 with reason `SERVICE_DISABLED` in `details`.

## 3. Design

### D1: OpenCode Go connection slot
- **Slot.** `LlmConnectionResolver.ID_OPENCODE_GO = "opencode_go"`, label "OpenCode Go".
  - `OPENCODE_GO_BASE_URL` and `DEFAULT_OPENCODE_GO_MODEL = "glm-5.3-flash"`.
  - Settings keys `KEY_OPENCODE_GO_API_KEY = "opencode_go_api_key"` and `KEY_OPENCODE_GO_MODEL = "opencode_go_model"`.
  - The slot is configured when the key is non-blank. The model falls back to the default, the same way the Google slot does.
  - `configured()` order: OpenRouter, Google, OpenCode Go, custom. The primary default stays OpenRouter.
  - Not the custom slot, because that slot cannot carry a per-conversation header, its own model list, or its own strip default.
- **Wire.** Only the existing chat-completions wire (`OpenRouterClient.chatStreamRaw` / `chatRaw`). Responses-, messages- and generateContent-native Go models are a documented gap. A future change adds a wire for them and does not rely on OpenCode's undocumented translation.
- **Headers.** One pure function decides them: `LlmRequestHeaders.forConnection(conn, sessionId): Map<String, String>`, a new file `agent/LlmRequestHeaders.kt`.
  - For `opencode_go` it returns:
    - `x-opencode-session: ses_<sessionId with '-' removed>`, capped at 256 characters;
    - `User-Agent: BYDMate/<BuildConfig.VERSION_NAME> (Android; voice-assistant)`.
  - For every other slot it returns an empty map, so their requests stay byte-identical.
  - When `sessionId` is null it generates a fresh UUID.
  - `OpenRouterClient.buildRequest` applies the map with `Request.Builder.header(...)` (replace), so OkHttp's default UA is overridden.
- **Session-id semantics (ADR-011 / AV-08).**
  - **Assistant turns** use `conversation.id`, a UUID from `ConversationStore`. A new conversation (idle expiry, model-facing settings change, compaction) gets a new id. That is exactly where the cacheable prefix restarts, so OpenCode's routing and cache key follow the prefix.
  - **Detached automation turns** (`TurnRunner.runDetached`, today `sessionId = null`) get one fresh UUID per run, stable across its up to 8 rounds.
    - Side effect: OpenRouter detached runs now carry body `session_id`, which only adds sticky routing within the run. Accepted; document it.
  - **One-shot calls** (connection check, key-intake probe) get a fresh id per call.
  - The body field `session_id` stays OpenRouter-only and is never sent to OpenCode Go.
- **Extras (`LlmWire.providerExtras`).** An `opencode_go` branch sends only `stream_options.include_usage = true` when streaming.
  - No `reasoning_effort`. The settings card says the reasoning setting does not apply to this slot.
  - The existing HTTP 400 rungs stay as the safety net.
- **Prompt cache.** `cachesStaticPrefix` stays OFF for `opencode_go`.
- **Strip-on-commit.** ON for `opencode_go`, like OpenRouter. It is a multi-upstream gateway, so cross-turn replay of `reasoning_content` into another model family is the risk. `LlmStripPolicy.Default` = OpenRouter or OpenCode Go. Google and custom are unchanged.
- **Failures.** Existing rules: 429 and 5xx retry once inside the retry window. 401/402/403 are not retryable and go to the configured fallback slot inside the fallback window. Key intake classifies OpenCode 4xx:
  - 401: invalid key;
  - 402/403: plan, model or allowance problem;
  - 429: limited.
- **No speech services.** OpenCode Go provides no STT and no TTS, so `LanguageNeeds`, the `AndroidSetupPresetRuntime` cloud-key logic and STT availability do not count its key. Native web search stays OpenRouter-only.

### D2: Chirp 3: HD source over REST with the Google key
- **Backend.** `voice/online/CloudTtsChirpBackend.kt`.
  - `id = OnlineProviderCatalog.CHIRP = "chirp"`.
  - Auth: `x-goog-api-key` from `connections.get(LlmConnectionResolver.ID_GOOGLE)?.apiKey`, the same lookup `GoogleAiStudioTtsBackend` uses. `configured()` returns true when that connection exists.
  - Host constant `https://texttospeech.googleapis.com/v1`.
  - Request per §2. The WAV is decoded with `WavCodec.decodeWav`, and the header's rate is authoritative. If the rate is not 24000, resample with `PcmResampler` and log once.
  - Error messages are bounded and redacted, as in `GoogleAiStudioTtsBackend.httpError`. A 403 whose body contains `SERVICE_DISABLED` becomes "Chirp TTS: Cloud Text-to-Speech API is not enabled for this Google key's project".
  - Uses `forUnary()` and `callWithCancelWatcher`. `prewarm()` uses `HttpPrewarm`.
- **Prefetch without router changes.** The router prefetches one clause ahead only for backends that report `streamCapabilities()`; the unary `playWholeClause` path is sequential (`TtsRouter.kt:510-562`). Chirp therefore:
  - reports `StreamCapabilities(24000, wordAlignment = false)`;
  - delivers each clause as **one** chunk from `synthesizeStream(request, sink)`;
  - also implements `synthesize` for the unary paths (preview, legacy).
  - Clause N+1 is then synthesized while clause N plays. The first-chunk deadline (3.5 s, INV-401) and the retry, reconnect and local-fallback rules (INV-402/403) apply unchanged.
- **Why not gRPC.** It needs OAuth (a service-account secret on the car) plus gRPC/protobuf or a hand-built HTTP/2 client, against ADR-016's "no new dependencies" and PER-002. Its stream limits (60 s, 5 s input gap, 10 KB) also conflict with the clause/resume model. With 20–40-character clauses and prefetch, only the first clause's synthesis is exposed, and D4 measures it.
- **Catalog.** `OnlineProviderCatalog` gets `CHIRP`:
  - label "Chirp 3: HD";
  - one model `SpeechModelOption("chirp3-hd", QUALITY, streaming = false, 24000)`. The flag is presentational and honest about the wire;
  - `keyPrefs = [KEY_GOOGLE_API_KEY]`, `selectableVoices = true`;
  - `languages = CHIRP_LANGUAGES = {ru, en, es, pl, ro, uk, ar, de, tr, nl}`;
  - `streaming = false`.
  - A new `tts_source` is correct here. ADR-010's rule covers transports of Gemini, and Chirp is a different model family and API.
- **Voices.** `OnlineVoiceCatalog` gets a `chirp` source with the Gemini star-name lists: male Charon first, female Kore first. `labelRes` is null and `languages = CHIRP_LANGUAGES`. Extract the shared name lists once.
  - The pref stores the star name. The backend builds `<locale>-Chirp3-HD-<Star>` with its own locale map (§2; Arabic is `ar-XA`, unlike Gemini's `ar`).
- **Phrase identity.** `voiceIdentity = "chirp|texttospeech|<fullVoiceName>|linear16|24000"`. `PHRASE_FORMAT` does not change (INV-404 already separates transports).
- **Text.** Plain `input.text`, no SSML or markup. Normalization stays the segmenter's job for all sources.
- **Language fallback.** For KK and UZ, `supportsLanguage` is false, so the existing `TtsSourcePolicy.effectiveTtsSource` falls back like any other unsupported provider. No new rule.

### D3: Gemini default and the selection UX
- **Default.** `OnlineProviderCatalog` `gemini.defaultModel = GEMINI_FAST_MODEL` (`gemini-3.8-flash-lite-tts`).
  - `GoogleAiStudioTtsBackend.MODEL` follows the catalog default instead of hardcoding the quality model.
  - Every other place that assumes Flash is the default follows: KDoc, `DiagnosticDumpWriter` defaults, `GeminiTtsBackend`, `OpenRouterTtsBackend` model mapping. Find them with a grep for `GEMINI_QUALITY_MODEL`.
  - A stored choice is never overwritten (`resolveModel`). Users without one move to Flash-Lite.
- **Model labels.** `OnlineTtsModelCard` (`SettingsAssistantSubpages.kt:610`) labels each option with the model's name plus its tier: "Gemini 3.8 Flash-Lite TTS · fast" and "Gemini 3.8 Flash TTS · quality". Order: default first. RU+EN strings.
  - Single-model providers (Chirp) keep self-skipping the card.
- **Selection in one place.** In the online voice part of the TTS subpage (`SettingsAssistantSubpages.kt:314-403`), when the selected source is online:
  - the source picker exists in `VoiceChooser`, which gains the Chirp option, enabled when `googleKeySet`;
  - the model card exists;
  - the voice picker exists. `voices(source, gender, language)` already filters by language, and Chirp joins it;
  - **new:** a read-only row "Language: <current assistant language>" with a button that opens the existing language subpage (the same `SettingsDestination` the language picker at `SettingsAssistantSubpages.kt:78-99` lives under). No new preference.
- **Hints (RU+EN).** Two hints in the Gemini/Chirp area:
  - "Chirp 3: HD uses your Google key; enable the Cloud Text-to-Speech API for that key's Google Cloud project";
  - "Free-tier Google keys let Google use spoken text to improve its products; use a key with billing enabled."

### D4: TTFA measurement on the device
- Extend the router's existing per-clause `first_chunk_ms` with a per-reply measure in `OnlineSpeechQueue`:
  - T0 is the first clause enqueued;
  - T3 is the first chunk received;
  - T4 is the first audio written, the existing `notifySpeechStart`.
- One Info line per reply under the allowlisted `TtsRouter` tag:
  `ttfa source=<id> identity=<voiceIdentity> first_chunk_ms=<T3-T0> reply_ttfa_ms=<T4-T0>`.
  `voiceIdentity` carries no key material.
- `voice/online/TtsLatencyStats.kt` (new, app-scoped singleton) keeps the last 50 replies. `DiagnosticDumpWriter` prints count, p50 and p90 of both values per identity. This is how Flash-Lite, Flash and Chirp are compared on the car.

### D5: Advice from the supplied TTS notes, checked against this app

| Advice | Decision |
|---|---|
| EU relay backend between the app and GCP | **Rejected.** The app calls providers directly with user-entered keys (DPP-006). The relay's benefits (OAuth, embedded secrets) do not apply. |
| gRPC `StreamingSynthesize` for Chirp | **Not used.** See D2. |
| LINEAR16 for Chirp streaming | **Refuted.** Streaming takes `PCM`. REST LINEAR16 with a WAV header is what we use, and we parse it. |
| A WAV header may arrive on Gemini chunk 1 | **Refuted for streaming** (headerless `audio/l16`). Unary is WAV. Both are already handled. |
| Gemini 3.8 through Cloud TTS | **Refuted.** The Gemini API is the only API-key route. |
| Warm connections; refresh OAuth off the hot path | Already done (`HttpPrewarm`). There is no OAuth. Chirp gets `prewarm()`. |
| Raw PCM end to end | Already the design (float PCM into `AudioTrack`). |
| 2-byte alignment across chunks | Already handled (`Pcm16StreamDecoder`). Chirp delivers whole clauses. |
| 100–250 ms jitter buffer | 300 ms preroll exists (ADR-012). Do not tune without D4 data. |
| Clause coalescing; never raw tokens | Already the design (`SpeechSegmenter` 20–40-character clauses; final reply only, AV-14). Dutch abbreviation, decimal and date edge cases are a segmenter concern outside this plan. |
| Immediate upstream cancellation | Already the design (`callWithCancelWatcher`, INV-403). Chirp uses the same. |
| Log T0–T4 per utterance | Adopted, adapted to the device (D4). |

## Ground rules
- **Delegation.** Production code goes to `code-implementer`, tests to `test-creator`, reviews to `code-reviewer`. Each prompt points to this file plus the unit id(s). Parallel units own disjoint files, as listed per unit.
- **Project rules.**
  - No new dependencies. targetSdk stays 29.
  - Never regenerate the detekt or lint baselines (ADR-003).
  - RU+EN strings for everything new (PAT-005). RU+EN-only strings carry `tools:ignore="MissingTranslation"`.
  - No Cyrillic in Kotlin, comments included (`AssistantNoCyrillicTest` scope).
  - Plain `android.util.Log`; new tags go into the `LogRecorder` allowlist.
  - Settings rows use `SettingRows.kt`. New card builders go in new files (PAT-009 `TooManyFunctions`).
  - Colours come only from `BydTheme.colors`.
  - GitNexus is disabled.
- **Secrets.** Keys never appear in logs, traces, diagnostics or fixtures beyond obvious fakes. Header maps are never logged. The session id may be logged.
- **No live calls in Phases A–E.** Every network test uses MockWebServer with timed waits (TESTING.md).
- **No commit** until the owner asks.

## Phase A: OpenCode Go
- **A1 Headers and session plumbing.** Files: `agent/LlmRequestHeaders.kt` (new), `data/remote/OpenRouterClient.kt`, `assistant/llm/OpenAiCompatLlmClient.kt`, `assistant/llm/LlmRequest.kt` (KDoc), `assistant/core/TurnRunner.kt` (`runDetached` only), `agent/LlmConnectionCheck.kt`.
  - `LlmRequestHeaders.forConnection` as in D1.
  - `RawChatRequest` gains `headers: Map<String, String> = emptyMap()`, and `chatRaw` gains the same parameter. `buildRequest` applies it with `.header()` after the existing headers.
  - `OpenAiCompatLlmClient.performAttempt` passes `forConnection(conn, request.sessionId)`. Body `session_id` stays OpenRouter-only.
  - `TurnRunner.runDetached` passes a per-run UUID.
  - `LlmConnectionCheck.probe` passes `forConnection(conn, null)`.
  - Acceptance: OpenRouter, Google and custom requests are byte-identical to before, headers and body alike. The only exception is OpenRouter detached runs, which now carry `session_id`.
- **A2 Slot, resolver, wire, strip policy.** Files:
  - `agent/LlmConnections.kt`, `data/repository/SettingsRepository.kt` (two keys);
  - `assistant/llm/LlmWire.kt` (`providerExtras` branch), `assistant/llm/LlmStripPolicy.kt` (Default = OpenRouter or OpenCode Go, KDoc);
  - `assistant/core/AssistantSettings.kt` (roomString getters, if the other slots have them there);
  - `data/backup/BackupParts.kt` (API key in `KEYS_SETTINGS_KEYS`, plaintext like the others);
  - `diagnostics/LogRecorder.kt` (new tags).
- **A3 Model list.** Files: `agent/OpenCodeGoModels.kt` (new).
  - `suspend fun fetch(apiKey: String?): List<String>` with `GET https://opencode.ai/inference/go/v1/models` on the shared OkHttp client, sending the D1 User-Agent and the bearer key if present.
  - Tolerant parse. Keep an entry when all of these hold:
    - `type` is absent or `"chat"`;
    - tools are supported, given as `capabilities.tools == true` **or** `capabilities.tools.supported == true`;
    - it is chat-native: `recommended_api == "chat-completions"` **or** the `api` object has a `chat-completions` key;
    - it does not train on data: `go.training` is not true;
    - it is not region-limited: `go.limited_regions` is empty or absent;
    - its id does not end with `-free` or contain `contributor`.
  - Sort with the default first, then alphabetically. If the fetch fails or the result is empty, return `PINNED_MODELS` (the §2 list).
- **A4 Settings UI and ViewModel.** Files: `ui/settings/SettingsViewModel.kt`, `ui/settings/SettingsAssistantConnection.kt`, `ui/settings/OpenCodeGoConnectionCard.kt` (new), `ui/settings/SettingsAssistant.kt`, `ui/settings/SettingsAppVoice.kt`, `ui/settings/SettingsSearchIndex.kt`, strings in `values/` and `values-en/`.
  - Follow the Google card pattern: `ConnectionPanel.OPENCODE_GO_KEY`, key panel, model picker fed by A3, Test, delete key, select as primary or fallback.
  - Add the id to every per-id `when` the code has. Known sites: `SettingsViewModel` `:436-456`, `:901-921`, `:1343-1397`, `:1463-1474`; `SettingsAssistant.kt` `:112`, `:360`, `:447-462`; `SettingsAppVoice.kt` `:74-102`, `:159`. A grep for `ID_CUSTOM` finds the rest.
  - The card shows the D1 notes: the coding-agent and usage-window note, and "reasoning setting does not apply".
- **A5 Key intake and setup wizard.** Files:
  - `keypage/KeyModels.kt` (`KeySlot.OPENCODE_GO`);
  - `keypage/KeyIntake.kt` (`submit` → `submitLlm`, `prepareCandidate` branch, `classifyOpenCodeGo4xx`);
  - `keypage/KeyPageHtml.kt` / `KeyFormValidator.kt` (only if they list slots);
  - `ui/setup/AssistantSetupModels.kt`, `AssistantSetupScreen.kt`, `AssistantSetupViewModel.kt` (a fourth connection choice, key-page URL, question string);
  - strings.
- **A-T Tests (test-creator, after A1–A5).**
  - `LlmRequestHeadersTest`: OpenCode gets both headers with the `ses_` format; other slots get an empty map; null gives a fresh id; the 256 cap applies.
  - `OpenRouterClientChatRawTest`: MockWebServer asserts the headers, a single UA that replaces okhttp's, and no body `session_id` for OpenCode.
  - `OpenAiCompatLlmClientTest`: the header is derived from `conversation.id`; it is the same across rounds and retries in a turn; it changes across conversations; a detached run is stable across its rounds; fallback to OpenRouter sends body `session_id`.
  - `LlmWire` and `LlmStripPolicy` tests: extras and the strip default.
  - Resolver, migration and check tests extended for the fourth id.
  - `OpenCodeGoModelsTest`: both tool shapes, both chat-native signals, exclusions, sorting, the pinned fallback on HTTP error and on an empty result.
  - `KeyIntakeTest`, `IntegrationKeySlotsTest`, `SettingsViewModelConnectionsTest`, `AssistantSetupViewModelTest`, and the `BackupParts` key test.

## Phase B: Chirp 3: HD
- **B1 Backend.** Files: `voice/online/CloudTtsChirpBackend.kt` (new), per D2.
- **B2 Catalog, voices, DI.** Files: `voice/online/OnlineProviderCatalog.kt`, `voice/online/OnlineVoiceCatalog.kt`, `di/VoiceModule.kt` (`buildOnlineBackends`, `onlineVoiceFor`, `modelFor`), `diagnostics/LogRecorder.kt` (`CloudTtsChirp:*`), `ui/settings/LanguageNeeds.kt` (if Chirp must count under the Google key flag).
  - B2 includes the D3 default switch in `OnlineProviderCatalog.kt`, because it owns that file. That covers the `GoogleAiStudioTtsBackend.MODEL` follow-up and the `GEMINI_QUALITY_MODEL`-as-default sweep in main code.
  - B2 shares `LogRecorder.kt` with A2, so sequence A2 → B2.
- **B3 Settings and setup.** Files:
  - `ui/setup/VoiceChooser.kt` (Chirp option gated on `googleKeySet`, preview, listen, voice picker), `ui/setup/AssistantSetupScreen.kt` (if it passes flags);
  - `ui/settings/SettingsAssistantSubpages.kt` (model labels, the language row and link, hints; D3), `ui/settings/SettingsAssistant.kt` (source tile, near `:488`);
  - `ui/settings/SettingsViewModel.kt` (preview and listen guards for Chirp, mirroring ElevenLabs `:1992-2035` but gated on the Google key);
  - `ui/settings/SettingsSearchIndex.kt` (Chirp keyword);
  - strings.
  - B3 shares `SettingsViewModel.kt`, `SettingsAssistant.kt` and `SettingsSearchIndex.kt` with A4, so sequence A4 → B3.
- **B-T Tests.**
  - `CloudTtsChirpBackendTest` (MockWebServer):
    - request shape: `x-goog-api-key` from the Google connection, the voice name per locale including `ar-XA`, LINEAR16/24000, the global host;
    - WAV decode; a rate mismatch is resampled;
    - `SERVICE_DISABLED` gives a clear redacted message; cancel stops the call;
    - one chunk per clause; `configured()` follows the Google key; `voiceIdentity` changes with language and voice.
  - Catalog and voice-catalog tests: Chirp languages, defaults, the shared names, and the Gemini default = Flash-Lite with a stored Flash choice kept.
  - `TtsRouter` test: a single-chunk streaming backend gets clause N+1 synthesized before clause N's playback finishes.
  - `TtsSourcePolicyTest`: KK and UZ fall back from Chirp.
  - Plus `VoiceSourcesTest`, `LanguageNeedsOnlineKeysTest`, `DiagnosticDumpWriterTtsSectionTest`, `SettingsSearchIndexTest`, and Gemini backend tests touched by the default change.

## Phase C: TTFA measurement
- **C1.** Files: `voice/online/TtsRouter.kt` (`OnlineSpeechQueue` timestamps and log line), `voice/online/TtsLatencyStats.kt` (new), `di/VoiceModule.kt` (provide; sequence after B2), `ui/settings/DiagnosticDumpWriter.kt` (section).
- **C-T.** `TtsLatencyStats` percentiles and ring bound. The router records exactly one entry per reply on the streamed and unary paths. The diagnostic dump has no key material.

## Phase D: docs
- **New ADR-017** "OpenCode Go connection slot and Chirp 3: HD TTS source":
  - D1;
  - D2, with gRPC and the relay rejected, and the Chirp-uses-Google-key assumption;
  - D3 default; D4.
- **`docs/features/ASSISTANT.md`:**
  - the fourth slot;
  - header and session-id semantics (conversation id, detached per-run id, one-shot fresh id, `ses_` format);
  - strip ON; no cache breakpoint; no `reasoning_effort`;
  - the chat-completions-only gap;
  - OpenRouter detached runs now carry `session_id`.
- **`docs/features/TTS.md`:**
  - the `chirp` row: REST per clause, a single-chunk stream for prefetch, the Google key, `CHIRP_LANGUAGES`;
  - Gemini default = Flash-Lite;
  - Gemini 3.8 facts (streamed `audio/l16` headerless, unary WAV, not on Cloud TTS);
  - the TTFA log and diagnostics.
- **`docs/ARCHITECTURE.md`:** the `voice/` row lists Chirp; the `assistant/` row mentions the OpenCode Go slot.
- **ADR-011:** amend the stale `agent/AgentOrchestrator.kt` path (the v2 session lives in `assistant/core/ConversationStore.kt`). **ADR-012** §4: add Chirp REST to the transports.
- **`README.md` / `README.en.md`:** provider rows. "Data & Network" adds `opencode.ai` and `texttospeech.googleapis.com`, plus the Gemini free-tier data-use note. `CHANGELOG.md` entry.
- **`docs/TESTING.md`:** the new suites. Note the Windows loopback baseline class (BUG-004) if the MockWebServer suites hit it.

## Phase E: verification and acceptance (offline)
- **Gates.** `./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt`.
  - Only the documented Windows baseline failures (BUG-004) and the known BUG-020 flake are allowed.
  - Frozen baselines stay green. Debug and release builds.
- **Review.** One `code-reviewer` pass over the whole diff against this plan, with explicit checks:
  - byte-identical requests for the existing slots;
  - no key in any log or diagnostic;
  - AV-08 prefix stability is untouched;
  - INV-401..404 hold for Chirp;
  - the stored Gemini model choice is kept.

## Phase F (optional, last): live verification with owner keys
Keys come only through environment variables (`OPENCODE_GO_API_KEY`, `GEMINI_API_KEY`), are never written to disk, and are never committed. Record the results in `plans/providers-live-results.md`. The table says which small follow-up each outcome triggers.

| Check | Confirms | If it differs |
|---|---|---|
| F1 `GET /inference/go/v1/models` | A3 field paths, the pinned list | Adjust the parser and `PINNED_MODELS` |
| F2 Streaming chat on `glm-5.3-flash`, `minimax-m3.1-flash`, `mimo-v2.6-flash`, `hy4-flash` with one Dutch tool round-trip (20× each) | SSE shape compatible with `chatStreamRaw`, time to first token, the default model | Change `DEFAULT_OPENCODE_GO_MODEL` |
| F3 The same session twice | Cache reads reported | Note in ASSISTANT.md |
| F4 `reasoning_effort` "low" / "minimal" on the default | Acceptance | If accepted and faster, add it to the extras branch |
| F5 No header, a plain UUID, `ses_<hex>` | Header requirement and format | Adjust the `LlmRequestHeaders` format |
| F6 Error bodies (bad key, model outside the plan) | Key-intake classification | Adjust `classifyOpenCodeGo4xx` |
| F7 `GET texttospeech.googleapis.com/v1/voices?languageCode=nl-NL` with the Gemini key | **Decision 2 assumption** | If rejected: hide Chirp (catalog flag) and ask the owner about OAuth |
| F8 Chirp voices for each app locale | `CHIRP_LANGUAGES` | Adjust the set |
| F9 `eu-texttospeech.googleapis.com` serves Chirp 3: HD | EU host | Optionally switch the host constant |
| F10 Gemini 3.8 streaming with `speechConfig.languageCode` | The body stays valid | Drop the field and re-listen to Dutch |
| F11 Car: assistant on OpenCode Go with OpenRouter as fallback; a Chirp `nl-NL` reply; a 4G drop and barge-in during Chirp; the TTFA p50/p90 dump for Flash-Lite, Flash and Chirp | End-to-end behaviour | Pick the voice; tune only with data |

Optional, owner-approved: a diagnostic G3 subset on the OpenCode Go default model. It is not acceptance; acceptance stays on the OpenRouter route list (ADR-016).

## Order
1. In parallel: A1; A2 → B2 → C1 (shared `LogRecorder.kt` and `di/VoiceModule.kt`); A3; B1.
2. A4 → A5 → B3 (shared settings, keypage and setup files).
3. A-T, B-T and C-T (test-creator; parallel by file).
4. Phase D docs, then Phase E gates and review.
5. Phase F only if the owner provides keys and asks for it.
