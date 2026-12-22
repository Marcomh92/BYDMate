# BUG-042 - Session transcripts do not extract reasoning for native OpenCode Go protocols

- **Status:** FIXED (2026-12-22)
- **Found by:** U2 reviewer round 1, S2
- **Date:** 2026-12-22

## Description

`SessionTranscriptSanitizer.extractReasoningDetailed` only reads `metadata.messageFields.reasoning_details`, the OpenRouter chat-completions shape. The new native OpenCode Go protocol codecs store replayable reasoning metadata under different keys in `LlmProviderMetadata.messageFields`:

- Responses: `_responses_reasoning`
- Messages: `_messages_thinking`
- Gemini generate-content: `_gemini_parts`

For those routes the recorded transcript round's `reasoning` list stays empty. The raw metadata is still retained in `metadataBytes`, so nothing is lost from storage, but the debug transcripts screen and recording layer do not surface the reasoning text.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/core/SessionTranscript.kt` (`KEY_REASONING_DETAILS`, `extractReasoningDetailed`)
- `app/src/main/kotlin/com/bydmate/app/assistant/llm/ResponsesCodec.kt` (`_responses_reasoning`)
- `app/src/main/kotlin/com/bydmate/app/assistant/llm/MessagesCodec.kt` (`_messages_thinking`)
- `app/src/main/kotlin/com/bydmate/app/assistant/llm/GeminiCodec.kt` (`_gemini_parts`)
- `app/src/main/kotlin/com/bydmate/app/assistant/llm/RecordingLlmClient.kt` (consumer)

## Expected behavior

Recorded session transcripts can surface reasoning text from stored metadata for all OpenCode Go wire protocols, or the limitation is documented as accepted.

## Actual behavior

Only `reasoning_details` entries are extracted; native-protocol reasoning metadata is counted in `metadataBytes` only.

## Impact

Low: debug/transcript visibility gap only; request replay, tool execution, and provider behavior are unaffected. Reasoning metadata is preserved for future extraction and replay.

## Reproduction

Inspect `SessionTranscriptSanitizer.extractReasoningDetailed` for a metadata object whose `messageFields` contain `_responses_reasoning`, `_messages_thinking`, or `_gemini_parts`: returns empty entries. Compare with OpenRouter responses whose `messageFields.reasoning_details` extracts.

## Resolution (2026-12-22)

`SessionTranscriptSanitizer.extractReasoningDetailed` in `app/src/main/kotlin/com/bydmate/app/assistant/core/SessionTranscript.kt` now reads readable reasoning text from all four `messageFields` shapes in deterministic order: `reasoning_details` (OpenRouter chat-completions), `_responses_reasoning` summaries, `_messages_thinking` thinking blocks, and Gemini `_gemini_parts` thought parts. Only readable text fields are read; opaque fields (`encrypted_content`, `redacted_thinking.data`, `signature`, `thoughtSignature`) are never surfaced. Entries share the 16-entry cap (`SessionTranscriptLimits.MAX_LINES`), pass `sanitizeText` per entry (personal-data masking propagates the `redacted` flag), and blank/malformed/wrong-type fields are skipped under strict string typing without exceptions. No storage schema, codec, replay/strip, or UI change: `metadataBytes` and transcript schema v1 are unchanged, and `RecordingLlmClient` surfaces the extracted text end-to-end. Tests: `SessionTranscriptSanitizerTest` (20 tests) and `RecordingLlmClientTest` (9 tests), 11 added for BUG-042.
