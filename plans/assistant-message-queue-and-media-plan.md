# Assistant: message queue, message card, voice messages and longer waits

Date: 2026-12-25. Baseline: `5021c8a1` (5.0.0-fork.4) and companion `74ce00e`.
Link contract: v1.1, SHA-256 `fb83acd64a7a3ae89c38844653da55a7684760e1fc7818423f45095ee61dc4f5` (`docs/LINK_PROTOCOL.md`, LP.9 `messages`). The contract text is already updated in both projects. Nobody edits it again.

GitNexus is disabled for this work: skip every GitNexus step, use text search.

## 1. Owner decisions

| ID | Decision |
|---|---|
| O-1 | Contract v1.1 is approved; both projects change. |
| O-2 | The phone app may get optional read access to WhatsApp's voice notes folder. When it can't tell which recording belongs to a message, it says so and never guesses. |
| O-3 | With automatic reading off, the assistant asks aloud whether to read a new message. Setting, on by default. |
| O-4 | Message text and image are shown on a card while the message is read. This reverses "message text never on screen" (AV-18). |
| O-5 | "Read up to": 300, 600, 1200 characters or the full message. If there is more, the assistant asks whether to continue. |
| O-6 | After an assistant question the wait for an answer is twice as long. Setting, on by default. |

## 2. Queue design

A **chat** is one inbox thread (`t<n>`). The **floor** is the right to be presented; at most one chat holds it.

### 2.1 Exchange of the chat that has the floor

```
WAITING -> OFFER -> READ -> (CONTINUE? -> READ)* -> REPLY? -> dialog -> released
```

- **OFFER** (automatic reading off): the strip appears with its chime and, with O-3 on, the app asks "Message from {sender}. Shall I read it?" with a question window. "Yes" or Play starts READ. "No" or ✕ dismisses the chat. No answer: the messages stay unread and listable, and the floor is released when both the strip and the window are gone.
- **READ**: the read-out, with the message card. A voice message plays its recording.
- **CONTINUE?**: only when text was left over. "Yes" reads the next part, "no" goes on to REPLY?.
- **REPLY?**: only when the chat can be replied to. The driver's answer is a normal conversation (dictation, `send_message`, `confirm`).
- **Released**: when the assistant is idle again after the exchange, as defined by Q-2.

### 2.2 Rules

| ID | Rule |
|---|---|
| Q-1 | One chat has the floor. Nothing of another chat is shown, chimed or spoken until it is released: no strip, no question, no read-out. |
| Q-2 | Nothing of the queue starts while the assistant is busy. Busy is what `InitiativeEngine` holds on: an open voice session or listening window, a running turn, speech, a call, a playing navigation prompt, reversing, a visible list or confirmation card, car off. This covers unrelated tasks, too. |
| Q-3 | A new message for the floor chat joins that chat. During READ it is read right after the current read-out, before REPLY?; when text is left over, CONTINUE? comes first, so that a long message isn't cut in two (changed 2026-12-26 after the second review). During REPLY? or the dialog it waits until the exchange would end, and is then read before any other chat. |
| Q-4 | Other chats wait in the order in which their first waiting message arrived. A later message of a waiting chat joins it and doesn't change its place. |
| Q-5 | An explicit request by the driver goes first: `messages{read}` in a turn takes the floor for that chat at once, and the replaced chat goes back to the head of the queue. A Play tap while the assistant is busy doesn't interrupt it: the chat goes to the head and is read as soon as the assistant is free. A Play tap while idle reads at once. |
| Q-6 | REPLY? and CONTINUE? are steps of the exchange, not separate items that can expire. They are dropped only when the chat is gone (Q-8), when the driver starts something else, or when messages are switched off. In particular, a `messages.removed` push after the app itself read the chat, or marked it read, doesn't cancel REPLY? (today it does: `applyRemovedLocked` sets `HANDLED_ON_PHONE`). |
| Q-7 | An interrupted read-out (barge-in, call) leaves its messages unread. After a call the chat is offered again. After a barge-in it isn't read again by itself during that conversation; it stays the floor chat until the conversation ends and is then offered once more as OFFER, never as an immediate read-out. |
| Q-8 | Content clearing (ignition off, 10 minutes link down, 2 h age, unpairing, messages off) empties the queue and ends the exchange. A chat read, dismissed or answered on the phone leaves the queue, unless Q-6 applies. |
| Q-9 | No lock-up: an exchange without any progress for 60 s while the assistant is idle is released. |
| Q-10 | "Be quiet": strips without chime, no question, no automatic read-out. Groups keep their setting (show, silent, ignore). Silent groups get no chime and no spoken offer. |
| Q-11 | The driver always knows whose message it is: every read-out and every question names the sender when the chat changed. When other chats wait, the next OFFER or READ follows by itself; nothing is announced in advance. |
| Q-12 | Earlier messages at connect: the summary strip stays. Play puts its chats in the queue in order, each with its own exchange. |
| Q-13 | The model never gets a message of another chat during an exchange: no new-message event of a waiting chat is added to `<events>` or `<context unread>` until the floor is released, except when the driver asks for messages (`messages{list}` always shows all). |

