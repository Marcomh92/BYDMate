# BUG-019 - Events overflow marker under-reports the dropped count

- **Status:** FIXED (2026-12-18) — `ContextAssembler.eventsBlock` now keeps the newest 7 events when the 8-line cap overflows and computes the marker as `events.size - kept.size` (10 pending events → `+3 more` + newest 7). `ContextAssemblerTest` passes; `:app:detekt` has no findings in `assistant/core/*`.
- **Found by:** P1-T1 test creation (2026-12-18)
- **Date:** 2026-12-18

## Description

`ContextAssembler.eventsBlock` caps the `<events>` block at `MAX_EVENT_LINES`
(8) lines including the `+N more` marker. When more than 8 events are
pending it keeps the newest 7 and drops the rest, but computes the marker
as `events.size - MAX_EVENT_LINES`. For 10 pending events it therefore
hides 3 events while reporting `+2 more`.

## Location

- `app/src/main/kotlin/com/bydmate/app/assistant/core/ContextAssembler.kt`,
  `eventsBlock()` (lines ~233-235): `val dropped = (events.size -
  MAX_EVENT_LINES).coerceAtLeast(0)` followed by
  `events.takeLast(MAX_EVENT_LINES - 1)`.

## Expected behavior

With 10 pending events the block shows `+3 more` followed by the newest
7 events (8 lines total). The marker count always equals the number of
events not shown (Section 4.5 / Appendix B: oldest dropped as "+N more").

## Actual behavior

The marker reads `+2 more` although 3 events (the 3 oldest) are not
shown. The block still fits the 8-line cap; only the count is wrong.

## Impact

Low: the model-facing text misstates how much history was dropped by
one event whenever the cap triggers. No event is wrongly included or
excluded beyond the miscount itself.

## Reproduction

`ContextAssemblerTest` - ``events block caps at eight lines with a dropped
count first`` asserts the block starts with `+3 more` for 10 events and
currently fails against the production output `+2 more`. See the
`// KNOWN BUG (BUG-019)` comment in that test.

## Suggested fix

Compute the dropped count from what is actually kept, e.g.
`val kept = events.takeLast(MAX_EVENT_LINES - 1)` when
`events.size > MAX_EVENT_LINES`, and `dropped = events.size - kept.size`.
