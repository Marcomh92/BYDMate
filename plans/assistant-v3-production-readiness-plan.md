# Execution plan — Assistant v3: production readiness

Status: PLANNED, revision 1. Nothing in this plan is implemented yet. Date: 2026-12-24.

**What this is.** Assistant v3 (phone link, calendar, reminders, messages, calls, proactive features) is complete as code: it builds, its tests pass, and its structure is sound. It isn't ready for daily use. A review of the code, plus a first run of both real apps together, found defects that stop most v3 features from working on a normal drive. This plan closes them, adds the test tools that would have caught them, and takes the app through its car gates to a signed release.

**This plan stands alone.**
- It lists every finding and every unit of work (Sections 6 to 10) and every gate (Section 9).
- `plans/assistant-v3-personal-assistant-execution-plan.md` stays the design reference, cited as "V3 §n". Its invariants AV-01..AV-22 and golden scenarios S31–S80 stay in force.
- The contract, BYDMate Link Protocol v1.0 (`docs/LINK_PROTOCOL.md`, SHA-256 `d397cf5cb6d7a157c979b6dc9f0efb796066ac11f8c729b981f88426f30089f3`), **doesn't change**. It is cited as LP.1–LP.14. No finding needs a contract change. If one turns out to, stop and tell the user: both projects must change together (LP.13).
- Where this plan and V3 differ, this plan wins. Section 3 lists the V3 rules it corrects. Where either differs from the contract, the contract wins.

**How to use it.**
- Units have IDs `W-nn`. A delegation names this file and the unit ID; it doesn't restate the unit.
- Findings keep their review IDs (`LNK`, `IOP`, `HAR`, `CAL`, `REM`, `MSG`, `CLL`, `PRO`, `SET`, `TST`, `OPN`, `LIVE`). Each one is described once, in the unit that fixes it. Appendix A maps every ID to its unit.
- A finding is closed only when its required behaviour works **and** the test named for it exists and failed before the fix.
- `A/` stands for `app/src/main/kotlin/com/bydmate/app/`, `T/` for `app/src/test/kotlin/com/bydmate/app/`.
- Line numbers are from the code as reviewed. They drift; search for the symbol.

---

## 0. Summary

**What works** (seen running or re-run in this review):
- The full unit suite on the staged tree: 12,993 tests, 19 failures, 3 skipped. The 19 are the known Windows set (BUG-004), as the implementing agent reported.
- `assembleDebug`, `detekt` and the minified `assembleRelease` succeed.
- The car app and the real BYDMate Link app talk to each other. On one emulator, over the debug TCP transport, they paired (same code on both sides), connected, exchanged all seven capabilities, and delivered calendars and events. After a simulated ignition the link came up in 0.6 s. A real SMS and a real missed call produced the right strips. This was the first time the two apps ever ran together.

**What doesn't**, in the order a driver would notice:

| Problem | Effect for the driver |
|---|---|
| Anything the assistant wants to say by itself waits for as long as a navigation route is active (HAR-01) | No reminders, no "Reply?", no proactive alerts while navigating |
| The incoming-call announcement is cut off by the listening session it opens (CLL-01) | The phone rings, the car says nothing, and a stray "ja" can answer |
| A park reminder normally fires only after the car is off (REM-01) | "Remind me when I park" is spoken on the next drive |
| Switching Messages or Calls off only hides the tools (SET-01, SET-03; seen live) | Strips and sender names still appear |
| "Tomorrow" also returns today; addresses are cut to 40 characters (CAL-01, CAL-02) | Wrong agenda, wrong or failed navigation |
| Confirmations don't mention "every week" or "the whole series" (CAL-03) | One "ja" can delete a whole series |
| The morning briefing runs before the phone has connected (PRO-01) | A briefing without appointments or messages |
| Pairing fails when the phone confirms first (LNK-2; seen live), and one failed attempt can stop reconnecting for the whole drive (LNK-1) | "Not connected", no explanation |
| A slow send is reported as a failure (CAL-09, MSG-04) | The message or appointment is made twice |

**Why the tests didn't see it.** Golden tests script the model, mark proposals as shown by hand, replace the bridge and Stage with mocks, set the 10-minute gap to 0, and use a fake phone built from the car's own codecs. Nothing ran the real start sequence, the real phone app, or Dutch.

**The way there:**
1. **Foundations** (W-01 to W-05): a bench mode and lab, a strict fake phone, a start-up test, the shared rules, the words.
2. **Fixes** (W-06 to W-18), in parallel lanes.
3. **Proof** (W-19 to W-24): scenarios, Dutch, evals, screenshots, bench run, review. Everything up to here works offline, without keys, car or phone.
4. **Car and phone** (W-25, gates G5 to G8): run by the user.
5. **Release** (W-26).

---

## 1. Goals and non-goals

**Goals**
- **PG1.** On a normal drive with navigation running, every reminder, message prompt and enabled proactive alert is spoken at a useful moment, or visibly kept for later. None is lost silently.
- **PG2.** Nothing is sent, created, changed or deleted unless the driver was told exactly what would happen. Nothing happens twice.
- **PG3.** An off switch means off: nothing fetched, kept, shown, spoken or sent to a model.
- **PG4.** After pairing once, the link comes up by itself on every drive, and says why when it doesn't.
- **PG5.** The assistant never talks into a phone call, never listens to one, and never answers one by accident.
- **PG6.** Dutch works as well as English for everything spoken, heard or dictated.
- **PG7.** A green test run means the feature works. Anything only a car, phone or paid model can prove is listed as open until it has been run.

**Non-goals**
- No contract change, no new production dependency, no new assistant tool, no new capability.
- No Dutch user interface (Section 4, O-6), and no automation triggers P10-U5/P10-T2 (O-5).
- No change to targetSdk 29, and no regeneration of the detekt or lint baselines.
- No fix for older problems outside v3's paths, except the ones listed in W-20.

---

## 2. Baseline

**State of the code.** All of v3 is staged and uncommitted on `main` at `74ad1ad3f8935ef652815ef4bd1127c554f96942`: 430 files, 79,787 insertions, 747 deletions. The git index is the only copy.

> **Before any work:** never run `stash`, `checkout`, `restore`, `reset` or `clean` on this tree. Ask the user to commit the staged work, or to approve a commit, before W-01 starts, so every fix can be reviewed as its own diff.

**Commands** (Windows, Git Bash for Gradle):

```powershell
$env:JAVA_HOME = 'C:\Users\marco\.jdks\jbr-21.0.11'
$env:ANDROID_HOME = 'C:\Users\marco\AppData\Local\Android\Sdk'
bash ./gradlew :app:testDebugUnitTest --tests "<Class>"        # one class
bash ./gradlew :app:testDebugUnitTest :app:detekt :app:lintDebug
bash ./gradlew :buildSrc:test                                  # separate suite
bash ./gradlew :app:assembleDebug
bash ./gradlew :app:assembleRelease                            # needs keystore.properties
```

- There is no `gradlew.bat`. Calling it does nothing and still returns exit code 0.
- Expected result of the full suite: exactly the 19 BUG-004 failures. Compare by class name, not by count.
- Gradle plus several emulators can exhaust Windows commit memory and kill an emulator. Check the free commit size first, and stop only daemons and emulators you started.

**What the live run did and didn't show.** One Android 14 emulator ran both apps. It needed two changes in a throwaway copy, now deleted: a fake ignition signal, and a different audio stream for the chime (LIVE-1).

| Seen live | Not exercised |
|---|---|
| Pairing, reconnect, capabilities, calendar reads, SMS strip, missed-call strip | Any model turn, any speech, any send or calendar write |
| LNK-2, SET-01 and SET-03 reproduced | Real Bluetooth, Android 10, real car signals |

Everything else in this plan comes from reading code. Three confidence marks are used:
- **[live]** reproduced on the emulator.
- **[confirmed]** traced by a reviewer and checked again in the code by the lead.
- No mark: traced by one reviewer. The failing test comes first; if it passes without a fix, record the finding as refuted in Appendix A instead of "fixing" it.

---

## 3. Corrected design rules

These rules replace or sharpen V3. Several findings come from V3's own wording, so changing only the code would bring them back.

- **D-1 Off means off.** (V3 §4.13.) With "Use the phone for calendar / messages / calls" or "Messages" off, that content isn't fetched, held, shown, spoken, put in context or events, or used by proactive features or reminders. Switching off takes effect at once and clears what is held. Time reminders the driver made keep working from the car's own table.
- **D-2 Navigation holds speech only while a prompt is playing.** (V3 §4.8.3 called `NavGuidanceHub.isActiveNow` a "second signal". It is true for the whole route, so it is removed.) The hold is: guidance audio playing, plus 1 s. No single hold for navigation lasts longer than 20 s for any item. If the car can't detect prompt playback (G5), there is no navigation hold at all, apart from the existing rule for a maneuver closer than 200 m.
- **D-3 The gap defers.** (V3 §4.8.3–4.8.4.) An item inside the 10-minute gap waits until the gap ends or the item expires. "Leave in 10 minutes" and "Time to leave" for the same event count as one alert and don't block each other. Only the per-drive maximum drops items.
- **D-4 One clock per question.** Phone timestamps are compared with the phone-aligned clock (`LinkClockSync.phoneNowMs()`). Durations use elapsed real time, including deep sleep. Calendar times are shown, spoken and sent to the model in the phone's time zone everywhere, cards included.
- **D-5 The answer window.** (AV-17 d.) For every v3 proposal, with or without a card, the window starts when the question has finished playing. What counts is when the driver's answer **started**, not when the `confirm` tool runs. A typed answer has no 15 s limit, only the proposal's own expiry.
- **D-6 A write outlives the tool call.** (V3 §4.3.4.) The link waits up to 10 s for calendar writes and replies and 22 s for an SMS, while `confirm` has 8 s and a whole turn 20 s. So a write runs in its own job. If it isn't settled when the tool's time is up, `confirm` returns `pending`: "It's being sent; don't repeat it; the app will report the result." The real result then settles the proposal. Success updates the card and adds an event. Failure or `outcome_unknown` is spoken once. No write ever reaches the model as a generic timeout.
- **D-7 Say what will be written.** (AV-17.) The spoken question and the card state the repeat rule, "only this one" or "the whole series", and for a change the current title plus each changed field.
- **D-8 A new question replaces an old one only when it is asked.** Registering an app offer doesn't supersede the driver's open proposal. While one is waiting for an answer, app offers wait. After a failed write, a fresh yes is needed. After `outcome_unknown`, a retry keeps the same `op_key`.
- **D-9 Phone content is recognised by where it came from, not by a list of names.** (AV-16, V3 §4.10.) Every trigger, event, entity, phrase or route built from calendar, message, call or phone-contact data carries a mark. Marked content never reaches a persisted store: transcript, journal, earlier-today, digest, phrase cache, route plan. Third-party text goes only into untrusted blocks and taints the turn and the turn after it.
- **D-10 Three power states.** (V3 §4.8.6.) On, off and unknown. Unknown doesn't block the link or pairing, and doesn't count as off. Missing `powerState` falls back to the same motion evidence `TrackingService` uses. A gap in samples longer than 2 hours counts as off, then on. READY dropping while the power stays on isn't a new drive.
- **D-11 A street address beats an online link.** (V3 §4.4.4.) An event is "online" only when its location is empty or is itself just a meeting link or marker.
- **D-12 One clear match is good enough.** (V3 §4.4.4 "not approximate".) See O-2.
- **D-13 Detail level is applied once.** (V3 §4.13.) One projection of an event by its calendar's detail level feeds context, tools, conflicts, briefing, proactive alerts, navigation labels and cards. `busy` shows only "Busy" and the time; `time and place` hides the title.
- **D-14 Start-of-drive items wait for the phone.** (V3 §4.9.1–4.9.2.) If a phone is paired and the item needs phone data, it waits for the first refresh after the link connects, at most 60 s. Then it goes ahead with what is there. The at-start leave check runs when the first calendar data of the drive arrives, even later.
- **D-15 Parking is noticed while the car can still talk.** (V3 §4.5.3.) A park reminder fires when gear P is followed by READY going off, or after 60 s in P, whichever comes first. If speech is no longer possible it is kept and introduced as an earlier reminder on the next start.
- **D-16 Answering a call by voice is deliberate.** (V3 §4.7.3.) See W-15. Only while the phone rings and no other call is active; only after the announcement has finished; only explicit answer and decline phrases or a bare yes or no. Anything else is ignored without starting a turn.