"Yes" and "no" to OFFER and CONTINUE? are recognised by the app with the closed vocabulary (`AnswerMatcher`, 12 languages), so they need no model round. Any other utterance is a normal turn; its trigger text tells the model which chat was offered and that `messages{read}` reads it or continues it. No tool schema or System[0] change (System[0] has 7 bytes left).

### 2.3 Structure

- `assistant/services/MessageQueue.kt` (new): a pure, thread-safe state machine without Android, coroutine or link imports. Inputs are events (arrived, removed, cleared, play, dismiss, driver request, read finished/interrupted, answer, idle, clock). Outputs are the single next step to take. All rules of 2.2 live and are tested here.
- `MessagesService` keeps the inbox and executes the steps. At most one queue step at a time is submitted to `InitiativeEngine` (P1, kind `MESSAGE_READING`), which stays the only judge of "busy". When the wanted next step changes before delivery, the pending one is cancelled and replaced.
- Strips of messages go through the queue, too. The missed-call strips keep their path.
- `MessagesService.kt` is 1,334 lines: move read-out text building and splitting to its own file while changing it.

## 3. Read-out, card and media

### 3.1 Length

- `assistant_messages_read_chars`: 300, 600, 1200 or 0 = full; default 600. Stored 200/400/800 become 300/600/1200.
- The limit applies per read-out part. Cut at a sentence end, else at a word, never inside a surrogate pair, and don't leave a rest shorter than 60 characters (read it along).
- The leftover position is kept per chat in memory, so "continue" and `messages{read}` go on where it stopped. A message counts as played when its last part was read or the driver said no to CONTINUE?.
- A long part is spoken as several messages of one speech batch (split at message or sentence ends, at most 1,200 characters each), each one request (ADR-019).
- When the phone itself cut the text (`truncated`), say at the very end that the rest is on the phone.

### 3.2 Message card

- New card type `MessageCard` with kind `MESSAGE`: sender (and group), app, time, the message texts of this read-out, an optional image, close button. Full text, also the part not read yet. It uses the existing card frame: grow to the maximum height, then scroll, with pause and fullscreen image.
- Shown at the first audio of the read-out (AV-01), or when displayed if speech is off. It stays until the exchange is released, then the normal card time runs. A card that the dialog itself needs (reply confirmation) replaces it.
- A new message of the same chat is added to the visible card.
- Q-8 clearing withdraws the card at once. The card text never reaches the model: `<context screen>` names the kind, sender and ref only. It is never in transcripts, journals or logs.
- Images come from `messages.media` as bytes in memory. They never get an `i<n>` ref for the model and never go to disk. The card shows a placeholder while loading and drops it when loading fails.
- A message with only an image is spoken as "{sender} sent a photo" (phrase catalog) instead of the placeholder text.

### 3.3 Voice messages

