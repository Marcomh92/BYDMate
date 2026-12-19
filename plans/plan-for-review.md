# Assistant v2: follow-up plan from the implementation review and the Muse Ember 1.1 eval

Status: PLANNED. Base: the staged, uncommitted v2 change (547 paths) on `main` @ `70c8960b`. Date: 2026-12-19.
Original plan: `plans\assistant-agent-redesign-execution-plan.md` (rev 3). Its invariants AV-01..AV-15, settings table §4.20 and scenarios §5 stay binding unless this plan says otherwise.

## Verdict
The v2 design was implemented faithfully. These were checked and found correct:
- gate, memory guard, ordered execution, deadlines and truthful history;
- every §4.20 setting is configurable and wired to behaviour, and the migrations are correct;
- strings exist in both RU and EN, and phrase catalogs cover all 12 languages;
- no references to deleted old-engine code remain.

It is not done yet:
- seven blockers, listed in Phase A;
- leftover old code, against the "replace it directly" decision;
- the Muse eval fails G3 (89.1 %).

About half of the eval failures are harness or eval-case defects, not model limits. They are fixed here before the model is judged.

Reviewer reports, with file:line evidence for every item below, in `.opencode/temp/reports/`:
- `assistant-v2-review-core.md`
- `assistant-v2-review-stage-cards.md`
- `assistant-v2-review-services.md`
- `assistant-v2-review-settings-cutover.md`

Eval evidence: `assistant-v2-G3-muse-summary.md`, plus the investigator findings summarized in Phase D.

## Ground rules (unchanged)
- **Delegation.** Production code goes to `code-implementer`, tests to `test-creator`, reviews to `code-reviewer`. Each prompt points to this file plus a unit ID, and parallel units own disjoint files.
- **Project rules.** No new dependencies, targetSdk 29, never regenerate the detekt or lint baselines, PAT-005 string parity, no Cyrillic in Kotlin (comments included) in the packages the guard scans. GitNexus is disabled.
- **Live model calls.** Only in Phase D, and only with Muse Ember 1.1 (`meta/muse-ember-1.1`) through OpenRouter.

## Phase A: blockers (parallel by area)
- **A1 LLM wire hardening** (`assistant/llm`, `TurnRunner` buffer).
  - Normalize tool-call arguments before they enter the turn buffer: blank or invalid JSON becomes `{}`, and the tool result says `invalid_args` with "arguments were not valid JSON". A truncated call can then no longer poison the conversation's history.
  - `finish_reason=length` with tool calls: do not execute them; run the next round with a "your output was cut off; be brief" note.
  - Add a second HTTP 400 recovery rung that drops replayed reasoning metadata and `tool_choice`.
  - Keep the 400 response body, redacted and truncated, in TurnTrace and the eval output.
  - Make fallback sticky for the rest of the turn.
  - Drop `provider.sort=latency` (sticky routing relies on `session_id`), and tag replayed metadata with the upstream.
  - Turn strip-on-commit on for OpenRouter routes; the probe passed on Muse and on Gemini. Keep it off for Google direct.
- **A2 Final-when-ok only for terminal results** (`TurnRunner`, `ToolResult`, `ForgetTool`, System[0]).
  - `needs_confirmation`, `choose_number`, `multiple` and `blocked_*` never end the turn. The model gets the next round with the hint, and the earlier text stays unspoken.
  - Align the forget description and System[0] lines (~469 and ~489): "call it without a spoken sentence, then ask".
  - This is the root cause of S16 at 0/5, where the app said "I'll erase everything" but nothing was erased and no question was asked.
- **A3 Default surfaces where small models skip them** (`DefaultCardPolicy`, `EntityCardFactory`).
  - A `multiple` result with matches from `call`, `navigate` or `set_place` counts as a lookup and gets the default list. This is the root of the S6 and S6t failures, where a spoken pick then hit `needs_confirmation`.
  - New: `vehicle_status` with topic battery or charging, when the agent composed no card, gets a harness info card: charge %, range, and a "Find charger" button that says "Find a charger". This covers S12b and S18; the agent can still compose its own.
- **A4 Respect "Speak agent replies aloud"** (`SpeechSink` or `provideStageSpeech`).
  - When TTS is off, `start` returns null and the Stage shows text only.
  - Only report "call announcement failed" on a real stall, not when speech is off.
- **A5 Listening window lifecycle** (`VoiceController`, `AssistantVoiceBridge`, `CardActionRunner`).
  - Reset or cancel the controller's window on speech start, utterance, turn start and push-to-talk barge-in.
  - On a card tap, apply the close-on-card-hide rule before cancelling the window.
  - Reset the bridge `listeningOpen` flag on session end.
- **A6 Cards outlive the voice session** (`CardWindow`, `CardSurface`, `Stage`).
  - Keep a last-known anchor independent of the listening overlay, so cards live for their Card time as §4.10 says.
  - `showCard` returns success. A card that never rendered emits `Dropped`, not `Shown`, so it can neither satisfy the call gate nor appear in `<context screen>`.