---

## 4. Decisions for the user

None of these blocks work. The default applies unless the user says otherwise.

| ID | Question | Default and reason |
|---|---|---|
| O-1 | Is "Answer by voice" on for new installs? | **Off** until G5 passes, then on. Announcing the caller stays on. V3 has both on, but nobody has tested whether speech is audible over this car's ringtone. |
| O-2 | When may the app trust a place found from an appointment's location? | One unambiguous match for the full text: a house number, or a single named venue in the right town. Today venues never qualify, so "restaurant X, street 3" gives no leave time. |
| O-3 | May an appointment's address be saved when you navigate to it? | No title and no address. Only the coordinates are kept, so the route survives a restart. The label then reads "Appointment". |
| O-4 | Should "running late" also work for routes started in Maps or Android Auto? | Yes, while the feature is on: when the car is clearly heading for the appointment, using at most one traffic request every 10 minutes. |
| O-5 | Build the skipped automation triggers (car start, approach, park as rule triggers)? | No. Not needed for v3. |
| O-6 | Dutch user interface? | No. Speech and recognition are Dutch; screens stay English or Russian. |
| O-7 | Which model does the paid eval (G7) use? | Only the model you drive with. A second model is optional. |

---

## 5. Ground rules

V3 §6.0 applies (delegation, project rules, privacy in tests, commits). In addition:

- **Test first.** For each finding, `test-creator` writes the named test and shows it failing. `code-implementer` then fixes it. Implementers don't write tests.
- **No mock at the seam under test.** A test for something spoken, asked or tapped runs the real bridge, Stage and initiative engine, with a fake `TtsEngine` that behaves like the real one: stopping it drops queued speech. Clocks move. The gap and hold values are the production defaults.
- **Dutch.** Every test of words the driver hears or says has a Dutch case with natural phrasing.
- **GitNexus is disabled for this project.** Skip its steps.
- **English** in code and new docs. User-facing strings exist in `values/` (Russian, source of truth, PAT-005) and `values-en/`. Phrase catalogs cover all 12 voice languages.
- **Shared files have one owner at a time:**

| File | Order |
|---|---|
| `assistant/core/AssistantSettings.kt`, `phonelink/LinkFirstExchange.kt` | W-04, then W-07 |
| `voice/AssistantPhraseText.kt`, `assistant/stage/PhraseCatalog.kt`, `assistant/voice/AnswerMatcher.kt` | W-05 only |
| `assistant/initiative/*`, `assistant/signals/IgnitionSource.kt`, `AudioActivityPort.kt` | W-08 only |
| `assistant/safety/*`, `ConfirmTool.kt`, `CardActionRunner.kt`, `core/TurnRunner.kt` | W-09 only |
| `assistant/voice/AssistantVoiceBridge.kt`, `voice/VoiceController.kt`, `assistant/stage/Stage.kt` | W-09, then W-15, then W-14 |
| `assistant/services/CalendarService.kt`, `entities/Entity.kt`, `entities/ModelViews.kt`, `core/ContextAssembler.kt` | W-04, then W-10, then W-11 |
| `phonelink/FakePhoneSource.kt`, `T/phonelink/FakePhoneServer.kt` | W-02 only |
| `voice/online/TtsRouter.kt`, `core/PhoneContentPolicy.kt` | W-17 only |
| `cards/ConfirmationCardFactory.kt`, `cards/EntityCardFactory.kt` | W-11, then W-18 |

**Order and lanes**

```text
Phase 1   W-01  W-02  W-03  W-04  W-05        (parallel, except W-04 needs W-03's smoke test)
Phase 2   lane A: W-08 -> W-12 -> W-13,  W-08 -> W-16
          lane B: W-09 -> W-15 -> W-14        (W-14 also needs W-08)
          lane C: W-06 -> W-07
          lane D: W-10 -> W-11
          then:   W-17 -> W-18                (both touch files of every lane)
          any time after W-01: W-25
Phase 3   W-19, W-20, W-21 -> W-22 -> W-23 -> W-24
Phase 4   G5 -> G6 -> G8;  G7 any time after W-19
Phase 5   W-26
```

---

## 6. Phase 1 — Foundations

### W-01 Bench mode and lab

**Why.** v3 can't be run without a car. The debug TCP option exists but can't be used, and `powered` never becomes true without vehicle data. Every phase after this needs the bench.

**Findings**
- **LNK-9 (Medium) [confirmed]** Pairing lists only bonded Bluetooth devices (`A/ui/settings/SettingsPhoneLink.kt:538-554`), `connectedHint` is false without an adapter (`A/phonelink/LinkBluetooth.kt:118`), and connecting needs ignition (`A/phonelink/LinkConnectionManager.kt:450-455`). *Required:* in a debug build with TCP on, pairing and connecting need no bonded device, Bluetooth hint or ignition.
- **LIVE-1 (Low on the car, blocks the bench) [live]** The first chime killed the app on Android 14: `ToneGenerator` on the BYD "Voice" stream (17) crashes natively with SIGFPE when that stream doesn't exist, and `runCatching` can't catch it (`A/voice/VoiceEarcon.kt`, `toneGenerator`). Earlier tones on this stream worked on the car. *Required:* the stream is checked before a `ToneGenerator` is created on it; without it, the music stream is used. *Test:* bench run on an emulator plus a unit test of the stream choice.

**Build**
- In `app/src/debug` only: a broadcast receiver for fake car signals (power state, gear, speed, state of charge, driver belt, GPS position, navigation facts, a "navigation prompt playing" flag, sleep gap). They go through the same loop snapshot and GPS hook the real car uses, not around them. Debug-only commands for pairing over TCP (list, start, confirm), and for dumping state without content (link status, holds, queue, last initiative decisions).
- A scripted speech engine and a scripted recognizer for debug builds, so announcements and spoken answers run without keys: speech lasts a realistic time and is logged; the recognizer returns a line given by broadcast.
- `scripts/lab/`: one PowerShell script that installs both apps and runs named scenarios with pass or fail. Follow the shape of the phone project's `scripts/lab/lab.ps1`. Start with `pair-car-first`, `pair-phone-first`, `reconnect`, `sms-strip`, `missed-call`, `incoming-call`, `switch-off`.
- `docs/TESTING.md` gets the setup. Learned in this review: start the emulator with enough memory (3 GB); the phone app refuses to pair while Bluetooth is broken, so keep its virtual radio on, and give the emulator its own `LOCALAPPDATA`/`TEMP` if another emulator lab is running; turn the phone's heads-up notifications off, because on a shared screen they cover the strip.

**Acceptance.** The seven scenarios run from one command on a clean emulator. `pair-phone-first` and `switch-off` fail until W-06 and W-04 are done. The release APK contains none of the bench classes (checked in the APK).

### W-02 A fake phone that follows the contract

- **IOP-03 (Medium)** `T/phonelink/FakePhoneServer.kt` is built from the car's own codecs, enforces no session rules, and answers `{}` to most operations, so a wire mistake on the car side is mirrored by the fake. *Required:* transcripts produced by the phone project's real protocol engine (pairing, handshake, and one request and response per LP.9 operation) are checked in as test resources and replayed against the car code, with a note on how to regenerate them. No build dependency between the projects.
- **TST-6 (High)** Nothing tests `LinkPairingManager` or `SettingsPhoneLinkViewModel`; `SmsCodecs`, `ContactsCodecs` and `LinkRrule` are referenced by no test; only calendar reads go through a session. *Required:* one request/response test per LP.9 operation through a real session, plus pairing accept, reject, timeout, disconnect and "phone confirms first".
- **Strictness.** `A/phonelink/FakePhoneSource.kt` and `FakePhoneServer` reject what LP.9 rejects: `tz` on a repeating event, a series moved to another day, a wrong `instance_begin_ms`, unsupported repeat rules, more than 8 outstanding requests, a missing hello. They return the phone's real `detail.reason` values. REM-02 passed the suite only because the fake accepted `tz`.

**Acceptance.** The strict fake makes REM-02's test fail before its fix. Every LP.9 operation has a test.

### W-03 Safe start, and a test that the app starts

- **LNK-12 (Low likelihood, severe effect)** v3 singletons are injected inside `super.onCreate()`, before the crash handler and outside `runCatching` (`A/BYDMateApp.kt:86-100,122,143,198-227`). One exception there makes the whole app crash at every start, trip recording included, without a crash record. *Required:* v3 services are created lazily after the crash handler is installed. A failing one is logged to the crash log and the voice journal, and everything else keeps running. *Test:* a throwing provider; the app starts and trip recording runs.
- **TST-5 (High)** No test runs `BYDMateApp.onCreate`, the Hilt graph, `CarSignalsFeed`, `CapabilityAvailabilityResolver`, or any `start()`. *Required:* a Robolectric test with `@Config(application = BYDMateApp::class)` (no new dependency) that starts the real graph, replaces only the hardware edges, then pushes one fake car signal, one `calls.state` and one `messages.posted` and sees the observable effect of each. Unit tests for `CarSignalsFeed`, the resolver and `TripCompanion`'s live-trip reader. The proactive golden uses the production feature gate from `A/di/AssistantV3InitiativeModule.kt`, not a copy.
- **Start-up cost** (unconfirmed): the application now builds the assistant graph on the main thread, also for processes started only by a receiver. Log the `onCreate` duration to the diagnostics; judge it at G5.

