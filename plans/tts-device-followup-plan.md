# Online TTS on-device follow-up (Gemini / Chirp 3: HD)

Status: PLANNED · base `main` @ `031ffdad` · owner: orchestrator · no live calls, no key needed (offline-implementable)

## Why

First head-unit test of `031ffdad` (owner report, 2026-12-20):

1. Voice page gives no visible way to pick the Gemini 3.8 model and voice; the model choice sits in a detached card at the
   bottom of the page, and the Gemini tile is labelled "OpenRouter key" even when the Google key is the transport in use.
2. Chirp 3: HD "does not work at all".
3. Gemini preview takes ~4 s to start (AI Studio playground: < 1 s).

## Verified causes (code trace, file:line at `031ffdad`)

- C1 Preview is one **unary** synthesis of the whole ~110-char `VoiceLanguage.previewPhrase`:
  `SettingsViewModel.listenOnlineVoice` (2031-2054) → `TtsRouter.speak` (101-118) → `speakOnline` → `synthesizeOnline`
  → `synthesizeCatching` (410-412, `backend.synthesize`, unary `generateContent`). The streamed clause pipeline
  (`startQueue` 222-230, streamed session 534-582, prefetch) is used only by agent replies. No prewarm on the
  settings path (`prewarmNetwork` only from `VoiceController.kt:549`). The 4 s is the full-clip render + cold TLS.
- C2 Gemini tile description = `R.string.setup_voice_gemini_meta` ("OpenRouter key" / "ключ OpenRouter"), also reused
  by the Seed tile (`VoiceChooser.kt:239, 318`). The transport is in fact Google whenever a Google key is stored
  (`GeminiTtsBackend.kt:24-25`); the label is wrong, not the routing.
- C3 Gemini voice list renders only when the Gemini tile is selected (`VoiceChooser.kt:256`); the model choice is
  `OnlineTtsModelCard`, looped at the page bottom (`SettingsAssistantSubpages.kt:430-436`), unrelated to the tile.
- C4 `SettingsUiState.googleApiKey` is refreshed only by `reloadConnections` (`SettingsViewModel.kt:983-988`), called
  from the connection page and the MiniMax/ElevenLabs cards. A key stored via QR/phone intake
  (`keypage/KeyIntake.kt:142-148`) leaves it blank until the ViewModel is re-created → Chirp tile disabled
  (`VoiceChooser.kt:281`), `setTtsSource(chirp)` a silent no-op (`SettingsViewModel.kt:2115`), Gemini preview gated.
- C5 Every Chirp failure becomes the generic toast "The online voice did not answer…" (`OnlineTtsFailure.kt`,
  kinds DATA_POLICY/OTHER only) and the preview is spoken by the local voice. Research (2026-12): Cloud TTS docs do
  not document API-key auth; AI Studio keys created since 2026-05-28 are restricted to the Generative Language API by
  default; Cloud TTS needs billing + the API enabled. Likely device errors: `API_KEY_SERVICE_BLOCKED`,
  `SERVICE_DISABLED`, `BILLING_DISABLED`, `ACCESS_TOKEN_TYPE_UNSUPPORTED` (status 401 or 403). The user cannot tell
  which.
- C6 Reply path: Chirp reports `StreamCapabilities`, so the router arms `TtsTimeouts.FIRST_CHUNK_MS` = 3.5 s
  (`TtsRouter.kt:872-878`) around a whole-clause REST call; a slower clause is cancelled, retried, then sent to the
  local voice.

## Decisions

- D1 Online previews use the same clause-segmented streamed pipeline as agent replies whenever the backend reports
  `streamCapabilities` (Gemini-Google streams SSE; Chirp single-chunk with prefetch). Backends without it keep the
  unary path. The preview fires the backend's `prewarm()` when the voice page opens with an online source selected
  and when an online tile is selected, so the first preview does not pay DNS+TLS.
- D2 Gemini tile description is transport-aware: Google key stored → "Google key"; else OpenRouter key stored →
  "OpenRouter key"; else "Google or OpenRouter key". Seed keeps its own "OpenRouter key" string.