- READ of an audio message: speak "{sender} sent a voice message", then play the recording through the assistant's output route and gain as part of the same read-out batch, so media pause, barge-in, "played" and REPLY? work as for text.
- Decode in memory (`MediaExtractor` with a `MediaDataSource`, `MediaCodec`) to mono PCM. Nothing is written to disk, nothing is sent to a speech or AI provider.
- Fetch when READ starts; `media_pending` is retried within 20 s. While waiting, don't leave silence longer than the wait cue allows.
- If it can't be played, say why in one sentence and go on to REPLY?: not available on this phone or phone app too old (`messages` version 1), access to voice notes missing (tell the driver to allow it in BYDMate Link), not found, or not downloaded yet. The message then counts as played.
- "Read up to" doesn't apply to recordings.

## 4. Tasks

General rules for every task: architecture rules in `docs/PATTERNS.md`; no new dependencies; never regenerate a lint or detekt baseline; user-visible strings in RU and EN resources, spoken phrases in the phrase catalog for all 12 languages; no message content in logs. Don't touch files of another task. Don't edit `docs/**`. Don't commit.

### Companion project (`D:\Beheer\ProgrammingNewPC\Projects\BYDMate-Phone-Companion`)

**P-1 Protocol 1.1 and media in the phone app.**
- Protocol names, limits, `PROTO_MINOR` 1, `messages` capability version 2, the `media` object, the operation `messages.media` with all errors of LP.9; conformance and tester modules follow. The LP.14 vectors stay as they are (they carry `proto_minor` 0 on purpose).
- Capture the media of a MessagingStyle message (`dataMimeType`, `dataUri`), else `EXTRA_PICTURE`, while the notification is posted (the read grant ends with the notification). Never on the callback thread. Bounded in-memory store: at most 24 MiB in total, oldest first; entries follow the `media_id` lifetime of the contract.
- Images: scale and re-encode to the contract limits.
- Audio: notification bytes when present; otherwise the voice notes folder chosen by the user (`ACTION_OPEN_DOCUMENT_TREE`, persisted read permission; WhatsApp and WhatsApp Business). Recognise a voice message by its MIME type, else by a 🎤 prefix or per-language words in resources (at least EN, NL, RU, DE, FR, ES).
- Matching (O-2): recordings modified from 10 s before to 60 s after the message time that no other message claimed. Exactly one candidate: take it. Several candidates and several voice messages: assign only when each message has exactly one candidate closest in time and in the same order. Otherwise `not_found`. No file yet: `media_pending`.
- Look only when the car asks: no polling, timers or observers (battery rule).
- Setup screen: an optional "Voice messages" item that opens the folder picker at WhatsApp's voice notes folder, shows the state, and can be withdrawn. Explain in one sentence what it is for.
- Debug builds: field capture also records, without content, which media fields a notification had (MIME type, URI scheme, sizes, whether opening succeeded).
- Done when `./gradlew build detekt` passes.

### Car project

**C-1 Link client.** Contract names, codecs, capability version, `proto_minor` 1, `media` on `PhoneMessageThread` messages, and `LinkMessagesSource.media(mediaId)` that fetches all parts (one request at a time, size limits of LP.9 enforced, consistent `total_bytes`), returning bytes with MIME type or a typed failure. With a phone at `messages` version 1 it answers "unsupported" without a request. Update `LinkProtocolHashTest` to the new markers and hash.

**C-2 Longer wait and settings.**
- Setting `assistant_question_long_wait` (default on): question windows are doubled everywhere: `QUESTION_LISTEN_MS`, `RING_ANSWER_LISTEN_MS`, and the window while a list or confirmation card asks something. Raise `MAX_LISTEN_MS` and the recogniser's own auto-stop with it. The proposal answer window (`ProposalRegistry`) and the time of cards that belong to a question follow the same value, so a "yes" within the window always counts. The setting applies at once.
- The end-of-speech silence threshold doesn't change.
- Setting `assistant_messages_offer_aloud` (default on, O-3) and the new `messages_read_chars` values with migration (3.1).
- All three in the settings pages, the settings search index and RU/EN strings.

**C-3 Contacts.** The first lookup must work.
- Start the PBAP load together with the other layers instead of after them; use it only when they rank nothing.
- A blocking provider query must not hold the lookup beyond its limit.
- Keep serving the last successful phonebook of the same phone after its 5 minutes while a refresh runs. Bluetooth events of other devices neither clear it nor cancel its load.
- Retry a failed prewarm while the phone stays connected (bounded backoff), and warm again after a reconnect.
- Waiting for the Bluetooth permit counts towards the caller's deadline.

