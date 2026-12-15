# BUG-009 - Heard-row label fails contrast on the dark theme

Status: OPEN (pre-existing, non-blocking follow-up; unchanged line)
Reported: 2026-12-15
Scope: `app/src/main/kotlin/com/bydmate/app/ui/overlay/ListeningOverlay.kt` (`DialogRow` call site), `app/src/main/kotlin/com/bydmate/app/ui/theme/Color.kt`

## Summary

The `Ты:` / `You:` caption of the orb dialog's heard row is rendered at 13sp bold in
`colors.textMuted`. On the dark palette `textMuted` (#64748B) on `cardSurface` (#162032) gives
a contrast ratio of 3.43:1, below the 4.5:1 threshold for small text. The light theme passes
(4.76:1), and the agent rows' `accentGreen` label passes both themes (5.02:1 light, 9.37:1 dark).

The token usage on the heard-row label predates the multi-message overlay change; the new
`Агент:` rows reuse the already-passing `accentGreen` label.

## Impact

Accessibility / visual quality on the dark theme only. The text remains legible in screenshots
and is not a functional defect; no behavior depends on it.

## Planned fix

- Use a token that meets 4.5:1 for the heard-row label in the dark theme (for example
  `textSecondary`, #94A3B8), or adjust the dark `textMuted` token after checking all its other
  overlay/UI usages.
- Re-run the contrast check and refresh the orb dialog screenshots.

## Why it is recorded instead of fixed

Found during the integrated review of the assistant output-messages feature. It sits on an
unchanged line outside that feature's diff, so it was recorded as a separate follow-up instead
of widening the change.
