package com.bydmate.app.assistant.cards

/**
 * JSON keys of `Proposal.normalizedArguments` that [ConfirmationCardFactory] reads to build the
 * v3 write confirmation cards (Section 4.12).
 *
 * The `calendar_change` (P10-U2), `reminders` (P10-U3) and `send_message` (P11-U2) tools set
 * `normalizedArguments` to a JSON object with these keys when they register a proposal, so the
 * system template renders the driver's resolved facts and never model prose; the server-built
 * `Proposal.summary` is the fallback when a field is absent. Every value is sanitized and
 * capped by the card factory before it reaches the newline-delimited target line (Section 4.10
 * item 15): put one value per key, never pre-joined lines.
 * - calendar writes: [ACTION] (`create`, `update` or `delete`), [TITLE], [START_MS] (epoch
 *   milliseconds of the resolved start in the phone's time zone), [END_MS] (exclusive end; a
 *   UTC midnight for all-day), [ALL_DAY], [LOCATION] (place text), [CALENDAR] (distinct calendar
 *   label), [REPEAT] (repeat rule label of the series, e.g. `daily`; omitted when it does not
 *   repeat), [SCOPE] (`this` = only this one, `all` = the whole series), [THIRD_PARTY] (true when
 *   the changed event carries text written by someone else, D-9), [ZONE] (the phone's zone id, for
 *   event lines that name the start) and, for an update,
 *   [PREVIOUS_TITLE], [PREVIOUS_START_MS], [PREVIOUS_END_MS], [PREVIOUS_ALL_DAY],
 *   [PREVIOUS_LOCATION] and [PREVIOUS_REPEAT] with the event's values before the change (D-7),
 *   plus [LOCATION_REMOVED] (true when the update clears the location, even one the calendar's
 *   detail level hides) and [MAY_CHANGE_PAST_DAYS] (true when a series gets another repeat rule);
 * - reminders: [TEXT], [TRIGGER] (a short phrase such as `Today 17:00` or `arriving home`) and
 *   [WHERE] (`phone calendar`, or the place label for a car or place reminder);
 * - messages: [RECIPIENT] (contact name) or [GROUP] (group chat title), [APP] (the app's display
 *   name, or [APP_SMS] for a text message) and [TEXT] (the driver's words).
 */
object ProposalArguments {
    const val ACTION = "action"
    const val ACTION_UPDATE = "update"
    const val ACTION_DELETE = "delete"
    const val TITLE = "title"
    const val START_MS = "start_ms"
    const val END_MS = "end_ms"
    const val ALL_DAY = "all_day"
    const val LOCATION = "location"
    const val CALENDAR = "calendar"
    const val REPEAT = "repeat"
    const val PREVIOUS_REPEAT = "previous_repeat"
    const val SCOPE = "scope"
    const val PREVIOUS_TITLE = "previous_title"
    const val PREVIOUS_START_MS = "previous_start_ms"
    const val PREVIOUS_END_MS = "previous_end_ms"
    const val PREVIOUS_ALL_DAY = "previous_all_day"
    const val PREVIOUS_LOCATION = "previous_location"
    const val LOCATION_REMOVED = "location_removed"
    const val MAY_CHANGE_PAST_DAYS = "may_change_past_days"
    const val THIRD_PARTY = "third_party"
    const val ZONE = "zone"
    const val TEXT = "text"
    const val TRIGGER = "trigger"
    const val WHERE = "where"
    const val RECIPIENT = "recipient"
    const val APP = "app"
    const val GROUP = "group"

    /** [APP] value that the card view shows as the localized SMS label. */
    const val APP_SMS = "sms"
}