- D3 Model choice moves into the selected tile's expansion: when a multi-model provider (Gemini, ElevenLabs) is the
  selected source, its model options render directly under the tile, above its voice list. The bottom
  `OnlineTtsModelCard` loop is removed. Unselected online tiles show a short affordance line ("Tap to choose model
  and voice" / RU) when they have models or voices to pick.
- D4 `SettingsUiState` key flags (`googleApiKey`, `openRouterApiKey`, and the other key-set flags) reflect the
  stored values without re-creating the ViewModel: refresh after any key intake/store and on screen resume.
- D5 New failure kind for Google project setup errors: `OnlineTtsFailureKind.GOOGLE_SETUP`, carrying which reason
  (API_KEY_SERVICE_BLOCKED / SERVICE_DISABLED / BILLING_DISABLED / ACCESS_TOKEN_TYPE_UNSUPPORTED, 401 or 403).
  `CloudTtsChirpBackend` maps the Google error body's `error.details[].reason` (fallback: substring match) to a
  typed message; the toast names the fix in one sentence per reason (enable Cloud Text-to-Speech API + billing on the
  key's project / add Cloud Text-to-Speech to the key's API restrictions / key type not accepted by Cloud TTS).
  The same reason is printed by `DiagnosticDumpWriter` (last Chirp failure reason, no key material). The router's
  Log.w for the failure keeps the reason string (tag `TtsRouter`, already allowlisted).
- D6 `StreamCapabilities` gains `wholeClausePerChunk: Boolean = false`; Chirp sets it true. For such backends the
  router's first-chunk deadline is `TtsTimeouts.WHOLE_CLAUSE_FIRST_CHUNK_MS = 10_000` instead of 3.5 s. Idle/connect
  budgets unchanged (INV-401 amended in TTS.md for this case).

- D7 (owner, 2026-12-20, after the live check) Cloud TTS refused the Google key: `401 UNAUTHENTICATED`,
  "API keys are not supported by this API", reason `CREDENTIALS_MISSING`. Chirp 3: HD is **hidden** behind a
  catalog switch (code kept); a stored `tts_source=chirp` resolves to `gemini`; that 401 body classifies as
  GOOGLE_KEY_TYPE_UNSUPPORTED. Re-enabling needs OAuth credentials (service-account JSON → self-signed JWT →
  token exchange), deferred.

## Ground rules

No new dependencies; RU+EN strings (PAT-005); no Cyrillic in Kotlin; frozen detekt/lint baselines (ADR-003) — new
composables go in new files when a file would trip TooManyFunctions (PAT-009); secrets never logged; no live calls;
no commit until the owner asks. Existing MockWebServer/JVM test patterns.

## Units

- U1 (router + backends) — D1 router side, D5, D6. Files: `voice/online/TtsRouter.kt`, `OnlineTtsBackend.kt`,
  `CloudTtsChirpBackend.kt`, `OnlineTtsFailure.kt`, `TtsTimeouts` (wherever it lives), `di/VoiceModule.kt` (toast
  text per kind), `ui/settings/DiagnosticDumpWriter.kt`, strings (D5 toasts).
- U2 (settings UI + ViewModel) — D1 settings side (preview + prewarm calls), D2, D3, D4. Files:
  `ui/setup/VoiceChooser.kt` (+ new file for the expansion composable if needed),
  `ui/settings/SettingsAssistantSubpages.kt`, `ui/settings/SettingsViewModel.kt`, key intake callbacks, strings
  (D2/D3).
- U-T tests: preview uses the streamed path for streaming backends and unary otherwise; Chirp error-reason mapping
  (each reason, 401 and 403, plain-text body fallback); whole-clause deadline (Chirp clause answering at 5 s plays,
  Gemini-Google still bound by 3.5 s); Gemini tile description per key state; key flags refresh after intake;
  model options render only under the selected tile.
- U-R one code-reviewer pass; gates `./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt`.

## Optional live check (owner)

From a PC, one `text:synthesize` call with the same key (`en-US-Chirp3-HD-Charon`) settles whether Cloud TTS accepts
the key at all. If the answer is `ACCESS_TOKEN_TYPE_UNSUPPORTED` or "API keys are not supported", Chirp needs OAuth /
service-account credentials — an owner decision, out of scope here.