**C-4 Navigation timeouts.** `navigate` ran 17.7 s against its 10 s limit.
- The split-screen restore after a cancelled or finished launch runs on the app scope; the tool never waits for it beyond its deadline. Pass the tool's deadline into the Google relaunch path and into address resolution.
- When the time is up after the launch was sent, answer what is true: `stop_added` when the tracked plan has the stop, otherwise a status that says the outcome is unknown and to check `route_status`; never a plain failure for a stop that was added.
- Keep ADR-018: no launch with `waypoints` and `dir_action=navigate`; every plan change under `RoutePlanLock`.

**C-5 Message card and recording playback** (after C-1, C-2). Section 3.2 and the playback part of 3.3: `MessageCard`, its view, Stage support for a read-out with a card and with a recording, decoder, phrases. No queue logic.

**C-6 Queue** (after C-5). Section 2, 3.1 and the rest of 3.3 in `MessageQueue`, `MessagesService`, `Notifier`, `AssistantVoiceBridge` (yes/no answers) and the DI module.

## 5. Verification

1. Unit tests per task; `MessageQueue` rule by rule (Q-1 to Q-13), plus these scenarios through the real Stage, bridge and initiative engine with production hold values:
   - three messages of A and one of B arrive during an unrelated turn;
   - A writes again during READ, during REPLY? and during dictation, while B waits;
   - the phone removes the notification of A between READ and REPLY?;
   - a call during READ; a barge-in during READ;
   - B's Play is tapped while A is read;
   - voice message: played, pending, not found, permission missing, phone app version 1;
   - ignition off in every state.
2. Full test, lint and detekt run in both projects.
3. Both apps together on the emulator (lab): text, long text with continue, image, voice message from a test folder.
4. Status and next steps: section 6.
5. Only on the owner's phone and car: what WhatsApp really puts in its notifications, access to its voice notes folder, sound of the recording in the car, first contact lookup, add stop.

## 6. Status (2026-12-26)

All tasks are done, reviewed (phone app once, car app in four parts, the queue twice) and their findings fixed. Released locally as car app 5.0.0-fork.5 with phone app 1.0.0.

- Car app, final code: 14,636 tests, 17 failures. 15 are in the Windows baseline (BUG-004) and the same on the unchanged HEAD. The other two (`ChargerSearchClientTest`, `GooglePlaceDetailsClientTest`) fail now and then on the unchanged HEAD as well: the first loopback connection of the test hangs until its timeout. Over 41 runs each, the failures followed the build folder, not the code; the cause on this PC is unknown. detekt, lint and the release compile pass.
- Phone app: `gradlew build detekt` passes.
- Emulator lab: 16 message scenarios, the eleven existing ones and 30 pairings in a row pass; after the last fix (a postponed "Shall I continue?") six of them were repeated; see `scripts/lab/README.md`.
- Found on the way and fixed: pairing could hang on "waiting for phone" (`ConnectionFrameReader`); contacts and call history could come from another phone; plan stops lost when the driver spoke during a launch; media paused after a change of voice.

Decisions made during the work: with text left over, the continue question comes before newer messages (Q-3); an early "yes" counts for the queue's own questions only; restarted question windows end at twice their length; when a phone is linked, only that phone is asked for contacts and call history; a message is presented again rather than lost when it is unclear whether it was read.

Known limits:

- Without a length in the notification, a voice recording is matched by time only (2 s before to 15 s after the message); a recording that the owner sent at that moment could be taken. Two voice messages close together without a length are both "not found".
- A navigation provider call that never returns after a launch keeps `RoutePlanLock`; later `add_stop` calls would time out.
- The phone project's `:tester` still has the lost-frame pattern in `HandshakeDriver.kt:47`, `LiveSession.kt:92` and `PairingDriver.kt:96` (development tool only).

Only the owner's phone and car can show: what WhatsApp puts in its notifications (length, photo), access to its voice notes folder, sound of a recording in the car, first contact lookup, add stop with split screen, music returning after a change of voice.
