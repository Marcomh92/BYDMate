---
description: Why online TTS streams live clauses with bounded same-provider resume and local-only fallback.
keywords: [tts, streaming, resume, elevenlabs, gemini-transport]
status: Superseded
related: [019-single-request-online-tts.md, 010-dutch-assistant-language.md, ../features/TTS.md, ../features/ASSISTANT.md, 017-opencode-go-and-chirp-tts.md]
---
# ADR-012 Online TTS live streaming with bounded same-provider resume

Status: Superseded by ADR-019 (single-request online TTS). Kept for history; the clause-streaming, resume-bound and `PHRASE_FORMAT = 4` decisions below no longer describe the code.

## Context

The streaming overhaul (owner complaints: speech starts seconds after the text; online speech cut off mid-sentence with the remainder delayed; flat local Dutch; too few online providers and Dutch voices) replaced unary whole-sentence synthesis with live clause streaming. The previous design wrapped the whole stream in one 18 s wall-clock cap and fell back to local on any failure, dropping the unplayed tail.

## Decision

1. **Live chunk streaming, no whole-stream wall-clock cap.** The router segments answer text into clauses (20–40 chars, word boundaries, no split abbreviations/numbers) and synthesizes each clause as it arrives; the engine renders the first chunk after a 300 ms preroll. Streaming HTTP clients carry connect (15 s), first-chunk (3.5 s) and per-chunk idle (6 s) budgets, never a whole-call cap. Unary synthesis (OpenRouter) keeps a bounded 35 s cap.
2. **Bounded same-provider resume, local only after bounds.** A per-clause free retry (nothing heard), then same-provider reconnects from the `RecoveryLedger` resume point (2 per clause, 3 per reply); only past the bounds — or when the provider is unavailable/has no key — does the router speak the remainder locally. Error bound: 0 words skipped, ≤1 clause repeated. Clause concatenation reproduces the original text.
3. **Zero-delivery vs heard failure.** A failure before the first audio retries/reconnects/switches to local; `stop()`/barge-in cancels immediately and a device refusal after heard audio silences without local fallback. No unplayed remainder is ever dropped silently.
4. **Catalog-driven providers.** `OnlineProviderCatalog` owns providers, models, key gates and language support; UI, policy, diagnostics and post-restore probes derive from it. Gemini model choice lives inside the `gemini` source (no new `tts_source`, per ADR-010). Transports: Gemini Google-direct `:streamGenerateContent` (L16 24 kHz mono), ElevenLabs `/stream` PCM 24000, MiniMax SSE retained; OpenRouter stays unary (capability-detected). Chirp 3: HD (ADR-017) joins as a REST transport: one unary Cloud Text-to-Speech `text:synthesize` request per clause, delivered as a single stream chunk so the next clause prefetches during playback; the resume bounds above apply unchanged. **Status: hidden/inactive** — ADR-017's 2026-12-20 amendment records that API-key auth is refuted live (401 `CREDENTIALS_MISSING`); the provider ships `enabled = false`, is excluded from `VISIBLE`, and `texttospeech.googleapis.com` is not contacted while hidden.
5. **Google-direct-first for Gemini (amends ADR-010).** ADR-010 said OpenRouter first; the shipped behavior is Google-direct whenever the Google key exists — for unary, streaming and phrase identity alike — because only Google-direct streams. OpenRouter is the fallback transport.
6. **ElevenLabs as a new `elevenlabs` source with its own API key** (`KeySlot.ELEVENLABS`), backed up in plaintext like the other keys — deliberate owner policy, noted in `README.md` ("Data & Network").
7. **Dutch catalog: pim/nathalie/alex/ronnie int8 (sha-verified before untar) + rdh fp32.** MLS and Supertonic Dutch dropped per owner; licences CC0 (nathalie: CC0 base with Hi-Fi TTS attribution note). Per-language/voice VITS tuning (`TtsTuning.VERSION = 2`, offline cache key carries the version). Phrase identity includes transport+locale+model+voice+format (`PHRASE_FORMAT = 4`).

## Consequences

- First audio starts on the first received chunk; a real disconnect resumes the same provider mid-answer instead of restarting locally.
- Diagnostics print the effective model per provider and `gemini_transport=google|openrouter`, never key material; the dump mirrors the runtime Google-direct-first precedence.
- New prefs restore from backup; post-restore probes and key intake cover ElevenLabs.

## Compliance

- No new car writes (DPP-002 untouched); all prefs stay in the `voice` file, no Room change.
- No model/firmware branches (DPP-005); no secrets in diagnostics.
- New RU+EN strings carry `tools:ignore="MissingTranslation"` on RU+EN-only strings; frozen lint/detekt baselines.
