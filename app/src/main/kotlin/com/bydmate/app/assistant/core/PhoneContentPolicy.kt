package com.bydmate.app.assistant.core

import org.json.JSONObject
import java.util.Locale

/**
 * Link-content policy of Section 4.10, items 16 and 18 (AV-16): which tool calls, tool results
 * and SYSTEM triggers carry phone content (message text, calendar details, call logs) that must
 * never reach a compaction digest, the earlier-today store, the session transcript or the voice
 * journal.
 */
object PhoneContentPolicy {
    /** The content-free marker recorded in place of link content. */
    const val OMITTED = "(phone content omitted)"

    /** The marker for an arguments or result payload, carrying only its length. */
    fun omittedWithLength(raw: String?): String = "$OMITTED, ${raw?.length ?: 0} chars"

    private val MESSAGE_TEXT_ACTIONS = setOf("read", "text")
    private val LINK_TRIGGER_KINDS = setOf("message_played", "briefing")
    private const val PHONE_CALENDAR = "phone calendar"
    private const val ORGANIZER_KEY = "\"organizer\""
    private const val NOTES_KEY = "\"notes\""

    /**
     * True when a call to [name] with [argumentsJson] and optional [resultJson] is link content
     * for the stores of Section 4.10 item 18 (transcript, journal, earlier-today): `calendar`,
     * `calendar_change`, `messages`, `send_message`, `call_history`, `confirm`, and `reminders`
     * when it touches a time reminder in the phone calendar.
     */
    fun isLinkContentTool(name: String, argumentsJson: String?, resultJson: String?): Boolean =
        when (toolKey(name)) {
            "calendar", "calendar_change", "messages", "send_message", "call_history", "confirm" -> true
            "reminders" -> hasCalendarLink(argumentsJson, resultJson)
            else -> false
        }

    /**
     * True when an exchange that used [name] is link content for the digests of Section 4.10
     * item 16: `messages` read or text, `send_message`, `calendar_change`, `call_history`,
     * `confirm`, `calendar` results with details or third-party events, and `reminders` with a
     * calendar link.
     */
    fun isLinkContentExchange(name: String, argumentsJson: String?, resultJson: String?): Boolean =
        when (toolKey(name)) {
            "messages" -> stringArg(argumentsJson, "action") in MESSAGE_TEXT_ACTIONS
            "send_message", "calendar_change", "call_history", "confirm" -> true
            "calendar" -> calendarResultIsDetailed(argumentsJson, resultJson)
            "reminders" -> hasCalendarLink(argumentsJson, resultJson)
            else -> false
        }

    /**
     * True when a SYSTEM trigger of [kind] is a read-out or carries third-party event text
     * (`message_played`, `briefing`, or any trigger with an untrusted block): such a turn's
     * recorded prompt and answer are phone content.
     */
    fun isLinkContentTrigger(kind: String?, hasUntrusted: Boolean): Boolean =
        hasUntrusted || kind?.trim()?.lowercase(Locale.ROOT) in LINK_TRIGGER_KINDS

    /**
     * True when the turn producing [output] from [input] touched link content: a link-content
     * tool ran, or the turn is a SYSTEM read-out or briefing.
     */
    fun turnTouchedLinkContent(input: TurnInput?, output: TurnOutput?): Boolean {
        if (output != null && output.toolOutcomes.any { isLinkContentTool(it.name, it.argumentsJson, it.resultJson) }) {
            return true
        }
        if (output != null && output.toolOutcomes.isEmpty()) {
            val traceCalls = output.trace.toolCalls
            if (traceCalls.any { isLinkContentTool(it.name, it.args, null) }) return true
        }
        return input is TurnInput.SystemTrigger &&
            isLinkContentTrigger(input.kind, input.untrustedBlocks.isNotEmpty())
    }

    private fun toolKey(name: String): String = name.trim().lowercase(Locale.ROOT)

    private fun stringArg(argumentsJson: String?, key: String): String? {
        if (argumentsJson.isNullOrBlank()) return null
        return runCatching { JSONObject(argumentsJson).optString(key, "") }.getOrNull()?.trim()?.lowercase(Locale.ROOT)
    }

    private fun calendarResultIsDetailed(argumentsJson: String?, resultJson: String?): Boolean {
        if (argumentsJson?.contains("\"details\"") == true && argumentsJson.contains("true")) return true
        if (resultJson.isNullOrBlank()) return false
        if (resultJson.contains(ORGANIZER_KEY) || resultJson.contains(NOTES_KEY)) return true
        val parsed = runCatching { JSONObject(resultJson) }.getOrNull() ?: return false
        if (parsed.optBoolean("untrusted", false)) return true
        return hasDetailedEvent(parsed.optJSONArray("events"))
    }

    private fun hasDetailedEvent(events: org.json.JSONArray?): Boolean {
        if (events == null) return false
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            if (event.has("organizer") || event.has("notes") || event.optBoolean("untrusted", false)) return true
        }
        return false
    }

    private fun hasCalendarLink(argumentsJson: String?, resultJson: String?): Boolean {
        if (!resultJson.isNullOrBlank() && resultJson.contains(PHONE_CALENDAR)) return true
        if (argumentsJson.isNullOrBlank()) return false
        val args = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: return false
        return args.has("at") || args.has("in_min")
    }
}