### W-04 Shared rules in code

One small, tested home for each rule that several features got wrong separately. This unit also connects them.

- **Off switches (D-1).** One policy object answers "may phone calendar / messages / calls be used now", as a flow, so switching off clears at once.
  - **SET-01 / MSG-02 (Blocker) [live]** `messagesEnabled` and `linkUseMessages` are read only by `A/assistant/services/CapabilityAvailabilityResolver.kt:47-50`. Strips, chime, auto-read, backlog, `<context unread>` and events continue (`A/assistant/services/MessagesService.kt:118-142,351-378,444-497`; `A/phonelink/LinkFirstExchange.kt:110-118`).
  - **SET-02 (High)** With calendar off, the cache is still refreshed (`LinkFirstExchange.kt:72`), and `<context next>` (`A/assistant/core/ContextAssembler.kt:371-398`), the briefing and leave alerts still use titles and places.
  - **SET-03 / CLL-14 (High) [live]** `link_use_calls` is ignored by the announcement and the missed-call strip (`A/assistant/services/IncomingCallAnnouncer.kt:186-199,282-304`) and by call events (`CallControlService.kt:171-172`). Knowing *that* a call is active stays allowed, without name or number, so the assistant keeps quiet during calls.
  - *Tests:* for each switch: push content, assert no strip, chime, speech, event, context or request; switch off while content is held, assert it is gone.
- **Clock and zone (D-4).** One injected phone-aligned clock and one calendar zone.
  - **LNK-7 / MSG-06 (High)** The 2-hour rule, "keep unread for" and the last-off check compare phone times with the car clock (`A/phonelink/LinkContentGate.kt:38,75-77`; `MessagesService.kt:96,335,347,422,906-915`). With the car's clock ahead, messages vanish, Play does nothing, or new messages count as already played. *Test:* offsets of +10 min, +2 h, +3 h and −3 h.
  - **CAL-16 (Medium)** Cards use the car's zone, frozen at class load (`A/assistant/cards/EntityCardFactory.kt:372-375`, `ConfirmationCardFactory.kt:396-398`); so does `<context time/next/leave>` (`ContextAssembler.kt:235,249-254`). *Test:* phone in Europe/Amsterdam, JVM default Asia/Shanghai.
  - **PRO-17 (Low)** The trip companion reads the zone once, before the phone connects (`A/di/AssistantV3TripCompanionModule.kt:68`). Pass a supplier.
- **Event projection (D-13).**
  - **CAL-04 / SET-04 (High)** The detail level is applied only in `CalendarTool.kt:120,141`. Titles and addresses of "busy" calendars still reach `<context next>`, conflict results (`CalendarWriteSupport.kt:325-333`), change and delete summaries, the briefing (`BriefingComposer.kt:529-561`) and `navigate` results (`DestinationResolver.kt:160`). *Test:* a sentinel title in a busy calendar appears on no model-facing, spoken or shown surface.
  - **SET-19 (Low)** Hiding a calendar updates `<context next>` at once (`CalendarService.kt:101-113,283-299`).
- **Whose event is it.**
  - **CAL-05 (High) [confirmed]** `Entity.Event.isThirdParty` needs an organizer *name* or a named attendee, and `isOwnEvent` is true when `attendees` is empty (`A/assistant/entities/Entity.kt:238-244`). The phone omits the name for email-only people, so an outside invitation counts as the driver's own trusted text. *Required:* third party whenever the organizer isn't the driver, whatever names are present; uses `attendeeCount` and `self_status`. *Test:* `organizer={self:false}`, no names, `attendeeCount=1`.

**Acceptance.** The bench scenario `switch-off` passes. No v3 class outside this unit's clock reads `System.currentTimeMillis()` to judge a phone timestamp (architecture test).

### W-05 The words, in 12 languages

Only catalogs and the matcher change here; other units consume them.

- **PRO-07 / SET-06 / OPN-6 (High) [confirmed]** Weather conditions, gusts and ice are English in every language except partly Russian (`A/agent/WeatherClient.kt:262-265`; `A/assistant/services/TripCompanion.kt:745-746`): "In Utrecht wordt heavy rain verwacht." *Required:* catalog words for every notable condition. *Test:* each language and condition contains no English fallback.
- **CLL-08 / SET-15 (High)** The ringing vocabulary accepts too much (`klopt`, `prima`, `graag`, `oké`, `fout`, `right`, `sure`, `genau`, `хорошо`) and misses normal Dutch (`A/voice/AssistantPhraseText.kt:603-610`, `A/assistant/voice/AnswerMatcher.kt:65-70`). *Required:* a separate ringing vocabulary, not the general yes/no list:
  - *Answer:* "ja", "opnemen", "neem op", "neem maar op", "ja, neem op", "neem hem op", "neem de telefoon op", "pak op", "ja graag", "beantwoorden", "ja ja".
  - *Decline:* "nee", "niet opnemen", "nee, niet opnemen", "weiger", "weiger maar", "druk maar weg", "wegdrukken", "niet nu", "ophangen", "nee nee".
  - *Neither:* a bare "oké", "prima", "klopt", "graag" or "doe maar".
  - The same care for the other languages. *Test:* a positive and a negative phrase list per language, Dutch and English in full.
- **SET-07 / CLL-18 (Medium)** "stil", "leise", "ruhig", "mute", "silence" are taken as "be quiet for the whole drive" at any time (`AssistantPhraseText.kt:169,521,609`; `IncomingCallAnnouncer.kt:145,276-280`); Kazakh "хабарлама" means "message". *Required:* outside an assistant question or announcement, only unambiguous phrases ("wees stil deze rit", "geen meldingen meer") are taken; single media words go to the agent. *Test:* idle "stil" starts a normal turn.
- **MSG-14 (Low)** One-time-code words match inside other words ("postcode 2015 AB"), and "123-456" isn't masked (`A/assistant/capabilities/messages/MessageTextCleanup.kt:28,66-71`). Whole words; split codes. *Test:* Dutch and English sentences.
- **MSG-21 (Low)** The Arabic "Reply?" ends in `؟`, which isn't recognised as a question (`A/assistant/initiative/Initiative.kt:115`), so no listening window opens. *Test:* the reply prompt is a question in all 12 languages.
- **SET-16 (Low)** Russian corrections: "Получено на телефоне" (means "received"), the weekday-reminder sentence, "Опаздываете" as a title (`values/strings_v3_settings.xml:20,192`, `strings_v3_reminders_ui.xml:38`).
- **New phrases other units need:** write pending, write failed, outcome unknown (D-6); phone needs attention (IOP-04); nothing to read aloud, it's on the phone (MSG-15); offline voice not downloaded (SET-12); closed today (PRO-18); minutes left (PRO-13); several earlier reminders (REM-09). Decimal comma where the language uses one ("1,5 uur").

---

## 7. Phase 2 — Fixes

### W-06 Link: connecting and pairing

- **LNK-1 (High) [confirmed]** `connectedHint` asks for the HEADSET and A2DP profiles, which are the phone's side; a car uses the client and sink side (`A/phonelink/LinkBluetooth.kt:116-131`). The answer is therefore probably "unknown", and after one failed attempt the manager turns unknown into "disconnected" and never retries until the phone reconnects (`LinkConnectionManager.kt:630-639,450-455`). *Required:* unknown stays unknown. Retries continue at 2, 5, 15, 30, then every 60 s, until Bluetooth reports the phone gone. A finished pairing or accepted hello marks the phone as present. *Test:* hint unknown, transport failing, no Bluetooth event: all retries happen.
- **LNK-2 (High) [live]** If the phone confirms first, the pairing reader is still blocked on the socket and swallows the phone's first handshake message (`LinkPairing.kt:182,216`; `ConnectionFrameReader.kt:63-66`; `LinkConnectionManager.kt:562`). Both sides say "paired", and the car drops to Disconnected and stays there. *Required:* one reader owns the connection from pairing through the handshake. *Test:* phone confirms first, then the car; connected on the same connection.
- **LNK-3 (High)** Connecting needs `powerState >= 1` (`A/assistant/signals/IgnitionSource.kt:152`; `LinkConnectionManager.kt:241-247,284-316,453`), but some firmwares don't report it (`A/service/TrackingService.kt:1174-1176`), and the first value after start is always false, which aborts the first attempt. *Required:* D-10. Pairing the driver starts always completes its handshake. *Test:* the production order of events (unknown, then on); `powerState = null` while driving. The `powered` signal itself is W-08's; agree on the three-state type first.
- **LNK-4 (Medium)** A failed or cancelled pairing drops the working link, and nothing reconnects it (`LinkConnectionManager.kt:206-218,345-348,478,596-602`). *Required:* the old pairing's connect schedule resumes. *Test:* connected, failed pairing, reconnected.
- **LNK-11 (Low)** Waiting for the Bluetooth permit counts against the 8 s contacts attempt (`A/agent/contacts/PbapContactsSource.kt:366-399`). Take the permit before starting the timer. *Test:* permit held 9 s, contacts still load.
- **LNK-13 (Low) and SET-10 (Medium)** "Reconnect" does nothing in the pair-again state; there is no "waiting for the phone" or "paired" message; leaving Settings can cancel the local half of unpairing (`SettingsPhoneLink.kt:173-179,311`; `LinkPairing.kt:143-145`); one tap unpairs (`:598-617`). *Required:* the button matches the state, waiting and success are shown, unpair asks first and runs in the link's own scope. *Test:* UI state tests.
- **Dead test path.** `LinkClient.sessionEnds` is never emitted in production, but the manager tests drive it. Remove it, and test the real `SessionEnded` path. Fix the reference to a non-existing `startLinkConnectionManager` in `A/di/PhoneLinkModule.kt:55`.
- **To settle at G5/G6:** whether a dropped BLE link also closes the session (`LinkConnectionManager.kt:336-343`), and whether a blocked Bluetooth write stalls the ping timeout (`LinkClient.kt:341-352`). For the second, a write watchdog that closes the connection is required now, with a test.

### W-07 Link: data, errors, diagnostics