- **A7 Home/Work for existing drivers** (`MemoryMigration`, `MemoryStore`, `RouteStarter`).
  - Link saved Places named Home or Work in any language even when no legacy `agent_memory` exists. Run it idempotently at startup until the slots are set.
  - Resolve slot coordinates through `placeId` on read, so edits in the Places screen reach navigation.
  - Delete `agent_memory`, `agent_day_memory` and `close_after_command` after a successful migration, and in "Forget everything".

- **A8 Volume forced to 0 while the agent speaks** (reported on the car).
  - Mechanism: `AssistantMediaCoordinator.reconcileLocked` → `AudioCapture.duckForLevel`/`setDuckLevel` re-applies the speak-duck level (0 for `media_on_speak=mute`, 1 for duck) to STREAM_MUSIC on every speaking edge. Sherpa toggles speaking per streamed clause, which matches "every few seconds". The driver's volume raise is overwritten, and the agent's own voice is lowered with the music.
  - The code is unchanged from v1. First confirm on the car with logcat: the `media_on_speak` value, the TTS output stream, and how often speaking edges fire in v1 versus v2.
  - Fix:
    - never volume-duck the stream the TTS itself plays on (use a transient audio-focus pause or no duck for that stream);
    - a manual volume change during a hold ends the hold for that session and becomes the level to restore;
    - debounce speaking edges across clauses and messages, so one reply is one hold.
  - Add tests for these.
- **A9 "No active route" while Google Maps navigates** (reported on the car). The route store is intact. These are the faults:
  - **Location age.** Route-relative search (`PlaceSearchService`, `ChargerService`) needs a fix under 120 s old, a cutoff that is new in v2. A slow or stopped car gets no GPS updates (the location listener only reports after 8 m of movement), so the origin is null and the search returns NO_ROUTE. Accept the live fix regardless of age while GPS is live. Use the cutoff only for seeded last-known fixes.
  - **Wording.** "Route exists, no corridor" and "no route" share one status. Split them: `no_route` only when nothing is stored; otherwise search near the destination or near the car, with an honest hint.
  - **Route-end watcher.** `RouteStatusService` can end and clear a route the app itself started after 90 s of navdata silence, and Google sends little ongoing navdata. Only positive signals end a started route: arrival within a radius of the destination, a guidance notification removed after it was seen, a new route, or the 4 h TTL.
  - **Destination coordinates.** Store the destination coordinates from `navigate`'s resolution. Re-geocode text with `GeocodeChain`, not the city-level Open-Meteo geocoder.
  - **Context filter.** `route_status` and `<context route>` must not hide a route the app started behind the guidance-family filter.
  - **Logs.** Log which gate failed under allowlisted tags.
  - Add tests for a stationary car, navdata silence and a text destination.

## Phase B: important behaviour
- **B1 Navigation robustness** (`RouteStarter`, `GeocodeChain`, `DestinationResolver`, navigate description).
  - Give range assessment a 2 s budget outside the launch path, so the tool never times out after the route has started (a duplicate-launch risk).
  - Free text without a house number that matches several streets or localities returns `multiple`.
  - A text-only or approximate start returns `started` with `approximate:true` and a hint to say what was used.
  - Resolve `via` stops the same way.
  - The description points business names to `place_details`.
- **B2 Trustworthy location** (`LocationService`; same rule as A9).
  - Use the live GPS fix whatever its age while GPS is live, because a parked car gets no updates.
  - Reject only seeded last-known fixes that are older than 2 minutes.
  - `set_place{here}` refuses a fix that is not live.
- **B3 Stable refs for by-name calls** (`CallTool`, `EntityStore`).
  - Reuse the entity per contact lookup key or place provider id, so "call Jan Bakker" followed by "yes" dials.
  - When contacts fail for a reason other than permission, fall through to places.
- **B4 Spoken presentations** (`PresentationLog`, Stage).
  - Wire `recordReply`: a single `found` result named in a played or displayed reply counts as SPOKEN_SINGLE.
  - Wire `recordPick`.
  - With cards off, the options named in a played `multiple` reply count as list items. AV-04 then holds by voice, which is what S29 assumed.
- **B5 Settings take effect** (`AssistantSettings`, `ConversationStore`, `VoiceController`).
  - Add persona, name, gender and Earlier today to the model-facing signature.
  - Follow-up seconds (5, 8 or 15) also apply after offline commands.
  - Restore the LLM connection prewarm on push-to-talk; it was lost in the cutover, so connection setup adds latency to every first reply.
- **B6 Prompt and digest hygiene** (`ContextAssembler`, `Compactor`).
  - Cut System[0] from about 6.8 KB to 4.5 KB or less, without changing behaviour rules. The mean prompt was 12.3k tokens per round.
  - Fix the false "the rest are skipped" line, which is not true for read batches.
  - The `multiple` results of `place_details` and `call` carry the hint "name the differences in one question".
  - Earlier-today digests exclude tainted and unspoken text.
  - The compactor keeps `<driver_action/>` turns.

