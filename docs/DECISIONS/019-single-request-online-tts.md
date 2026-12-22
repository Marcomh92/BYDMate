---
description: Why online TTS sends the full reply in one request with an unheard/heard failure policy instead of clause streaming with resume.
keywords: [tts, single-request, streaming, failure-policy]
status: Accepted
related: [012-online-tts-live-streaming.md, ../features/TTS.md, 017-opencode-go-and-chirp-tts.md]
---
# ADR-019 Single-request online TTS with unheard/heard failure policy

Status: Accepted (supersedes ADR-012; supersedes the clause-streaming and TTFA-definition parts of ADR-017)

## Context

Clause streaming (ADR-012) produced owner-reported defects: invented words at clause joins, intonation switches between clauses, overlapping/chunked streams, and a Gemini error followed by a half-sentence in the local voice. Clause splitting also required a segmenter, a recovery ledger and a retry policy whose resume bookkeeping could repeat or drop audio at boundaries. Gemini TTS streams audio as it generates, so per-clause requests buy no latency that a single streaming request does not already provide.

Alternatives considered: keep clause streaming and fix joins (rejected — the join artifacts are structural to restarting synthesis per clause); send the whole reply in one unary request (rejected — loses streaming first-audio latency).

## Decision

1. **One request per message, no clause splitting.** `voice/online/TtsRouter.kt` sends the full reply text in a single request; `SpeechSegmenter`, `RecoveryLedger` and `RetryPolicy` are deleted. Streaming backends stream audio as it generates through `voice/online/PcmChunkQueue.kt`.
2. **Unheard failure:** one same-provider retry (never for setup errors), then the local engine speaks the whole message.
3. **Heard (mid-stream) failure:** abort the remainder, drain delivered audio, no retry/resume/repeat/local restart, exactly one PARTIAL report (`tts_online_failed_partial`, RU+EN). Cancel never reports; messages are independent.
4. **Single report site:** `reportOnlineFailure` runs only after the message terminates and only if the speech was not superseded, stopped or silenced.
5. **Phrase format bumped to 5** (`PHRASE_FORMAT` in `voice/online/TtsRouter.kt`): format-4 cached phrases never replay under the new transport semantics.

## Consequences

### Positive

- No clause joins: no invented words, intonation switches or overlapping clause streams.
- A heard failure never mixes provider and local voices inside one message.
- Less machinery: three files and the resume ledger are gone.

### Negative

- A heard failure loses the unplayed remainder of that message (accepted trade-off; the partial-report string tells the user).
- First audio waits for the provider's first chunk of the whole reply (mitigated by Gemini streaming).

### Neutral

- TTFA (ADR-017) keeps its log/stats shape; T0/T3 are now message-scoped (see `docs/features/TTS.md` INV-413).
- Chirp stays hidden (ADR-017); its backend now also sends one request per message.

## Compliance

- No new clause splitting may be reintroduced in `voice/online/`; new failure handling must go through `reportOnlineFailure`.
- `PHRASE_FORMAT` changes whenever transport semantics change, so stale cached audio never replays.
- New user-facing strings in RU+EN only; frozen lint/detekt baselines unchanged.