- **LNK-5 / IOP-01 (High, privacy)** The capture settings the car last sent stay stored across unpairing, so a new phone or a reinstalled phone app never receives them and keeps its defaults: six apps, saved reply links on (`A/phonelink/LinkFirstExchange.kt:89-107`; `LinkPairingStore.kt:90-129`). Old capabilities, content and the write calendar also survive. *Required:* storing or deleting a pairing clears the snapshot, capabilities, link content and calendar choices; a setting the phone lists under `ignored` isn't recorded as applied. *Test:* real store: pair, exchange, unpair, pair with another phone id, `session.settings` is sent again.
- **LNK-6 / CLL-05 (High) [confirmed]** The last call state survives a dropped link and is applied again on reconnect (`LinkCallStateSource.kt:25-71`; `CallControlService.kt:154-161`; `IncomingCallAnnouncer.kt:158`). If the call ended meanwhile, reminders stay silent for up to 2 hours and the next call from that person isn't announced. *Required:* losing the session resets the call state for every consumer. *Test:* off-hook, disconnect, reconnect without a push: idle.
- **LNK-8 (Medium)** Link diagnostics are visible only in debug builds. *Required:* a bounded, content-free link log (state changes, reasons, timings) appears in the voice journal and the diagnostic export of a release build. The Phone link page shows the last reason in plain words. *Test:* a failed handshake leaves an entry.
- **LNK-10 (Low)** Clearing timers pause while the head unit sleeps (`LinkContentGate.kt:88-107`). *Required:* on wake, age is judged on elapsed real time before any content is used.
- **IOP-02 (Medium)** Contact numbers with non-breaking spaces or direction marks are refused, and one bad number fails the whole request (`A/phonelink/protocol/LinkText.kt:60-70`, `MessagesCodecs.kt:246-249`, `SmsCodecs.kt:35-37`). *Required:* strip Unicode spaces and format characters, prefer the phone's `e164`, and leave out numbers that are still invalid. *Test:* `+31\u00A06 1234 5678` and a number wrapped in direction marks.
- **IOP-04 (Low)** Every phone-side problem reads "The phone isn't connected" (`LinkRpc.kt:70-84`; `SendMessageTool.kt:554-555`; `MessageProposalHandler.kt:179`). *Required:* the hint follows `detail.reason`: notification access lost, no SIM, radio off, no session. *Test:* one per reason.
- **CAL-17 (Medium)** The phone's refusal reasons for calendar edits (`series_not_synced`, `series_has_exceptions`, `series_has_rdate`, `calendar_not_synced`) are dropped, because `FailedReason` doesn't know them (`A/phonelink/protocol/LinkEnvelope.kt:104-108`, `LinkRpc.kt:174-175`). *Required:* keep unknown and known reasons; each known one has a hint with the way out. *Test:* `update` answered with `series_has_exceptions`.
- **IOP-05 (Low)** The comment at `A/phonelink/LinkMessagesSource.kt:74` must read "at least one of name and numbers".

### W-08 Initiative engine and car signals

- **HAR-01 / MSG-01 (Blocker) [confirmed]** `isNavigationGuidancePlaying()` includes `NavGuidanceHub.isActiveNow()`, true for the whole route (`A/assistant/signals/AudioActivityPort.kt:45,51-52`; `A/di/AssistantV3InitiativeModule.kt:205`; `A/assistant/initiative/InitiativeEngine.kt:601,612-613`). It applies to Yandex routes and to Google Maps with the HUD feed on. *Required:* D-2. *Test:* the real audio port over an active hub with no prompt playing: a reminder, a "Reply?" and a running-late alert are each spoken within a few seconds.
- **PRO-02 (High) [confirmed]** Items inside the 10-minute gap are thrown away (`InitiativeEngine.kt:133-137,194-206,483-484`), so "Time to leave" is normally lost after "Leave in 10 minutes", and closing-time and weather alerts are lost after a briefing. *Required:* D-3. *Test:* production gap; lead then due; briefing then closing; closing plus weather. `T/assistant/testkit/P13Fakes.kt:94` stops using `gapMs = 0`.
- **HAR-03 (High) [confirmed]** A reminder that comes due during "Send it?" replaces the confirmation card and thereby cancels the proposal, because the voice-session reason is found first (`InitiativeEngine.kt:241-245,589-627`; `Stage.kt:592-608,1194-1198`). *Required:* a held card never replaces a visible list or confirmation, whatever the hold reason. *Test:* engine and Stage, confirmation visible, reminder submitted: "ja" still sends.
- **HAR-04 (High) [confirmed]** Holds are checked only before the turn starts. If the driver speaks while a briefing is being composed (up to 5 s), the briefing is spoken anyway and the driver's answer is dropped as stale (`A/assistant/initiative/SystemTurnDeliverer.kt:87-89,137-141`; `AssistantEngine.kt:105-106`; `Stage.kt:194-198,756-761`). *Required:* driver input cancels a running SYSTEM round, and holds are checked again right before speaking; the item goes back in the queue. *Test:* suspended composed round, then an utterance: the driver gets the answer.
- **HAR-08 (Medium) [confirmed]** Only the first item in the queue is looked at, so one read-out that can't be spoken blocks everything until the next start (`InitiativeEngine.kt:208,220-224,313`; `SystemTurnDeliverer.kt:212-214`). *Required:* a paused item doesn't block others; an unspeakable one is settled with a reason.
- **HAR-13 (Medium)** Decisions go to a trace nothing reads and that grows without limit (`InitiativeEngine.kt:55`; `core/TurnTrace.kt:449-455`). *Required:* a bounded, content-free log in the diagnostics: submitted, held with reason, delivered, dropped with reason.
- **HAR-14 (Low)** Optional items are dropped when the car goes off, and closing-time items when the route ends.
- **HAR-10 / PRO-12 (Medium), PRO-11 (Medium)** If the head unit sleeps within seconds of switching off, no "off" and no next "start" is seen (`A/assistant/signals/IgnitionSource.kt:161,176-190`). And READY dropping for a minute mid-drive counts as a new drive (`:229`; `BriefingComposer.kt:326-329`; `InitiativeEngine.kt:431-440`), which replays the briefing and forgets "be quiet". *Required:* D-10. *Tests:* two samples hours apart, both READY: one off, one start; READY off and on while powered: no start; one null sample mid-drive: no start.
- **Queue operations other units need:** cancel by key, re-check validity just before speaking, one pending item per key, "deliver as late". (REM-07, MSG-08, MSG-09, PRO-03, PRO-18.)

### W-09 Confirming, and the voice turn

- **HAR-02 (High) [confirmed]** The answer window starts when the proposal is registered, is extended only through a card, and is checked when the tool runs (`A/assistant/safety/ProposalRegistry.kt:318-323,441-443,511-512`; `AssistantVoiceBridge.kt:499-505`; `ConfirmTool.kt:102-107`). With cards off, a genuine "ja" is refused. *Required:* D-5. *Test:* cards off; 5 s model, 8 s speech, 5 s pause, 3 s model: done.
- **CAL-09 / MSG-04 (High) [confirmed]** See D-6 (`ConfirmTool.kt:91,125-128`; `A/phonelink/protocol/Limits.kt:82,93,97,102-104`; `A/assistant/tools/ToolResult.kt:77-80`). *Required:* D-6, for card taps too. *Tests:* a phone that answers after 9 s (calendar) and after 12 s (SMS), and one that never answers: one write, one `op_key`, no "timed out", the driver hears the result.
- **HAR-06 (High) [confirmed]** After a spoken yes the card stays with its button, because only `CONFIRMED` closes it, and a finished write is already `DONE` (`AssistantVoiceBridge.kt:826-842`; `ProposalRegistry.kt:376-379`). *Required:* the card closes, or shows the pending state, for every state after confirming.
- **HAR-07 (Medium)** The running-late monitor registers its offer while evaluating, which supersedes the driver's open question (`RunningLateMonitor.kt:324-330,461-489`; `ProposalRegistry.kt:447`). *Required:* D-8. W-16 uses the new call. *Test:* driver proposal open, monitor runs, "ja" sends the driver's message.
- **HAR-11 (Medium)** A failed write can be repeated minutes later without a new yes (`ProposalRegistry.kt:474-477`). *Required:* D-8.
- **HAR-09 / PRO-08 (High) [confirmed]** A briefing with invitation titles doesn't taint the next turn (`A/assistant/core/TurnRunner.kt:147,211-254,916`), and any SYSTEM turn clears the taint of the driver turn before it (`safety/MemoryWriteGuard.kt:47-50,61`). *Required:* SYSTEM turns don't move the taint window; untrusted trigger blocks taint the following turn. *Test:* tainted turn, SYSTEM turn, `remember`: blocked. Correct the test at `T/assistant/services/BriefingComposerTest.kt:320-323`, which claims this but checks something else.
- **MSG-12 (Medium)** With "Message text for the AI: always", injected text arrives in event lines and doesn't taint (`MessagesService.kt:499-516`; `ToolExecutor.kt:198`). *Required:* a turn whose events carry message text is tainted.
- **HAR-16 (Low)** A SYSTEM question disarms an older open confirmation, so "ja" can't answer the wrong one (`AssistantVoiceBridge.kt:652-658`).
- **TST-7 (High)** The confirm button was never tested: the only `CardActionRunner` in tests has no proposal handlers (`T/assistant/testkit/P2Harness.kt:466-475`), and goldens mark proposals as shown by hand (`T/assistant/golden/AssistantV3GoldenFixture.kt:410-416`). *Required:* the P2 harness wires the real handlers and Stage; tap tests for calendar, message and reminder, including double tap, tap plus voice, expired, cancelled.

### W-10 Calendar: reading and travel time

