# BUG-021 - Assistant v2 core/transport review findings deferred from the follow-up plan

- **Status:** OPEN (partial) - recorded 2026-12-19 during the assistant v2 follow-up implementation (out of scope of `plans/plan-for-review.md`); re-checked 2026-12-24 for assistant v3 readiness (W-20). Update 2026-12-24 (production readiness, W-20b): item 2 FIXED (unknown tool parameters are rejected by `ToolValidator.validateObject` at root and nested objects) and item 7 FIXED (`travel_time` added to `MULTIPLE_LOOKUP_TOOLS` in `DefaultCardPolicy`, so a `multiple` result gets the default list surface); items 5 and 9 remain OPEN. Prior re-check: Fixed in current code: item 1 (`TurnRunner.runForcedFinalRound` executes no call and pairs cancelled results), item 3 (`SensitiveActionGate.allowsThisTurn`: a `SHOWN` card allows only the immediately following turn, `EXPIRED` never), item 4 (`cardsEnabled` is sampled once per turn in `TurnRunner.kt:155` and carried in the turn state), item 6 (blank-name tool calls are dropped before commit, `TurnRunner.kt:566`) and item 8 (`AssistantFailure.fromThrowable` is used again by `RecordingLlmClient.kt:73`). Items 2 and 7 are in scope of the v3 W-20 fixes; items 5 and 9 stay open.
- **Found by:** assistant v2 implementation review, `.opencode/temp/reports/assistant-v2-review-core.md`
- **Date:** 2026-12-19

## Description

Findings from the core review that the follow-up plan does not include. They are kept here so they are not lost; per-item status is recorded in the Status line above (re-checked for assistant v3, 2026-12-24).

## Items

1. **Soft-deadline forced-final can execute tool calls.** `assistant/core/TurnRunner.kt:343-354,392-430`: the deadline round runs with `tool_choice=none`, but if the model still returns tool calls they can execute instead of committing an answer from what is known.
2. **Unknown tool parameters are silently ignored.** `assistant/tools/ToolValidator.kt:49-61`: schema does not reject unknown properties (provider-safe schemas omit `additionalProperties`), so a misspelled argument is dropped rather than reported. **FIXED 2026-12-24 (W-20b):** unknown properties are rejected with an `Unknown parameter` error at root and nested objects (`assistant/tools/ToolValidator.kt`).
3. **Stale proposal can authorize a later call.** `assistant/safety/Proposal.kt:49-54` and `assistant/safety/SensitiveActionGate.kt:297-310`: a SHOWN/EXPIRED proposal allows a model call retry within 10 minutes without a fresh driver confirmation.
4. **Cards setting read twice per turn.** `assistant/core/TurnRunner.kt:133` vs `assistant/core/ContextAssembler.kt:163`: the cards on/off state is sampled twice and could disagree mid-turn.
5. **`provider.require_parameters` and per-round `max_tokens`.** `OpenAiCompatLlmClient` does not set `provider.require_parameters`; `max_tokens` is per request rather than per round (see review for details).
6. **Blank tool-call name accepted.** `assistant/llm/LlmWire.kt` allows a blank tool name through normalization.
7. **`travel_time` returning `multiple` lacks a default surface.** The follow-up plan's A3 applies only to `call`, `navigate`, and `set_place`; a `multiple` result from `travel_time` has no default card/list. **FIXED 2026-12-24 (W-20b):** `travel_time` is in `MULTIPLE_LOOKUP_TOOLS` (`assistant/cards/DefaultCardPolicy.kt`), so `multiple` gets the default list surface.
8. **Dead helper.** `AssistantFailure.fromThrowable` is unused (`assistant/core/AssistantFailure.kt`).
9. **`ConversationStore` KDoc** older wording (tracked for clean-up in C4 of the follow-up plan where applicable).

## Location

See individual file:line references above and `.opencode/temp/reports/assistant-v2-review-core.md`.

## Expected / actual

Each item is a latent behaviour or hygiene gap documented in the review; expected behavior is the review's stated expectation. Actual behavior is as summarized above.

## Impact

Medium to low: item 1 can spend tool work after the deadline instead of answering; item 3 widens the confirmation window beyond a fresh driver turn; the rest are robustness/diagnostic/hygiene gaps.

## Reproduction

Covered by review evidence; reproduce with scripted LLM tests in `assistant/eval` or `assistant/guards` as noted in the core report.
