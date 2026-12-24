package com.bydmate.app.assistant.tools

/**
 * Persisted capability availability of one session (Section 4.10 item 7, AV-22).
 *
 * The harness resolves these facts once at session start from persisted state (the last link
 * `session.hello` snapshot, the driver's settings and the phone's permissions) and never from
 * the live link, so the offered tool set and its schemas stay byte-stable for the whole session
 * (AV-08). The defaults describe a head unit with no paired phone: the phone capabilities are
 * off and only the car-local reminders capability is on.
 *
 * @property calendar the phone grants calendar access and the driver uses the phone for
 *   calendar: gates `calendar` and `calendar_change`.
 * @property messages the phone grants notification access and the driver uses the phone for
 *   messages: gates `messages` and `send_message`.
 * @property linkCalls the phone grants call-log access and the driver uses the phone for calls:
 *   one of the two sources of `call_history`.
 * @property pbapCalls the PBAP call-history fallback is usable: the other source of `call_history`.
 * @property reminders the reminders capability is on: always true on the head unit, because car
 *   reminders need no phone.
 */
data class CapabilityAvailability(
    val calendar: Boolean = false,
    val messages: Boolean = false,
    val linkCalls: Boolean = false,
    val pbapCalls: Boolean = false,
    val reminders: Boolean = true,
) {
    /** True when the calendar tools (`calendar`, `calendar_change`) may be offered. */
    val calendarAvailable: Boolean get() = calendar

    /** True when the messages tools (`messages`, `send_message`) may be offered. */
    val messagesAvailable: Boolean get() = messages

    /** True when `call_history` may be offered: the link call log or the PBAP fallback. */
    val callHistoryAvailable: Boolean get() = linkCalls || pbapCalls

    /** True when `confirm` may be offered: it needs at least one write tool (`calendar_change`, `send_message` or `reminders`). */
    val confirmAvailable: Boolean get() = calendar || messages || reminders
}

/** Turn facts a tool may use to decide whether it is offered right now (Section 4.6). */
data class AvailabilityContext(
    /** Who started the turn. */
    val origin: ToolOrigin,
    /** Persisted capability facts of the session; see [CapabilityAvailability]. */
    val capabilities: CapabilityAvailability = CapabilityAvailability(),
)