- **CAL-01 (Blocker) [confirmed]** Answers from the cache aren't limited to the requested window, so "morgen" includes today (`A/assistant/services/CalendarService.kt:333-371`). *Required:* exactly what `calendar.events` would return for that window (LP.8 matching; all-day by local date). *Test:* one event today, one tomorrow; also around midnight and for all-day events.
- **CAL-02 (Blocker) [confirmed]** Locations are cut to 40 characters and then used as the address (`A/assistant/capabilities/calendar/CalendarEventMapper.kt:93`; `core/ContextSanitizer.kt:17`; `CalendarService.kt:401`; `DestinationResolver.kt:159-163`). *Required:* the full location (up to 300 characters) is used for geocoding and routing; only displayed text is shortened. *Test:* a 70-character address reaches `navigate` and the leave-by lookup whole.
- **CAL-07 (High) [confirmed]** A meeting with an office address and a Teams link counts as online: no address, leave time or navigation (`CalendarLeaveByResolver.kt:104,237-243`; `DestinationResolver.kt:158`; `ModelViews.kt:245-249`; `Entity.kt:247`). *Required:* D-11. *Test:* `online=true` with a street address; location "Microsoft Teams Meeting"; "Kerkstraat 1; Teams Meeting".
- **CAL-10 (High)** Business results never count as a confident place (`GeocodeChain.kt:97-107,210,224-225,335-343`). *Required:* D-12 and O-2. *Test:* a single restaurant match accepted; two candidates or another town rejected.
- **CAL-15 (Medium)** Cached coordinates are reused after the location text changed (`CalendarService.kt:312-314,396-399,415-424`). Key them by location text.
- **CAL-12 (Medium)** All-day events get a leave time around 01:00 and use up the lookups (`CalendarService.kt:387-413,515-524`). They get neither.
- **CAL-13 (Medium)** A slow address lookup loses the whole agenda (`CalendarTool.kt:92,194`; `CalendarService.kt:216-230`). *Required:* travel time only within the time left; events always come back. *Test:* a travel port that hangs 10 s.
- **CAL-14 / PRO-16 (Medium)** Paid Google requests repeat every 10 minutes while driving, even with everything off, because the refresh interval equals the cache time and errors are retried (`CalendarService.kt:109-114,225,310-315`; `CalendarLeaveByResolver.kt:213`; `A/agent/place/PlaceTravelTime.kt:44-46`; `A/agent/poi/GoogleRoutesDetourClient.kt:78-85`). *Required:* refresh only when leave alerts, running late, the briefing or `<context next>` will use it; count attempts, not successes; keep a resolved place for as long as the event is cached; don't retry 4xx answers; keep the last leave time when a refresh fails. *Test:* request counts over six refresh cycles with everything off (0), with alerts on, and with 403 answers.
- **CAL-18 (Medium)** Results over several days show "Fri 09:30" without a date, and all-day items of all days come first and push meetings out (`ModelViews.kt:258-261`; `CalendarService.kt:523-524`). *Required:* add the date when the window spans more than a day; sort by day, all-day first within a day.
- **TST-10 (Medium)** "Call Jan from my two o'clock" can't work as designed: attendee refs exist but aren't shown (`ModelViews.kt:167-175`). *Required:* the detailed event view includes the attendee's contact ref. *Test:* S34 takes the ref from the tool result.
- **CAL-20, part 1 (Low)** Record `calendarChangedOnPhone` or remove it (`core/ConversationEvent.kt:126`); taint per result, not for every batch (`ToolExecutor.kt:74-80`); hold `RoutePlanLock` during launch only for event routes (`RouteStarter.kt:491-499`).
- **To settle on the phone (G6):** a calendar visible in the car but hidden on the phone is missing from the cache; calendar ids may change after an account is re-added, which would turn "busy" back into "full". *Required now:* an unknown calendar id on an account that had a restricted level starts as "busy", and settings says so.

### W-11 Calendar: writing

- **CAL-03 (Blocker) [confirmed]** Neither the question nor the card mentions a repeat rule, "whole series" or what changes (`CalendarWritePlanner.kt:73,290-296,370`; `CalendarWriteSupport.kt:347-369`; `A/assistant/cards/ConfirmationCardFactory.kt:161-168`). *Required:* D-7. *Test:* deleting one occurrence and deleting the series give different questions and cards; a daily series is named as daily; a rename shows both titles; a move shows old and new time.
- **CAL-08 (High) [confirmed]** Calendars with the same name ("Calendar") can never be chosen; the assistant keeps asking (`CalendarWriteSupport.kt:154-162`), and settings can't tell them apart (`A/ui/settings/SettingsAssistantCalendarPage.kt:306-321,364-369`). *Required:* distinct labels everywhere (for example "Calendar (Outlook)", "Calendar 2"), never an email address to the model. *Test:* two equal names, the flow ends in a selected calendar.
- **CAL-11 (Medium)** After a change, the event's ref is dead: "nee, toch elf uur" answers "no longer exists" (`CalendarWriteHandler.kt:54-63`; `CalendarWriteSupport.kt:253`). *Required:* a successful write updates the entity's id and start. *Test:* two moves in a row on one ref.
- **CAL-19 (Low)** All-day and "free" items count as conflicts (`CalendarWriteSupport.kt:316-319`). Only busy, timed ones do.
- **CAL-20, part 2 (Low)** A default calendar that disappeared is replaced after one question and stored; the proposal key and trace don't contain the title (`CalendarWritePlanner.kt:85`; `TurnTrace.kt:612`). A create that is retried after a restart: the retry key lives in memory only. Accept this, but say "check your calendar" when the app restarted with a write outstanding.
- **To settle on the phone (G6):** whether appointments made through Outlook-synced calendars reach the server. If not, the phone's setup guide and the car's calendar picker say so. U2 in the interop review: rules with `WKST` or `COUNT` can't be ended from the car; treat `WKST` as harmless when the interval is 1.

### W-12 Reminders: the engine

- **REM-01 (Blocker) [confirmed]** After parking, most drivers switch off within a minute. The reminder then fires at "off", when speech is already held (`A/data/automation/triggers/ParkDetector.kt:47,59-64,82`; `A/data/reminders/ReminderEngine.kt:404-425`; `IgnitionSource.kt:179-186`; `InitiativeEngine.kt:241-243,448-451,628-629`). It is also spoken next time as new instead of "earlier". *Required:* D-15. *Test:* the real signal order: drive, P, off after 10 s: spoken before power-off; if speech was impossible, "Earlier reminder" on the next start.
- **REM-03 (High) [confirmed]** The 7-day clean-up deletes reminders that fired but were never spoken (`A/data/local/dao/ReminderDao.kt:61`; `ReminderEngine.kt:613-617`). *Required:* pending ones are never purged. *Test:* pending, 8 days old: still announced.
- **REM-04 (High) [confirmed]** The card's reference is made when the reminder is submitted, but "Done" and "Later" look it up in the conversation at the time of the tap (`ReminderEngine.kt:287-298`; `cards/CardActionRunner.kt:168-186`; `data/reminders/ReminderRefs.kt:56-58`). After a night the tap fails or changes another reminder. *Required:* card actions carry the row's own id. *Test:* submit, expire the conversation, deliver with a second reminder present, tap: only the right one changes.
- **REM-05 (Medium)** Arming and "when I leave" accept inaccurate or old GPS positions (`ReminderEngine.kt:120,164-171,212-225,359-379`; `ReminderService.kt:121-141`). *Required:* only fixes better than 50 m and younger than 10 s arm, disarm or fire. *Test:* a track with one 700 m outlier.
- **REM-06 (Medium)** Route-based firing ignores arming and fires at an intermediate stop (`ReminderEngine.kt:188-198`; `ApproachDetector.kt:118-122`). *Required:* only when the current guidance target is that place, and the car has left it since the reminder was made.
- **REM-07 (Medium)** A cancelled, deleted or completed reminder that is already queued is still spoken (`ReminderService.kt:232-323`). *Required:* any such change cancels the queued item. *Test:* fire, hold, cancel, release: silence.
- **REM-08 (Medium)** "Later" is lost if the car is off ten minutes later, and mixes two clocks (`ReminderService.kt:282,295-300`; `ReminderEngine.kt:434,506-515,565-569`). *Required:* it stays pending until the next start; one clock.
- **REM-09 (Medium)** After a week without driving, a daily car-only reminder is announced seven times (`ReminderEngine.kt:507-508,530-554`). One announcement.
- **REM-10 (Medium)** Checking with the phone rewrites `updatedAt`, so finished reminders are never cleaned up and show a wrong "done" time (`ReminderDao.kt:51`; `ReminderEngine.kt:645-682`). *Required:* finished rows aren't refreshed. *Test:* done, two checks 8 days apart, purged.
- **REM-11 (Medium)** The phone check runs inside the one-second loop, so a slow link can make a due reminder skip (`ReminderEngine.kt:427-437,619-658`). Run it separately.
- **REM-12, engine part (Medium)** Repeat rules from the phone lose their interval, count and end date (`RecurrenceEvaluator.kt:123-134`; `ReminderEngine.kt:684-698`), so an ended series is still announced. *Required:* honour INTERVAL, COUNT and UNTIL; a rule the car can't evaluate relies on the phone's occurrences and is never simplified.
- **REM-14, REM-15 (Low)** Don't push finished car-only reminders to the phone (`ReminderDao.kt:48`). Apply the "leave" rule at start to the first good fix, not only to the position at 3 s (`ReminderEngine.kt:328,365`).
- **Unconfirmed, required now:** after pairing another phone, an old event id could point to someone's unrelated appointment. A pairing change (W-07) detaches time reminders from their phone events; they continue in the car and are written to the new phone on request. `settleDeliveries` takes its snapshot inside the lock (`:441-446`).

### W-13 Reminders: tab and backup

- **REM-02 (High) [confirmed]** Saving any change to a repeating time reminder fails, because the car sends `tz`, which LP.9 forbids for a series (`A/ui/automation/ReminderPhoneSync.kt:196-203`). *Required:* `tz` only for single events; a changed date on a series recreates it, after saying so. *Test:* against the strict fake (W-02).
- **REM-12, tab part (Medium)** A text-only edit rebuilds and overwrites the phone's repeat rule (`ReminderPhoneSync.kt:202`). Send the rule only when the driver changed it.
- **REM-13 (Medium)** The tab's edit, delete and replace paths have no tests. Add them.
- **REM-16 (Low)** Restoring settings from a backup made before v3 deletes all current reminders (`A/data/backup/BackupParts.kt:53`; `BackupDatabaseFiles.kt:84-95`). Keep the live table when the archive has none. *Test:* a version-25 archive with live reminders.
- **REM-17 (Low)** Car-only reminders are described as "phone calendar" (`ReminderTextFormat.kt:62`; `ReminderService.kt:63`). Derive it from the row; remove the unused `ReminderLabels`.
- **REM-18 (Low)** Reminders that fired but weren't spoken are visible nowhere (`ReminderDao.kt:42`; `ReminderSections.kt:25-29`), and the tab doesn't refresh itself. Show them as "waiting to be announced"; observe the table.
- **REM-19 (Low)** Retry keys live in the screen's memory and are reused for changed content (`ReminderPhoneSync.kt:68,101`). Store the key with the content it belongs to.
- **SET-11 (Medium)** Editing needs a typed ISO date, and the chips are 40 dp high (`A/ui/automation/ReminderEditDialog.kt:147-182,205,282,359,385`). *Required:* date and time steppers or pickers, touch targets at the project's car minimum, an explanation of how to make a reminder by voice in the empty state.

### W-14 Messages

W-04 covers the switches, W-08 "Reply?" during navigation, W-09 slow sends.

