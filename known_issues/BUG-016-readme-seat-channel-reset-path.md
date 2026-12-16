# BUG-016 — README seat-channel reset line fails the pre-existing R1-27 test

Status: OPEN (pre-existing, non-blocking follow-up)
Reported: 2026-12-16
Scope: `README.md:1284`, `README.en.md:1282`, `app/src/test/kotlin/com/bydmate/app/agent/CodexR2PolishTest.kt:652-663`

## Summary

`CodexR2PolishTest` R1-27 expects `README.md` to contain a line with the Russian phrase
`Сбросить канал сидений` pointing to `Справка и о приложении`, and `README.en.md` to contain a
`Reset seat channel` line pointing to `Help & About`. The current `README.md` instead has the
English line at line 1284:

```markdown
- **Reset seat channel** (Settings → Help & About): if seat heating or ventilation does not work after changing cars.
```

`README.en.md` has the matching `Reset seat channel` line at line 1282. Both README files are
unchanged from baseline HEAD `b29c614d`, and the test has no U2 diff on this expectation, so the
failure pre-dates this task.

## Impact

One failing unit test in `CodexR2PolishTest` on this tree, in addition to the documented Windows
baseline gaps. No runtime, prompt, settings, or navigation behavior is affected.

## Planned fix

- Align `README.md` with the Russian expectation (or update R1-27 if the fork intentionally keeps
  the README in English); verify `CodexR2PolishTest` R1-27 after deciding.
- Keep the Help & About pointer consistent across both README locales.

## Why it is recorded instead of fixed

Out-of-scope pre-existing documentation/test mismatch observed by the dedicated U2 test reviewer;
the task only changed the prompt/instruction tests and did not own README content.