## Phase C: finish the direct replacement and the language sweep
- **C1 Delete dead old code and seams, with their tests:**
  - the old LLM path: `LlmAgentBackend` with `chat`/`chatStream`, `AgentBackend`, `AgentModels`, `SentenceChunker`, and the old `agent.LlmError`. Move `providerExtras` and `parseExtraJson` to a small object first.
  - `SettlementSearchClient` (after confirming nothing used it), `ChargingCompatAliases`;
  - the unused car-passport bindings and unused helpers (`sessionResumeWindowSec`, `invalidate`, `clearEarlierToday`, `liveMicroTag`);
  - unwired seams: `picks`/`VoicePick`, `CardAnchorSink`/`collectAnchor`, `CardLayout`, `CountdownCloseButton`, `ToolOffer.schemaJson`.
- **C2 Orphan strings.** Delete the roughly 75 old overlay strings in RU and EN, and add a guard test that fails on unreferenced strings in those prefixes.
- **C3 No Russian in code.**
  - Make `AGENT_TEST_PROMPT` English.
  - Turn the `"Своё"` label into a resource.
  - Translate the Russian comments in `VoiceController`.
  - Extend `AssistantNoCyrillicTest` to `agent/**`, `voice/**`, `ui/settings/**`, `ui/debug/**` and `di/**`.
  - Fix the outdated `settings_agent_memory_hint` translations (be, es, pl, pt, zh).
- **C4 Small fixes:**
  - add the v2 service log tags to the `LogRecorder` allowlist;
  - format numbers with `PhoneNumberUtils`, and show Call only for a dialable number;
  - give feedback when a Navigate tap returns `multiple` or `preview_shown`;
  - geocode in the voice language;
  - match localized home/work keywords;
  - stop `MemoryPromptBlock` from silently dropping facts (raise the cap or return `memory_full` earlier);
  - fix the stale KDoc and comments the reports list;
  - debounce the Google model field.

## Phase D: eval repair, then Muse acceptance
- **D1 Eval fixes** (test only).
  - S9amb: `EvalRouteLauncherPort.resolveAddress` returns candidates when the knob is set, and the offline test checks that port.
  - Dial and launch assertions count per turn, not cumulatively.
  - S6 accepts an explicit or a default list.
  - S6b becomes the cards-off voice branch, which needs B4.
  - S16 stays as is; A2 fixes it.
  - Add golden tests for text plus a final tool (forget all, a call that needs confirmation), malformed and truncated arguments, the 400 recovery rungs, by-name call repeats, the migration without legacy data, and TTS off.
- **D2 Canonical eval route.** G3 acceptance runs on a configurable model list (`AGENT_EVAL_MODELS`, default `meta/muse-ember-1.1`) instead of the fixed three-Gemini matrix, so Muse runs count as acceptance, not diagnostics.
- **D3 Live runs**, Muse only, after Phases A–C and D1 are green:
  - first the 9 previously failing cases × 5 (45 runs);
  - then the full 44-case G3 × 5 once.
  - Gate: at least 90 % overall and at least 80 % per case.
  - If a case still fails only on wording, adjust the prompt or hint once and re-run that case only.

## Phase E: verification and acceptance
- **Offline gates.** Full unit suite (only the 21 documented Windows baseline failures and the known BUG-020 flake allowed), `:app:lintDebug :app:detekt` green on the frozen baselines, golden suite 100 %, debug and release builds, and the drive-app pass repeated for cards, settings and memory.
- **Review.** One `code-reviewer` pass over the follow-up diff against this plan.
- **G2/G4 on the car** (run by the user). Check:
  - TTS on and off;
  - a follow-up spoken while the window is open;
  - a card staying after the session ends;
  - Home and Work via an existing saved Place;
  - Google Maps for a place, a contact, a spoken address, Home and Work, from the agent, a card button and an offline command;
  - both two-step call paths;
  - "forget everything" asking first;
  - the battery info card;
  - the volume staying where the driver sets it while the agent speaks;
  - finding a POI along the route after more than 2 minutes of Google Maps navigation, including while stopped.
- **Docs.**
  - `ASSISTANT.md`: the final-when-ok rule, default list and battery-card rules, approximate starts, spoken presentations with cards off.
  - ADR-016 addendum: Muse as the target model and the eval route list.
  - `TESTING.md`: the eval route list and the new guards.
  - `CHANGELOG` entry.

## Order
1. A1–A7 in parallel. A2 and A3 share `ContextAssembler` with B6, so one implementer does A2, A3 and B6 as a sequence.
2. B1–B5 in parallel, then C1–C4.
3. D1 and D2, then E's offline gates, then the D3 live runs, then the review, then G2/G4.
4. No commit until the user asks.