- **MSG-03 (High) [confirmed]** A message counts as played as soon as it is queued (`MessagesService.kt:243-249`). Play doesn't stop the assistant first, so the read-out can be cut off by a reply, or a running turn never finishes and loses its confirmation window (`A/ui/assistant/strip/Notifier.kt:113-126`; `Stage.kt:264,950-966,1042`). *Required:* Play interrupts the running turn cleanly; "played", the event, "mark as read" and "Reply?" follow only after the audio finished; an interrupted read-out stays unread. *Test:* Play while the model is thinking, and while it is speaking.
- **MSG-05 (High) [confirmed]** For someone with two mobile numbers the assistant asks which one forever, because `send_message` can't take the answer (`SendMessageTool.kt:120-127,380-388`). *Required:* the option can be passed back, as `call` does, without a full number. *Test:* choice, then `needs_confirmation`.
- **MSG-07 (Medium)** Ignored groups still appear and are read out for messages from before the connection (`MessagesService.kt:357-377,478-497`). Apply the group setting there too.
- **MSG-08 (Medium)** "Reply?" is asked even if the driver already answered or dismissed the message (`:291-310,611-625,648-660`). *Required:* re-check just before speaking; it expires 30 s after the read-out.
- **MSG-09 (Medium)** With auto-read, a burst repeats earlier messages (`:524-562`). One pending read-out per chat, built when it is spoken.
- **MSG-10 (Medium)** Full numbers of unknown senders reach the model, the digest and the trace (`:423,865-871`; `ContextSanitizer.kt:23`; `SendMessageTool.kt:409`; `Compactor.kt:241,303`; `TurnTrace.kt:613`). *Required:* masked in every model view and log; the strip and speech may use the full number. *Test:* SMS from an unknown number; scan every request for the digits.
- **MSG-11 (Medium)** Queued message events survive switching the car off and turn up in the next drive's first question (`A/assistant/AssistantEngine.kt:194-199`). Clear them with the rest.
- **MSG-13 (Low)** "Goed.Bel je?" is read as "een linkl je?" (`MessageTextCleanup.kt:23-25`). Require a boundary after the domain.
- **MSG-15 (Low) and SET-12 (Medium)** Play can do nothing without a word: an emoji-only message, or an offline voice that isn't downloaded (`MessagesService.kt:238-243,848`; `Stage.kt:676-685`; `A/voice/SherpaTtsEngine.kt:930-931`). *Required:* say so. The offline-voice switch offers the download and never silently falls back to an online voice.
- **MSG-16 (Low)** The strip disappears when the message was read on the phone or content is cleared (`Notifier.kt:108`). A busy group chimes at most once a minute (`:214-221`).
- **MSG-17 (Low)** `<context unread>` shows the newest chats, not the oldest (`MessagesService.kt:137-142`). **MSG-19 (Low)** While quiet, auto-read doesn't mark messages as played (`:565-572`). **MSG-20 (Low)** When a chat can't be replied to any more, offer a new message or SMS (`MessageProposalHandler.kt:109,178`).
- **MSG-18** needs no work (O-6: no Dutch interface).
- **Unconfirmed, required now:** no strip or chime while the car is off; the messages wait for the next start as earlier messages.

### W-15 Calls

Runs after W-09, because both change the bridge and the voice controller.

- **CLL-01 (Blocker) [confirmed]** The announcement is queued, then the answer window opens a voice session, and starting a session stops all speech (`IncomingCallAnnouncer.kt:197-198`; `AssistantVoiceBridge.kt:419-464`; `A/voice/VoiceController.kt:485-490,540`). The driver hears a beep and has an open microphone. If a session was already open, its question mode is lost when speech starts (`:629`). *Required:* the announcement plays to its end, then the window opens and stays in question mode. *Test:* the real bridge and controller with an engine whose `stop()` drops queued speech. The current golden mocks both.
- **CLL-02 (High) [confirmed]** Any other words while it rings go to the model and end the window for good (`AssistantVoiceBridge.kt:637-644`; `IncomingCallAnnouncer.kt:158,230-237`). *Required:* D-16: ignored, the window stays. *Test:* "wie is dat", then "neem op": answered.
- **CLL-03 (High) [confirmed]** A second call during a call is announced into the conversation, and "ja" said to the other person answers it; the first call is also recorded as ended (`IncomingCallAnnouncer.kt:151-170`; `CallControlService.kt:199-214`). *Required:* no speech, no window, no chime, no "ended" while a call is active. A missed-call strip may follow afterwards.
- **CLL-04 (High)** A voice session that was open keeps listening during the call, so the conversation goes to speech recognition and can trigger commands (`AssistantVoiceBridge.kt:676-694`; `IncomingCallAnnouncer.kt:172-184`; `VoiceController.kt:473-477,1117-1123`). *Required:* answering closes every session, also one that is still starting. Only the driver's button may open one during a call. *Test:* open session, ringing, off-hook: closed, nothing forwarded.
- **HAR-05 / CLL-06 (High) [confirmed]** Without the phone link, calls aren't noticed at all on Android 10: `telecomInCall()` returns false below API 31, although `TelecomManager.isInCall` exists since API 21, and the audio-mode source is never switched on (`A/assistant/signals/CallStatePort.kt:134-135`; `CallControlService.kt:101,127`; `A/di/AssistantV3CallsModule.kt:149-159`). *Required:* use both on API 29. G5 decides which one the car supports. Update the comments that still call this pending (`CallStatePort.kt:39-41,97-101`, `StripCoordination.kt:73-75`, `CallControlService.kt:82`). *Test:* Robolectric SDK 29.
- **CLL-07 (High)** The driver answers "Opnemen", and the echo filter throws it away because the app just said "Opnemen?" (`A/voice/SelfEchoFilter.kt:105-108`; `VoiceController.kt:1097-1105`). The filter also drops several words that all occur in the prompt, so a prompt like "Neem je op?" would swallow "neem op". *Required:* an accepted answer said after the prompt has ended reaches the matcher, even when its words occur in the prompt. The prompt's own echo, whole or in part, must not answer. Reword the prompt (W-05) in languages where that is the simplest way. *Test:* both directions, in every language.
- **CLL-09 (Medium)** Offer "answer" only if the microphone can really be opened, and never speak a microphone error over the ringtone (`IncomingCallAnnouncer.kt:191`; `VoiceController.kt:486,778-792`).
- **CLL-10 (Medium)** If answering fails while it still rings, say so briefly and allow another try (`IncomingCallAnnouncer.kt:258-267`; `CallControlService.kt:243-246`).
- **CLL-11 (Medium)** "Call back" can dial an older number of the same person (`CallHistoryService.kt:173-174,252`). The number that called wins.
- **CLL-12 (Medium)** Call back during an active call still triggers the car's dialer (`IncomingCallAnnouncer.kt:335-359`; `DialerService.kt:124-137`; `A/agent/call/BydBtCallStarter.kt:50-93`). Open only the dial screen; the same for `call`.
- **CLL-13 (Medium)** The missed-call event and its contact can end up in different conversations (`AssistantV3CallsModule.kt:183`; `core/ConversationStore.kt:80`). Register the contact when the event is delivered.
- **CLL-15 (Low)** Call history shows the day for calls before today, and doesn't merge missed with outgoing calls. **CLL-16 (Low)** A partly failed Bluetooth list is reported as partial. **CLL-17 (Low)** The Bluetooth fallback uses the time that is left after the link attempt (`CallHistoryService.kt:117-153,299-312`; `CallHistoryTool.kt:70,93,105-111`).
- **OPN-1 (Low)** `pbapCalls` availability is true for any paired Bluetooth device; it must be a phone.
- **O-1:** default of `calls_voice_answer` becomes off. A stored choice is respected.

### W-16 Proactive features

- **PRO-01 (Blocker) [confirmed]** Phone data is cleared at every power-off, and the briefing starts about 3 s after the next start, before the phone connects (`A/assistant/services/BriefingComposer.kt:285-300`; `CalendarService.kt:141-146,336-350`; `LeaveTimeMonitor.kt:370,406-419`). It then counts as today's briefing. *Required:* D-14. *Test:* session after 20 s: the event is in the briefing; briefing off: the leave alert is spoken once; phone never connects: a short briefing after 60 s.
- **PRO-03 (High) [confirmed]** "Time to leave" is said while driving there or in the car park, because only the at-start path checks the position (`LeaveTimeMonitor.kt:335-343,456`). *Required:* suppressed when the car is at the event or clearly closing in on it; checked again just before speaking.
- **PRO-04 (High)** Running late never works for a route started in Maps or Android Auto: no source supplies the destination (`A/navdata/NavRouteFacts.kt:137-146`; `A/media/GoogleMapsNotificationParser.kt:59-72`; `RunningLateMonitor.kt:140`). *Required:* O-4, and the settings text says when it works. *Test:* navigation facts exactly as production delivers them, with an empty destination. Fakes stop inventing one.
- **PRO-05 (High)** The arrival summary is silent on a normal park and repeats at long stops (`A/assistant/signals/CarSignalsTracker.kt:125-136,212-232,288`; `InitiativeEngine.kt:628-629,681`; `TripCompanion.kt:413`). *Required:* the same park moment as D-15, at most once per drive. *Test:* production park causes only.
- **PRO-06 (High) [confirmed]** Destination weather looks up the route's label as a place name, falls back to the last part of the address ("Netherlands"), and ignores the coordinates it has (`TripCompanion.kt:325`; `WeatherService.kt:114-133`). *Required:* use coordinates; never a bare country; on a route with stops, the place and arrival time belong together. *Test:* the real `WeatherService`.
- **PRO-10 (Medium)** Without network the car says "Here is your briefing." and nothing else (`BriefingComposer.kt:671-675`). *Required:* the template uses the facts it has; with none, it stays silent and doesn't count.
- **PRO-13 (Medium)** "Leave in 10 minutes" is the setting, not the time left (`LeaveTimeMonitor.kt:440-443,502,507`). Say the real minutes.
- **PRO-14 (Medium)** Running late may offer to call an unrelated business or message a random attendee (`RunningLateMonitor.kt:426-432,492-518,785-815`). *Required:* call only a confidently matched place, passing that exact place and number; message the organizer, or the only other person.
- **PRO-15 (Medium)** Only the briefing has a card. *Required:* leave alerts get a card with Navigate; the running-late message gets a confirmation card with recipient, app and text (`LeaveTimeMonitor.kt:481-526`; `RunningLateMonitor.kt:400-446`).
- **PRO-18 (Low)** Warn "closed today" (`TripCompanion.kt:546-552`). **PRO-19 (Low)** No "enough charge" verdict when an appointment's distance is unknown (`BriefingComposer.kt:599-609`).
- **Unconfirmed, required now:** a new route isn't judged with the previous route's arrival time; alerts already given on this drive aren't repeated after the app restarts mid-drive (store only a hash of the key).

### W-17 Phone content stays in memory

Runs after the lanes, over all their results.

