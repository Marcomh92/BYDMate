# BUG-006 — SpeechSegmenter shreds a pure digit run into single-char clauses

Status: FIXED 2026-12-14 — `SpeechSegmenter.forceSplit` now falls back to the `maxChars` ceiling when the digit-safety walk reaches `cut=1` inside a digit run, instead of emitting one-char clauses (`Bel`, 40 digits, tail).

## Description

`SpeechSegmenter.forceSplit()` walks a mid-number cut left past digits to honor the
"never separate two digits" rule. When the buffer has NO word boundary above `minChars`
— e.g. a 50-digit run in `"Bel <50 digits> nu"` — the walk runs all the way down to
`cut = 1`, so the segmenter emits one single-char clause per digit. That inverts the
rule's intent (fifty mid-number cuts instead of one) and breaks exact reconstruction:
rejoining single-char clauses with spaces inserts spaces between every digit.

## Location

- `app/src/main/kotlin/com/bydmate/app/voice/online/SpeechSegmenter.kt:74-81`
  (`forceSplit`, the `isBetweenDigits` walk and its `maxOf(cut, 1)` fallback).
- Contract: `SpeechSegmenter.kt:8-15` (force-split at the last word boundary before the
  limit; exact reconstruction) and plan acceptance criterion A3.

## Expected behavior

A digit run with no word-safe cut should split at most once per `maxChars` window
(e.g. `"Bel"`, 40 digits, `"10 digits nu"` — every clause within 20–40 chars or a
flush tail), keeping the resume unit usable and the digit run readable.

## Actual behavior

`collect(SpeechSegmenter(), "Bel <50 digits> nu")` returns 52 clauses:
`"Bel"`, then one clause per digit, then `"nu"`. Every clause boundary separates two
digits, and `" ".join` reconstruction inserts a space between every digit.

## Impact

Online synthesis of answers with long numbers (phone numbers, years, amounts) streams
one digit per clause: 50 synthesis round-trips instead of ~3, each below `minChars`,
each a separate resume unit. Reconstruction-based resume text gains phantom spaces.

## Reproduction

```kotlin
val digits = "1234567890".repeat(5)
val clauses = collect(SpeechSegmenter(), "Bel $digits nu")
assertTrue(clauses.none { it.text.length <= 1 }) // fails: 50 single-char clauses
assertTrue(clauses.size <= 4)                    // fails: 52 clauses
```

Failing test: `SpeechSegmenterTest` —
`a long digit run force-splits at the ceiling instead of shredding single chars`
(marked `// KNOWN BUG (BUG-006)`).

## Fix sketch (for the production owner, not the test)

Bound the digit walk so it never goes below `minChars`/abandons digit-safety at
`maxChars` (one mid-number cut per window beats fifty single-char cuts). Note: with a
mid-number cut, space-joined reconstruction gains one space at the cut — exact
reconstruction via space-join is unsatisfiable for pure digit runs longer than
`maxChars`, so the A3 reconstruction pin only covers word-boundary-respecting inputs.
