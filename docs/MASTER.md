---
description: Entry point for BYDMate documentation: overview, stack, structure, glossary, and reading path.
keywords: []
status: Current
related: [ARCHITECTURE.md, VOICE_COMMANDS.md, LINK_PROTOCOL.md, features/SPLIT_SCREEN.md, features/ASSISTANT.md, features/PHONE_LINK.md, features/TTS.md, DECISIONS/019-single-request-online-tts.md, DECISIONS/021-phone-link.md, DECISIONS/022-assistant-v3-harness.md, DECISIONS/023-proposals-and-reminders.md]
---
# MASTER.md

BYDMate is an Android app for BYD DiLink: real-world consumption from the BMS, GPS tracks, automation, local AI analytics, a voice assistant in twelve languages, split screen, cluster projection, and HUD.

## Stack

Kotlin, Jetpack Compose (Material3), Android 10+. Gradle build. Vehicle data is accessed through the DiLink system interface and ADB.

## Structure

- `app/src/main/kotlin/com/bydmate/app/` — source: `split/` (split screen), `cluster/` (instrument cluster), `assistant/` (assistant v3 harness; `agent/` retains survivor helpers only), `phonelink/` (phone-link car role of the BYDMate Link Protocol, `docs/LINK_PROTOCOL.md`), `data/` (vehicle, trips, charging, reminders), `ui/` (screens and settings, assistant cards in `ui/assistant/`, notification strip in `ui/assistant/strip/`); `app/src/debug/kotlin/com/bydmate/app/bench/` — debug-only bench receiver (fake car signals, pairing over TCP, scripted speech/recognizer, content-free state dump; never in release, see `scripts/lab/`)
- `app/src/main/res/values*/` — strings; Russian and English are complete, other languages are partial (untranslated text falls back to Russian)
- `docs/` — project docs (`ARCHITECTURE.md`, `DESIGN_PRINCIPLES.md`, `PATTERNS.md`, `TESTING.md`, `PERFORMANCE.md`), `DECISIONS/` (ADRs), `features/` (subsystem contracts), plus `FORK_SYNC.md` and `VOICE_COMMANDS.md`
- Root `README.md` (English, primary), `README.en.md`, `README.zh.md`; `CHANGELOG.md` — version history

## Glossary