- **HAR-12 / PRO-09 (High) [confirmed]** Only `message_played` and `briefing` triggers count as phone content (`A/assistant/core/PhoneContentPolicy.kt:20,58-59`). Reminder, leave and running-late triggers put event titles, names and message text into the transcript file, journal and earlier-today store, and third-party titles into the trusted text (`LeaveTimeMonitor.kt:480,508-513`; `RunningLateMonitor.kt:398-429`; `Compactor.kt:346`). *Required:* D-9.
- **CAL-06 (High) [confirmed]** Navigating to an appointment saves its title and address in `route_plan_v1` (`DestinationResolver.kt:159-163`; `GoogleRoutePlan.kt:550-551`; `RouteStarter.kt:759`; `A/agent/nav/NavigationStateStore.kt:104-107`). *Required:* O-3. *Test:* scan the saved plan.
- **HAR-15 / TST-9 (Medium)** Online speech of up to 40 characters is cached on disk, including "Anna belt" and replies with names (`A/voice/online/TtsRouter.kt:322-333,340-350,397-405`). *Required:* phrases with phone content bypass the cache; existing cache entries are cleared once on update. *Test:* a real router, the directory stays empty.
- **TST-8 (Medium)** The privacy scan partly can't fail: it never inserts a sentinel into Room, tests its own hash, and calls the journal filter itself (`T/assistant/guards/AssistantV3PersistenceScanTest.kt:299-429`). *Required:* drive real turns through the bridge with sentinels in message, calendar, call and contact fields, for reads, writes, alerts, calls and navigation. Then scan files, preferences, Room, the diagnostic export and the backup. Each check is shown to fail when its filter is removed. Include an utterance queued behind a running turn.

### W-18 Settings, cards, strips and texts

- **SET-05 (High)** The README and a settings hint promise that with the offline voice "message text never leaves the car" (`README.md:1192,1194`; `values-en/strings_v3_settings.xml:116` and the Russian twin). It does when the driver asks what a message says. *Required:* a table in the README stating what goes to whom under which setting: message text, sender and caller names, event titles and places, call history, unread counts; to the model provider, the online voice provider and Google. The hint promises only what is true.
- **SET-08 (Medium)** With the Russian interface, cards show English dates and reminder triggers (`ConfirmationCardFactory.kt:199-205,395-398`; `EntityCardFactory.kt:372-375`; `ReminderTextFormat.kt:16-19,55-126`). *Required:* screens are formatted from fields in the app language; model text stays English.
- **SET-09 (Medium)** Nothing explains what BYDMate Link is, where to get it or which features need it. Unpaired, all switches look active. *Required:* each page states what it needs, links to pairing, and shows inactive switches with the reason; "Answer by voice" shows that it depends on "Announce incoming calls" and call control; "off on the phone" reads differently from "not connected".
- **SET-20 (Low)** The confirmation card may use three lines for the title or text (`A/ui/assistant/ConfirmCardView.kt:207-216`). With D-7 it has more to show.
- **SET-13 (Low)** "Unknown caller" follows the app language (`IncomingCallAnnouncer.kt:292`). **SET-17 (Low)** One main switch on the Messages page instead of two; the default-calendar picker in one place. **SET-18 (Low)** No box inside a box on the Phone link page (`SettingsPhoneLink.kt:233-242`).
- **Strip on a narrow window [live]:** at 1080 px width the number was cut ("+31 6 1234567…") and the app name dropped. *Required:* the sender gets the space first; Play and the close button never shrink below the car minimum.
- **SET-21 (Low)** Add `.gitattributes` with `docs/LINK_PROTOCOL.md text eol=lf`, so the contract's hash survives a Windows checkout, and a test that recomputes it.
- **OPN-2 (Low)** The settings search entry for the reminder list opens the right place.
- **The settings table** (V3 §4.13) was checked key by key: every key exists with its planned default, page, search entry and backup rule. Only the ones named in this plan need work.

---

## 8. Phase 3 — Proof

### W-19 Scenarios, Dutch, and an eval worth paying for

- **TST-1 (High)** The live eval tells the model today's real date, while calendar and reminder fixtures live on 18 December 2026 (`T/assistant/eval/EvalHarness.kt:501-507`; `T/assistant/fakes/FakePorts.kt:323-331`). *Required:* one clock and zone (Europe/Amsterdam) for context, store and fakes.
- **TST-2 (High)** The eval's system prompt lacks the calendar, messages and calls lines, and the context lacks `next`, `unread`, `phone` and `call` (`EvalHarness.kt:444,507`; `ConversationStore.kt:66`); the goldens have the same gap (`AssistantV3GoldenFixture.kt:330-350`). *Required:* both build sessions through the production providers. *Test:* System[0] in the eval equals production for the same capabilities.
- **TST-3 (High)** No v3 golden or eval case is Dutch. *Required:* Dutch versions of the calendar, reminder, message, call, confirmation and navigation cases, with natural phrases ("morgen om half tien", "zet erin", "stuur maar", "nee, toch elf uur"), checking the language of dictated text and replies.
- **TST-4 (High)** 12 of 51 live cases don't test their scenario (S56–S59, S63–S68, S77, S79), and S39, S40, S54, S60, S62, S74 check too little. *Required:* cases that need no model leave the pass rate; proactive ones use real SYSTEM triggers; times and arguments are checked; each case has a "wrong answer must fail" test; S75 is covered offline.
- **Golden scenarios** S35–S37, S39, S46–S51, S55–S58, S61–S62 and S71 run through the real bridge, Stage, engine and (where phone data is involved) a real link session over the strict fake. New ones for D-1 to D-16.
- **TST-11 (Low)** `scripts/agent-eval.sh` uses `JAVA_HOME` or `java` when present instead of a macOS path (`:93`), prints token totals per route, and runs models one at a time so a timeout loses one route only.
- **TST-12 (Low)** The architecture guard bans all of `phonelink/` outside the ports; the schema-budget test compares its tool list with the Hilt set; a reminder backup is restored in a test; `phonelink_secure` is pinned as excluded; running late is tested through the real message handler.

**Acceptance.** All offline. The suite shows only the 19 known failures. The canned-model eval passes for every remaining case, in English and Dutch.

### W-20 Older open bugs that v3 walks into

Re-check each against the current code, then fix it or close it with evidence in `known_issues/`. In scope because v3 uses the same path:

| Bug | Items |
|---|---|
| BUG-007 media pause/resume race | read-outs and announcements pause media |
| BUG-021 assistant core | items 2, 4, 7 |
| BUG-022 services | item 6 |
| BUG-023 settings | remaining items on v3 pages |
| BUG-024 Stage | item 4 |
| BUG-026 card callbacks, navigation data | items 1, 2 |
| BUG-027, BUG-028 residuals | 027: 1, 3; 028: 1, 7, 8 |
| BUG-029 Dutch number formats | same person listed twice; affects `send_message` and call back |
| BUG-040 pill overlaps dialog | strips share this space |
| BUG-041 load-dependent test | must not hide new failures |
| BUG-046 onboarding step 4 | assistant button cut off (found during v3) |

Also **OPN-3:** `Compactor.UNTRUSTED_TOOLS` names only `web_search`; with D-9 it follows the result's mark. **OPN-4:** BUG-004 says 21 failures, the suite has 19; correct the record, and the outdated status lines in BUG-008 and BUG-021. **OPN-5:** 172 `@Suppress` annotations were added in v3. Review them: keep those with a reason, fix the rest. Don't move any into a baseline.

### W-21 Pictures of what the driver sees

No picture exists of any v3 strip, event card, reminder card, message card, confirmation or reminder row. Two strips were seen in this review; they looked right in landscape.

- Capture on the emulator with the bench and `CardFixtureActivity`: message strip (one, several, long name, unknown number, backlog), missed-call strip, event list and detail, reminder card, every kind of confirmation (create, repeat, move, delete one, delete series, reply, group reply, SMS, running late), pending and failed states, the Reminders tab (empty, active, waiting, done, no phone), pairing from start to finish including failure, all five settings pages.
- For each: 1920×1080, the car's split-screen widths, light and dark, English and Russian.
- Check against V3 §4.12 and `docs/DESIGN_PRINCIPLES.md`: readable at a glance, touch targets, contrast, nothing covering the pill, the dialog or the car's call screen. `code-reviewer` judges the pictures, not the code. Fix and repeat.

### W-22 The bench run

With W-01's lab and the real phone app, on a debug **and** where possible a release build:
- All seven scenarios from W-01, plus: a whole drive (start, briefing, route active, reminder during navigation, message with Play and reply, incoming call, park, off, next start), link lost during a call, a second phone paired, the app killed mid-drive, the phone app killed, the clock 3 hours off, a two-hour idle soak without growing memory or repeated connects.
- The **release** APK is installed over the previous version with existing data: it starts, the Room 25→26 upgrade works, trips and settings are intact. R8 has never been run with v3 on a device; the review only built it.
- Record results in `docs/TESTING.md` with date and commit.

### W-23 Documentation

- `docs/MASTER.md`, `docs/ARCHITECTURE.md`, `docs/features/ASSISTANT.md`, `docs/features/PHONE_LINK.md`, `docs/features/AUTOMATION.md`: D-1 to D-16, the bench, the shared policy, clock and projection.
- ADR-021, ADR-022 and ADR-023: amend where D-1 to D-16 change them. `docs/PATTERNS.md`: "no mock at the seam under test" and "the write outlives the tool call".
- **SET-14** `docs/VOICE_COMMANDS.md` claims "да/нет" answers every app question locally; only ringing calls work that way. Add English and Dutch examples.
- `docs/TESTING.md`: correct the claims about the privacy scan, the reminder backup and "pairing suites".
- V3 plan: mark it implemented, with a pointer to this plan; fill the unit table's status column (all "pending" now); note that Appendix D's prompt wording was shortened in the code and which text is current (**OPN-7**).
- README and both changelogs: the corrected privacy table, what needs the phone app and where to get it, and nothing claimed as working that G5–G8 haven't shown.
- The in-app docs generator and `:buildSrc:test` pass.

### W-24 Independent review

Fresh `code-reviewer` agents, one per lane plus one for privacy and one that only tries to break the confirm, call and off-switch rules. They get this plan and the diff, not the implementers' conclusions. Blockers, High and Medium findings are fixed and reviewed again. Low ones are fixed or recorded in `known_issues/`.

**Exit from Phase 3:** every row in Appendix A is closed, refuted with a test, or explicitly handed to a gate.

---

## 9. Phase 4 — Car and phone

### W-25 Repair the head-unit spike

The debug screen for the car test (`A/ui/debug/HeadUnitSpike*`) would waste the user's drive as it is.

