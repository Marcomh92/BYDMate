# BUG-055 - Changing how often an appointment repeats also changes days that have already passed

- **Status:** OPEN. The driver is now warned before confirming; the behavior itself is not fixed.
- **Severity:** Medium. Future appointments are right, but the calendar's history becomes wrong and can't be restored from the car.
- **Date:** 2026-12-25
- **Found by:** code review. Read in the code of both apps, not yet reproduced on a real phone.

## Background

BYDMate runs on the car's screen and has a voice assistant. The driver's calendar is on their phone. A second app on the phone, BYDMate Link, reads and changes that calendar for the car. The two apps talk through a fixed agreement, `docs/LINK_PROTOCOL.md` ("the protocol").

A repeating appointment is not stored as separate appointments. The phone's calendar stores **one** item with a start date and a repeat rule, and works out all the days from those two. Example: start Monday 5 January, rule "every week".

## The problem

When the driver asks the assistant to change how often an appointment repeats, the new rule replaces the old one for the whole series, from its first day. The driver expects a change from now on. Days in the past change as well.

Example: "Team meeting", every Monday since 5 January. Today is Monday 21 December.

| The driver says | Expected | What happens to the past |
|---|---|---|
| "Make it every day" | Daily from today | Every day since 5 January now shows a meeting that never took place |
| A monthly meeting: "make it yearly" | Yearly from now on | Nearly all past meetings disappear |

This matters to anyone who looks back at their calendar, for example to fill in hours worked.

### Related effects with the same cause

The protocol only knows "this one" and "the whole series", so these requests have the same root cause:

1. **Other changes to a whole series.** A new time, title or place for the whole series is also shown on past days.
2. **Deleting a whole series** also removes its past days.
3. **A refusal after the driver said yes.** The new rule must fit the first day of the series. If it doesn't, the phone refuses and nothing changes. Example: a daily appointment that began on a Saturday can't be changed to "weekdays", because its first day would no longer fit. The car can't check this first, because the phone never tells it when the series began.

Not affected: changing or deleting one occurrence, making a single appointment repeat, and "stop repeating", which only ends the series after the chosen day.

## Steps to reproduce

1. On the phone, create an appointment that has repeated every week for at least a month.
2. In the car, ask the assistant for that appointment, then say "make it repeat every day" and confirm.
3. On the phone, look at the weeks before today.

**Expected:** the past weeks are unchanged.
**Actual (from the code):** every day since the series began shows the appointment.

## Cause

1. The car can only ask for `scope: "this"` or `scope: "all"` (`calendar.update` in section LP.9 of the protocol). A new repeat rule is only allowed with `all`.
2. The car therefore sends the new rule with `all`: `CalendarWritePlanner.resolveRepeat` and `prepareUpdate` in `app/src/main/kotlin/com/bydmate/app/assistant/capabilities/calendar/`.
3. The phone app saves the new rule together with the **original** start date of the series: `UpdateApplier.putSeriesTiming` in the phone project (`features/calendar/UpdateApplier.kt`). The calendar then works out all days again from that date.

Both apps do what the protocol says. The protocol lacks a way to say "from this day on".

## What is in place now (a warning, not a fix)

When the driver changes the repeat rule of an existing series, the assistant is told to say that past days can change too, and the confirmation card shows "Can also change past days" right after "The whole series". The driver can still say no. The word "can" is deliberate: the car doesn't know when the series began, so it can't tell whether there are past days.

The related effects 1-3 above have no extra warning. The question does say "the whole series" for 1 and 2.

## The real fix: "this and all following"

Add a third choice next to "this one" and "the whole series": **from this day on**. Other calendar apps do this by splitting the series in two:

- the **old series** keeps its rule but ends just before the chosen day, so the past stays as it was;
- a **new series** starts on the chosen day with the new rule and the changed details.

In the example, the weekly series ends after Monday 14 December, and a daily series starts on 21 December.

This needs a change in the protocol and in both apps, in this order.

### 1. Protocol (both projects, version 1.1)

- Add the value `following` to `scope` in `calendar.update` and `calendar.delete`. For `update`, it returns the `event_id` of the new series. For `delete`, it only ends the old series.
- The rules for a new appointment apply to the new series, counted from the **chosen day**, not from the first day of the old series.
- Raise the version of the `calendar` capability from 1 to 2. The car may send `following` only when the phone reports version 2 or higher, because an older phone app would refuse it.
- Section LP.7 allows new values in a minor version, so nothing existing breaks. LP.13 requires changing both copies together, with a new version number, table row and SHA-256.

### 2. Phone app (BYDMate Link)

- Do the split as **one** calendar transaction: either both parts succeed or nothing changes. A half-finished split would lose or double appointments.
- End the old rule with `UNTIL` just before the chosen occurrence. For an all-day series, `UNTIL` is a date.
- Copy everything that isn't changed to the new series: title, place, notes, alert, busy/free, time zone, calendar and the mark for BYDMate reminders.
- If the old rule stops after a number of times (`COUNT`), give the new series only the remaining number, unless the driver set a new rule.
- If the chosen day is the first day of the series, change the whole series instead: there is no past to keep.
- Decide what happens to later occurrences that were changed or cancelled separately. Safest first version: refuse with the existing reason `series_has_exceptions`, and do the same for series with extra dates (`series_has_rdate`).
- Repeating the same request (same `op_key`) must not split twice.

### 3. Car app (BYDMate)

- Add `following` to the `scope` of the `calendar_change` tool, to `PhoneWriteScope` and to the request sent to the phone.
- Use `following` by default when the driver changes how often something repeats, and keep "the whole series" for when they explicitly ask for it.
- Say and show it plainly, for example "from Mon 21 Dec on; earlier days stay as they are", in English and Russian.
- After the change, use the returned `event_id` for follow-up requests in the same conversation and refresh the calendar.
- Reminders made with BYDMate can be repeating calendar items too: store the new id with the reminder, or it loses its link to the phone.
- With an older phone app, keep today's behavior including the warning.
- Keep the warning whenever "the whole series" gets another rule.

## Done when

- [ ] After "make it every day" on a running weekly series, all days before the chosen day are the same as before, and the new rule applies from the chosen day.
- [ ] The same holds for a new time, title or place, and for deleting "from now on".
- [ ] The change works when the new rule doesn't fit the first day of the old series.
- [ ] If the write fails halfway, the calendar is unchanged.
- [ ] Sending the same request twice gives one split.
- [ ] Timed and all-day series, series with `UNTIL` and with `COUNT`, and a change of clocks between the old and new part are tested.
- [ ] A car with the fix and an older phone app still works, with the warning.
- [ ] Checked on a real phone with a calendar synced to an online account, including after the sync.

## Until it is fixed

To keep the past as it was, use the option for "this and following events" in the calendar app on the phone. Or ask the assistant to stop repeating the appointment after today and to create a new one with the new pattern.
