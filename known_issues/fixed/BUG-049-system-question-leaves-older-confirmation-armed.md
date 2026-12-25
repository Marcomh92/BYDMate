# BUG-049 - a SYSTEM question never disarms the older open confirmation (HAR-16)

- **Status:** FIXED 2026-12-24 (production readiness, D-8/HAR-16 fix; see Resolution)

**Severity:** Low (HAR-16) · **Found:** W-08..W-11 named-test pass, 2026-12-24
**Failing test:** `ConfirmReadinessW09Test.HAR-16 a SYSTEM question disarms the older open confirmation`

## Description

`ProposalRegistry.onSystemQuestionPresented()` disarms (cancels) older open v3
confirmations so a later "ja" cannot answer the wrong question, and
`AssistantVoiceBridge.onSystemQuestionPresented()` exists to call it. But no production
caller invokes the bridge method: `SystemTurnDeliverer` forwards a question-bearing SYSTEM
turn to the Stage and opens the QUESTION listening window without ever notifying the bridge
that a SYSTEM question was presented.

## Expected vs actual

Expected: once a SYSTEM question (e.g. a proactive "Reply?" or break prompt) has been asked,
an older, still-open driver confirmation is cancelled, so "ja" answers only the question that
was actually just asked.
Actual: the older proposal stays `SHOWN`; a spoken "ja" in the new window can confirm the
stale proposal instead of (or in addition to) the SYSTEM question.

## Impact

A driver can confirm the wrong write ("send it?" from ten minutes ago) with a "ja" meant for
the proactive prompt. Low likelihood, wrong-action effect — the class of failure HAR-16 was
filed for.

## Reproduction

`ConfirmReadinessW09Test` HAR-16: stage a v2 call confirmation (card visible, window open),
deliver a proposal-less SYSTEM question through the real `SystemTurnDeliverer` over the P2
harness, drain its speech, then assert the older proposal is `CANCELLED`. It stays `SHOWN`.
Run: `./gradlew :app:testDebugUnitTest --tests "*ConfirmReadinessW09Test*"`

## Fix direction (production owner, W-09 lane)

Call `AssistantVoiceBridge.onSystemQuestionPresented()` from the production delivery path
when a SYSTEM turn carrying a question is forwarded to the Stage (and the QUESTION window
actually opens), mirroring the existing proposal-gated behaviour for proposal-bearing items.

## Resolution (2026-12-24)

Wired as directed: `SystemTurnDeliverer.forwardTurn` now calls `AssistantVoiceBridge.onSystemQuestionPresented()` when a proposal-less, question-bearing SYSTEM turn is accepted by the Stage (`assistant/initiative/SystemTurnDeliverer.kt`), disarming the older open confirmation. Pinned by `ConfirmReadinessW09Test` (HAR-16 case).