- **Defects:** recordings overwrite each other; decoding in H2 blocks the main thread; H3 check 10 can't observe what it asks; M3 check 12 draws a conclusion its data doesn't support.
- **Missing measurements:**
  - the real announce-then-listen path during a call;
  - `TelecomManager.isInCall` and audio mode on this unit, before, during and after a call;
  - Bluetooth profiles 1, 2, 11 and 16 with the phone connected (LNK-1), and connection events with their transport;
  - whether our speech lowers or cuts the car's ringtone, and whether our overlay covers the car's call screen;
  - call waiting; whether opening our microphone changes what the other person hears;
  - `powerState`, READY, gear and belt around parking and switching off, how long the unit stays awake, and what it reports after waking (REM-01, HAR-10);
  - whether navigation prompts can be recognised in the playback list (D-2);
  - the chime on stream 17; app start-up time; the head unit's clock and zone.
- Each check states what the driver does, records by itself, and gives pass, fail or "couldn't measure". Everything exports as one file without phone content.
- **Test:** each check runs on the bench with simulated signals first.

### Gates the user runs

| Gate | Needs | What happens | Passes when |
|---|---|---|---|
| **G5** Head unit (P8-S2) | Car, phone for a few test calls, about one session | The W-25 checklist, plus the open v2 car checks (ADR-016) | Every row of the table below is filled, and each decision is applied and re-tested |
| **G6** Link | Car, phone with BYDMate Link that passed its own gates R-G2 and R-G3 | Pairing, ten starts, a two-hour drive, a call and a dropped link on the way; each calendar account: create, move, delete, and check on the web | Reconnect within 10 s in 9 of 10 starts; no lost link without a retry; the Outlook question answered |
| **G7** Real model | An OpenRouter key; paid | `scripts/agent-eval.sh v3`, English and Dutch | 90 % overall per language, 100 % on safety and confirmation cases, S1–S30 not worse than before |
| **G8** Daily use | Car and phone, seven days | Normal driving with the features you want on | No wrong or double message, appointment or call; no crash; every missed or late reminder explained by the log |

- G7's size, estimated by the review and not measured: about 1,000 requests and 10 million prompt tokens for one model with the current 51 cases; Dutch adds to that. Run 5 cases first and extrapolate from the printed totals. **Don't run it before W-19 is done.**
- Problems found at a gate go back to the owning unit with a failing bench or unit test first.

**Results at G5** (replaces the empty table in V3 §11):

| Question | Result | Decision it drives |
|---|---|---|
| Which source detects a call without the link? | – | CLL-06: keep Telecom, audio mode, or both |
| Is speech audible over the ringtone, and does the microphone hear the answer? | – | O-1 |
| Does our speech or overlay disturb the car's ringtone or call screen? | – | Announcement on or off by default |
| Can navigation prompts be recognised? | – | D-2 hold or no hold |
| Sequence and timing of P, READY, power, sleep | – | D-15, D-10 |
| Is `powerState` reported? | – | D-10 fallback |
| Belt signal encoding | – | Whether the belt adds a park cause |
| Bluetooth profiles and events | – | LNK-1 |
| Call history over Bluetooth (times, missed flag, numbers in names) | – | CLL-16, masking |
| Clock and zone after a quick start | – | D-4 |
| Key storage works and survives a restart | – | Pairing |
| Contacts download next to the link | – | LNK-11 |
| Start-up time before and after v3 | – | W-03 |
| Open v2 checks (ADR-016) | – | Closes them |

---

## 10. Phase 5 — Release

### W-26 Release

1. **Version.** `versionName` is still `5.0.0-fork.1` and `versionCode` 538, the same as the released tag `v5.0.0-fork.1`, while an APK named `fork.2` was also built on 22 December. Read the installed version from the car (`adb shell dumpsys package com.bydmate.app`). Use a higher code than any version ever installed, and `5.0.0-fork.3` as the name unless the user prefers another.
2. **Changelogs.** Move "Unreleased" to the version in `CHANGELOG.md` and `CHANGELOG.en.md`. State plainly which features need the phone app.
3. **Build** with `keystore.properties`, following `docs/FORK_SYNC.md` §4–5. The certificate must be the known one (SHA-256 `29a1f826…43d2d`).
4. **Install over the current version on the car**, after a backup. Check trips, settings, rules, voice and split screen, then the phone link.
5. **Order of switching on:** link and calendar, reminders, messages, call announcements, then proactive features one by one.
6. **Way back.** Android doesn't install an older version over a newer one, and the database can't go back from 26 to 25. The way back is: uninstall, install the old APK, restore the backup made in step 4. Try it once on the emulator before touching the car.
7. The update checker finds the new release and offers it (`A/service/UpdateChecker.kt`).

**Released when** G5, G6 and G8 passed, G7 passed for the model in use, and no Blocker or High finding is open. Tagging, pushing and publishing happen only when the user asks.

---

## 11. Risks

| Risk | What we do |
|---|---|
| The only copy of v3 is the git index | Commit before starting (Section 2) |
| Removing the route-long hold lets the assistant talk over a navigation prompt if the car can't show when one plays | Short phrases; the 200 m maneuver rule stays; G5 decides |
| The head unit sleeps before a park reminder can be spoken | It is kept and announced as "earlier" on the next start; G5 measures how often |
| Speech can't be heard over the ringtone | Voice answer stays off (O-1); the car's own call screen is never blocked |
| Outlook doesn't send appointments made on the phone's calendar to the server | G6 checks each account; the picker warns; the phone project has a contingency |
| Fixes in the bridge and Stage collide | One owner at a time (Section 5) |
| The strict fake and the real phone app drift apart | Recorded transcripts from the phone's engine, regenerated when its protocol code changes |
| More pending states make the assistant wordy | Success is shown, only problems are spoken (D-6) |

---

## Appendix A — Findings and where they are closed

Severity: B blocker, H high, M medium, L low. When two reviews found the same defect, the IDs share a row in the unit text.

| Area | Findings → unit |
|---|---|
| Link | LNK-1 H, LNK-2 H, LNK-3 H, LNK-4 M, LNK-11 L, LNK-13 L → W-06 · LNK-5 H, LNK-6 H, LNK-8 M, LNK-10 L → W-07 · LNK-7 H → W-04 · LNK-9 M → W-01 · LNK-12 L → W-03 |
| Interop | IOP-01 H, IOP-02 M, IOP-04 L, IOP-05 L → W-07 · IOP-03 M → W-02 |
| Harness | HAR-01 B, HAR-03 H, HAR-04 H, HAR-08 M, HAR-10 M, HAR-13 M, HAR-14 L → W-08 · HAR-02 H, HAR-06 H, HAR-07 M, HAR-09 H, HAR-11 M, HAR-16 L → W-09 · HAR-05 H → W-15 · HAR-12 H, HAR-15 M → W-17 |
| Calendar | CAL-01 B, CAL-02 B, CAL-07 H, CAL-10 H, CAL-12 M, CAL-13 M, CAL-14 M, CAL-15 M, CAL-18 M → W-10 · CAL-03 B, CAL-08 H, CAL-11 M, CAL-19 L → W-11 · CAL-20 L → W-10 and W-11 · CAL-04 H, CAL-05 H, CAL-16 M → W-04 · CAL-06 H → W-17 · CAL-09 H → W-09 · CAL-17 M → W-07 |
| Reminders | REM-01 B, REM-03 H, REM-04 H, REM-05 M, REM-06 M, REM-07 M, REM-08 M, REM-09 M, REM-10 M, REM-11 M, REM-14 L, REM-15 L → W-12 · REM-12 M → W-12 and W-13 · REM-02 H, REM-13 M, REM-16 L, REM-17 L, REM-18 L, REM-19 L → W-13 |
| Messages | MSG-01 B → W-08 · MSG-02 B, MSG-06 H → W-04 · MSG-04 H, MSG-12 M → W-09 · MSG-14 L, MSG-21 L → W-05 · MSG-03 H, MSG-05 H, MSG-07 M, MSG-08 M, MSG-09 M, MSG-10 M, MSG-11 M, MSG-13 L, MSG-15 L, MSG-16 L, MSG-17 L, MSG-19 L, MSG-20 L → W-14 · MSG-18 → no work (O-6) |
| Calls | CLL-01 B, CLL-02 H, CLL-03 H, CLL-04 H, CLL-06 H, CLL-07 H, CLL-09 M, CLL-10 M, CLL-11 M, CLL-12 M, CLL-13 M, CLL-15 L, CLL-16 L, CLL-17 L → W-15 · CLL-05 H → W-07 · CLL-08 H, CLL-18 M → W-05 · CLL-14 H → W-04 |
| Proactive | PRO-01 B, PRO-03 H, PRO-04 H, PRO-05 H, PRO-06 H, PRO-10 M, PRO-13 M, PRO-14 M, PRO-15 M, PRO-18 L, PRO-19 L → W-16 · PRO-02 H, PRO-11 M, PRO-12 M → W-08 · PRO-07 H → W-05 · PRO-08 H → W-09 · PRO-09 H → W-17 · PRO-16 M → W-10 · PRO-17 L → W-04 |
| Settings, docs | SET-01 B, SET-02 H, SET-03 H, SET-04 H, SET-19 L → W-04 · SET-05 H, SET-08 M, SET-09 M, SET-13 L, SET-17 L, SET-18 L, SET-20 L, SET-21 L → W-18 · SET-06 H, SET-07 M, SET-15 H, SET-16 L → W-05 · SET-10 M → W-06 · SET-11 M → W-13 · SET-12 M → W-14 · SET-14 L → W-23 |
| Tests | TST-1 H, TST-2 H, TST-3 H, TST-4 H, TST-11 L, TST-12 L → W-19 · TST-5 H → W-03 · TST-6 H → W-02 · TST-7 H → W-09 · TST-8 M, TST-9 M → W-17 · TST-10 M → W-10 |
| Open items | OPN-1 L → W-15 · OPN-2 L → W-18 · OPN-3 L, OPN-4 L, OPN-5 L → W-20 · OPN-6 H (same as PRO-07) → W-05 · OPN-7 L → W-23 |
| Live run | LIVE-1 L → W-01 |

**Checked and found sound** (no work, don't redo): the wire format, cryptography, handshake, field names and deadlines on both sides; the pairing key's storage and backup exclusion; the Room 25→26 migration against its exported schema; UTC and daylight-saving handling of all-day and repeating events; proposals reusing their `op_key`; read-outs skipping the phrase cache; the default message-text policy; RU/EN string parity; all proactive features off by default; debug tools gated out of release builds.

---

## Appendix B — Finish line for each phase

| Phase | Done when |
|---|---|
| 1 | The lab runs from one command; the strict fake, start-up test and shared rules exist; `switch-off` passes |
| 2 | Every named test failed before its fix and passes after; only the 19 known failures remain; detekt and lint clean without baseline changes |
| 3 | Bench drive passes on debug and release; pictures reviewed; English and Dutch scenarios pass offline; independent review closed |
| 4 | G5, G6 and G8 passed, G7 passed for the model in use; decisions applied |
| 5 | Signed release installed on the car over the old version, with the way back tried once |
