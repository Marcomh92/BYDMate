# BUG-024 - Assistant v2 stage/cards review findings deferred from the follow-up plan

- **Status:** OPEN (partial) - item 4 FIXED 2026-12-24 (production readiness, W-20b: a typed confirmation with cards off completes the v2 sensitive-action gate for an open proposal from the immediately preceding turn); items 1, 2 and 3 remain open (recorded 2026-12-19; out of scope of `plans/plan-for-review.md`; item 5 was addressed by A4)
- **Found by:** assistant v2 implementation review, `.opencode/temp/reports/assistant-v2-review-stage-cards.md`
- **Date:** 2026-12-19

## Description

Presentation/stage findings not fixed by the follow-up plan.

## Items

1. **Wait cue supersede mid-word.** `assistant/stage/Stage.kt:552-560,580-595`: a wait cue superseded by speech can cut a word; not changed by A4/A5/A6.
2. **Abbreviation split in speech policy.** `assistant/stage/SpeechPolicy.kt:114-141`: sentence splitting can split abbreviations (e.g. "Dr.", "approx.") in the length backstop.
3. **English defaults in `CardTextProvider`.** `assistant/cards/CardTextProvider.kt:12,128`: default provider fallback strings are English; production Android provider is localized, but fallback semantics can surface English if misused.
4. **Cards-off typed confirmations never complete.** `assistant/cards/CardActionRunner.kt` / confirmation path: with cards off, a typed confirmation for a waiting sensitive action (e.g. `forget{all}`) is not completed; only the voice confirmation path was designed. **FIXED 2026-12-24 (W-20b):** `SensitiveActionGate` accepts a typed confirmation of an open (`STAGED`/`SHOWN`) proposal from the immediately preceding turn within the presentation window; automation/SYSTEM origins stay denied and v3 writes keep the D-5/D-6 path.
5. **Call announcement failure event spam on TTS off** is addressed by A4 in the follow-up; the remaining mid-word supersede issue is this item 1.

## Location

File:line references above; full evidence in `.opencode/temp/reports/assistant-v2-review-stage-cards.md` and `.opencode/temp/reports/assistant-v2-review-core.md`.

## Impact

Low: speech polish and a cards-off edge path; not blocking G3 threshold.

## Reproduction

See review reports; stage timeline tests under `app/src/test/kotlin/com/bydmate/app/assistant/`.