- **Pane** — one of the two halves of the split screen: narrow and wide
- **Pill** — the round indicator button over the split screen that opens the control menu
- **Cluster** — projecting the app onto the dashboard while driving
- **"Advanced" mode** — projection as a separate window on the cluster display (changes the system window-mode setting)
- **Native split** — split screen provided by the firmware, not by BYDMate windows
- **Dormant** — a split session off-screen but remembered (pane task ids kept), restorable without relaunching
- **Switcher** — the per-pane switch-app buttons plus the pane-scoped picker; a mid-session replacement is a process-lifetime override, never persisted
- **Allow-list** — the closed set of vehicle commands the app may send; anything else is refused (DPP-002)
- **Snapshot** — the latest vehicle-data sample held by the service; a missing or stale snapshot blocks gated actions (DPP-003)
- **Turn** — one assistant exchange (up to 8 model rounds) ending in the single spoken final reply (`assistant/core/TurnRunner.kt`); only the final reply and app catalog phrases are spoken (AV-14)
- **Stage** — the speech/screen timeline (`assistant/stage/`): a card becomes visible at the first audio of its anchor message, or at display when TTS is off, and only once the card surface confirms attach (AV-01)
- **Entity ref** — a per-conversation handle (`p`/`c`/`a`/`w`/`e`/`r`/`t` + counter, `assistant/entities/EntityRef.kt`) returned instead of raw data; tools take refs, contact numbers stay masked model-side (AV-05; backend-verified business place phones are the one detail-view exception, ADR-018)
- **Phone link** — the car role of the BYDMate Link Protocol v1.0 (`docs/LINK_PROTOCOL.md`, ADR-021): RFCOMM to the paired phone app BYDMate Link (separate project), capability state persisted for session-start availability (AV-22); link content (messages, calendar details, call logs) is memory-only and cleared per AV-16, never in backups/digests/transcripts
- **SYSTEM turn** — an app-initiated assistant turn (`<system_trigger>`, `assistant/initiative/`): briefing, reminder, read-out or call announcement the driver did not ask for; SYSTEM turns cannot confirm proposals, run sensitive tools, write memory or draw default cards (AV-20)
- **Proposal (`x<n>`)** — a staged write to the driver's data (calendar change, reminder create, outgoing message) shown/spoken for a yes; executed only by `confirm` on the driver's untainted yes to the latest question or by card tap, idempotent via `op_key` (AV-17, ADR-023). The answer window starts when the spoken question ends (D-5) and the write outlives the tool call (D-6/D-7/D-8); Calls/car actions keep v2's "after yes repeat same call"
- **Readiness rules D-1..D-16** — the corrected v3 design rules (`plans/assistant-v3-production-readiness-plan.md` §3 wins over the v3 design where they differ): off means off (D-1), navigation holds speech only while a prompt plays (D-2), the gap between proactive alerts (default 10 min) defers instead of dropping and time-critical alerts skip it (D-3), one phone-aligned clock (D-4), answer window from question end (D-5), a write outlives the tool call (D-6), say what will be written (D-7), replace only when asked (D-8), phone content recognised by origin (D-9), three power states (D-10), a street address beats an online link (D-11), one clear place match is enough (D-12), the event detail projection is applied once (D-13), start-of-drive waits for the phone (D-14), parking noticed while the car can talk (D-15), deliberate voice answering of calls (D-16)
- **Bench / lab** — debug-only on-emulator test rig (`app/src/debug/kotlin/com/bydmate/app/bench/`, `scripts/lab/lab.ps1`): installs both apps on one emulator, injects fake car signals through the same hooks the real car uses, and runs eleven named scenarios; a debug build acts as a bench only after the lab arms it, and bench code never ships in a release APK (`scripts/lab/verify-release.ps1`). All eleven passed on 2026-12-25; what the lab cannot simulate and what is still to be done is in `docs/TESTING.md`. Emulator results are not a G5-G8 car pass.
- **Phone content policy** — the single origin-based rule for phone data: every trigger/entity/phrase/route built from calendar, message, call or phone-contact data carries an origin mark (`assistant/core/ContentOrigin.kt`, `PhoneContentPolicy.kt`); marked content is never persisted (transcripts, journal, digests, phrase cache, route plans) and reaches the model only in untrusted blocks (D-9)
- **Notification strip** — the second, small overlay surface (`ui/assistant/strip/`): message (Play/Dismiss) and missed-call (Call back) strips with sender only, never message text; owned by the notifier (AV-02 amendment)
- **Info card** — a native-template card in the single `ui/assistant` card window (entity/list/confirmation/info), shown by card tools, the default-card policy, or the sensitive-action gate; visible time is the "Card time" setting (default 15 s, +10 s for lists/confirmations); cards never scroll and never take focus (AV-02, AV-12)
- **Route facts** — live Google Maps destination/remaining time/remaining distance/arrival reported to the assistant (`navdata/NavRouteFacts.kt`, language words table-driven EN/RU/NL in `navdata/NavLanguageWords.kt`); facts expire after 90 s (`ROUTE_FACTS_TIMEOUT_MS`), distinct from the tracked route's 4 h freshness (`NavigationStateStore.MAX_ROUTE_AGE_MS`); unknown fields are omitted, never fabricated (INV-308) — `route_status` and `<context route>` share one destination resolver (`assistant/services/RouteDestinationResolution.kt`): plan → live fact → omitted, with `destination_known:false` + reason when nothing is known
- **Navigator text capture** — opt-in, off-by-default 15-minute in-memory capture of Google Maps navigation texts (`navdata/NavigatorTextCapture.kt`, ≤200 entries) for the local diagnostic dump only; never persisted or sent; exists to learn what the navigator exposes (incl. real NL strings)
- **Route plan** — the tracked ordered stop list behind an app-started route (`NavigationStateStore`: `currentTarget` + `remainingStops` ending in the final destination, persisted app-privately, every mutation under the shared `RoutePlanLock` mutex); Google Maps multi-stop runs as `legs` (sequential single-destination guidance, advancing leg by leg only on a positive signal plus proximity — including near route facts remembered per leg, since notification removal clears the live facts) or `native` (directions preview + Start press, passed stops dropped by `NativeStopProgress` on proximity or the arrival maneuver under an arrival hold, confirmation by hub-a11y or notification-only route facts via `NavGuidanceEvidence`) under `google_multistop_mode`, never sending `waypoints` with `dir_action=navigate` (D2.1, ADR-018; contract in `docs/features/ASSISTANT.md`)
- **Multiple matches** — a lookup result carrying refs plus labels (`multiple`, no screen, no dial) resolved later by ref/selection or an explicit `show_list` card (ADR-015 kept, ADR-016); with cards off, options named in the spoken reply are recorded as list items so a voice pick satisfies the two-step gate (AV-04)
- **OpenCode Go slot** — the fourth fixed LLM connection (`opencode_go`, ADR-017): every eligible catalog model routed natively by wire protocol (`agent/LlmWireProtocol.kt`: chat-completions, responses, messages, generate-content), session carried in the `x-opencode-session` header, never the default primary; no STT/TTS/search
- **Chirp 3: HD** — a `chirp` online TTS source over Cloud Text-to-Speech REST (`text:synthesize`) on the existing Google key, one request per message (ADR-017, hidden/disabled); no Chirp voices for KK/UZ
- **TTFA** — time-to-first-audio per reply (`TtsLatencyStats`, ADR-017): first-chunk and first-audio-written offsets from the message's single request, logged per reply and summarized (count/p50/p90) in diagnostics
- **Online TTS failure policy** — single-request, no clause splitting (ADR-019): an unheard failure retries once on the same provider (never setup errors) then speaks the whole message locally; a heard/mid-stream failure aborts the remainder with one PARTIAL report, no retry/resume/local restart
- **Session transcript** — redacted debug record of one conversation chain (`assistant/core/SessionTranscript.kt`): ring of the last 10 chains in `filesDir/session_transcripts.json` (schema v1), chain follows the `assistant_idle_minutes` idle timeout (compaction stays in-chain), personal data masked at record time, JSON export to Downloads from Settings → Assistant → Additional → Session transcripts
- **Card image ref** — opaque in-memory handle (`i<n>`, `assistant/cards/ImageRefStore.kt`) for a `web_search` image result; raw URLs never reach the model; images render in a fixed slot on Info/Entity cards only, fetched/decoded in memory (`ui/assistant/CardImage.kt`)
- **Card placement** — preferred position of assistant cards (`assistant_card_position`: BELOW default/ABOVE/LEFT/RIGHT, not model-facing); placement falls back preferred → BELOW → ABOVE → LEFT → RIGHT with safe-area clamping (`ui/assistant/CardGeometry.kt`, `ui/overlay/OverlayClamp.kt`); the listening pill position (`orb_x_abs`/`orb_y`) and in-memory card drag are likewise clamped and never model-facing

## Where to start

1. `README.md` — features, installation, split screen, voice agent
2. `docs/ARCHITECTURE.md` — entry points, packages, data flow, car bridge
3. `docs/TESTING.md` — CI gates, commands, baselines, environment quirks
4. `CHANGELOG.md` — what changed between versions
5. `docs/VOICE_COMMANDS.md` — offline voice commands
6. `app/src/main/kotlin/com/bydmate/app/split/` — split screen: `SplitPreferences`, `SplitSessionManager`, the pill and menu (`docs/features/SPLIT_SCREEN.md` is the contract)
7. `docs/FORK_SYNC.md` — fork maintenance: upstream sync, signed release, signing key
