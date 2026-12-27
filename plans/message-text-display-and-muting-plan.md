# Message text display and muting

Requested by the owner on 2026-12-27. Car app only: no link protocol change and no phone app change.

## 1. What existed before

| Request | Before |
|---|---|
| Message text at once / when read / never | Only "when read": the strip shows sender and app, the card shows the text during the read-out. No setting. `assistant_messages_ai_text` is about the model, not the screen. |
| Mute one contact or group | No. `assistant_messages_groups` treats all groups alike. |
| Mute everything for a while | No. Only the messages main switch. "Be quiet" covers the assistant's own alerts. |
| Muted list, contact search | No list. `ContactsPort.search` exists. |
| Deliver or drop after a mute | No. `messages.active` (max 1440 min) returns what still shows on the phone. |

## 2. Rules

### Text display (T)

- **T-1** `assistant_messages_text_display`: `on_arrival`, `when_read` (default, as before), `never`. Screen only: not model-facing.
- **T-2** `on_arrival`: the strip of an offered chat also shows the text of its unplayed messages, at most 4 lines: the 3 newest messages, older ones on one line each and the newest on the rest, so it is never hidden. With automatic reading the strip stays without text, because the card shows it at the same moment.
- **T-3** `never`: the read-out card shows sender, group, app and time, but no text and no picture.
- **T-4** Strip text never reaches the model, `<context screen>`, logs or transcripts.

### Muting (M)

- **M-1** A muted chat gives no strip, chime, question, read-out, event line or `<context unread>` entry. Its messages stay in the inbox, so the driver can still ask for them.
- **M-2** Durations: trip, 1 hour, 4 hours, 12 hours, always. "Everyone" has no "always".
- **M-3** A trip mute ends when the car switches off or BYDMate restarts, whichever comes first.
- **M-4** Timed and permanent mutes survive a restart. Times are phone-aligned epoch milliseconds (D-4).
- **M-5** Matching. A group matches by `thread_id` only. A contact matches by `thread_id`; else by number when both sides have one (`MessageContacts.numbersMatch` rule); else by equal name, ignoring case, accents and repeated spaces. So muting Anna in WhatsApp also mutes her SMS.
- **M-6** Muting from the strip handles that chat like ✕ (dismissed, open question stopped). Muting everyone also takes the waiting chats out of the queue, but those were never announced, so they count as arrived during the mute.
- **M-7** Muting a chat again replaces its mute.
- **M-8** `assistant_messages_mute_catch_up` (default on). When a mute ends, on time, by trip end or removed by hand:
  - on: ask the phone for `messages.active` back to the start of the mute, and present what still shows there and wasn't handled. One chat: its normal strip and question. Several chats: one "N earlier messages" strip.
  - off: those messages are marked seen. They stay listable but are never announced, also when the phone sends them again later.
- **M-9** Without a phone session, or with the car off, a due delivery waits for the next session. A delivery still waiting 24 hours after the mute ended is given up, because `messages.active` reaches no further back.
- **M-10** A chat still covered by another mute (its own, or "everyone") stays silent when one of them ends.
- **M-11** The mute list is the driver's own setting, so names and numbers of muted chats may be stored on the car. This is a deliberate, narrow exception to AV-16 and LP.12. Message text is never stored. The key is excluded from backups and logs carry counts only.

## 3. Strip design

The mute control is a split button between Play and ✕:

```
 Anna · WhatsApp                 [ Play ] [ (mute) Trip | v ]  (x)
 2 new · 14:05
 "Are you on your way? The shop closes at six."
 ------------------------------------------------------------------
 [   Anna   |  Everyone  ]
 [ 1 hour ] [ 4 hours ] [ 12 hours ] [ Always ]
```

- The main part mutes this chat for the trip at once.
- The arrow opens a panel in the same window, below the strip. A two-way switch says who (the chat first, every time), one row of tiles says how long. So "everyone" adds one switch, not a second list.
- With "Everyone" chosen the tiles are Trip, 1 hour, 4 hours, 12 hours: "Always" makes way for "Trip", which has no main button there. Four tiles in both cases, so nothing moves.
- The split button follows Material 3 (owner's request, 2026-12-27): two filled parts in a neutral colour with a 2 dp gap, round outside, 6 dp corners where they meet (16 dp while pressed). The arrow part becomes a circle and its arrow turns while the panel is open.
- With the strip at the bottom of the screen the panel opens above it, so the arrow stays under the finger. New text of the chat waits until the panel is closed.
- All targets are at least 76 dp high. Opening the panel gives a fresh countdown of at least 15 s.
- The control is on message strips only, not on the "earlier messages" summary or missed calls.

## 4. Settings design

Messages page: a three-part segmented button "Show message text", and a row "Muted chats" with the number muted and a button to a subpage. The subpage holds the catch-up switch, the muted list with what is left and Remove, and "Mute a contact": a search field that updates while typing; tapping a result shows the five durations. Groups can only be muted from the strip, and the page says so.

## 5. Shared types

`assistant/ports/MessageMutesPort.kt`, the settings in `AssistantSettings`, and `StripSpec.messageText` / `StripSpec.onMute`.

## 6. Tasks

- **A. Behaviour**: `MessageMutes` (store, matching, expiry), `MessagesService`, `MessageExchange`, `MessageReader`, session signal on the push bus, DI.
- **B. Strip**: `ui/assistant/strip/**`.
- **C. Settings**: subpage, view models, search index, strings.
- **D. Tests** for A, B and C, then a full build, detekt and lint.
- **E. Review.**

Not included: muting by voice ("mute Anna for an hour").
