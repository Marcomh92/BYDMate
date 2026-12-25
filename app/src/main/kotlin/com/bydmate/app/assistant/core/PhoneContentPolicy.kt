package com.bydmate.app.assistant.core

import org.json.JSONObject
import java.util.Locale

/**
 * Phone-content policy of Section 4.10, items 16 and 18 (D-9, AV-16): content is marked by where
 * it came from ([ContentOrigin]), not by a list of trigger names. Marked content never reaches a
 * persisted store (transcript, voice journal, earlier-today, digest, phrase cache, route plan);
 * third-party text goes only into untrusted blocks and taints the turn and the turn after it.
 *
 * This object owns the origin composition helpers, the tool-source provenance of the
 * capability tools (their data comes from the phone calendar, messages, calls or contacts) and
 * the process-memory registry of phrases carrying phone content so the online TTS cache can
 * bypass them.
 */
@Suppress("TooManyFunctions") // origin composition, tool provenance and phrase marks for one policy
object PhoneContentPolicy {
    /** The content-free marker recorded in place of link content. */
    const val OMITTED = "(phone content omitted)"

    /** The marker for an arguments or result payload, carrying only its length. */
    fun omittedWithLength(raw: String?): String = "$OMITTED, ${raw?.length ?: 0} chars"

    /** True when content marked [origin] is phone content that must stay out of persisted stores. */
    fun isPhoneContent(origin: ContentOrigin): Boolean = origin.isPhoneContent

    /** The content origin of a turn [input] (a SYSTEM trigger carries the initiative's mark). */
    fun originOf(input: TurnInput?): ContentOrigin = when (input) {
        is TurnInput.SystemTrigger -> input.contentOrigin
        else -> ContentOrigin.CAR
    }

    /**
     * The combined origin of the turn producing [output] from [input]: the input mark, the
     * output mark and every tool outcome's result mark.
     */
    fun turnContentOrigin(input: TurnInput?, output: TurnOutput?): ContentOrigin {
        var origin = originOf(input)
        if (output != null) {
            origin = origin.merge(output.contentOrigin)
            output.toolOutcomes.forEach { outcome -> origin = origin.merge(outcome.contentOrigin) }
        }
        return origin
    }

    /**
     * True when the turn producing [output] from [input] touched phone content or untrusted
     * third-party text, so the transcript, journal and digest must omit its content.
     */
    fun turnTouchedLinkContent(input: TurnInput?, output: TurnOutput?): Boolean =
        turnContentOrigin(input, output).isPhoneContent

    /**
     * The origin of data a tool call reads or writes, by the capability source it is backed by
     * (phone calendar, messages, calls, contacts). Third-party marked results are
     * [ContentOrigin.THIRD_PARTY]; other capability results are [ContentOrigin.PHONE]. A card has
     * no source of its own: it is phone content when it names a phone ref. Card text the model
     * wrote from phone data is covered by the mark of its turn ([isCardTool]).
     */
    fun toolContentOrigin(
        name: String,
        argumentsJson: String?,
        resultJson: String?,
    ): ContentOrigin {
        if (isUntrustedPayload(resultJson)) return ContentOrigin.THIRD_PARTY
        val key = name.trim().lowercase(Locale.ROOT)
        return when (key) {
            "calendar", "calendar_change", "messages", "send_message", "call_history", "confirm",
            "contact_details", "contacts", "call" -> ContentOrigin.PHONE
            in CARD_TOOLS -> if (cardNamesPhoneData(argumentsJson)) ContentOrigin.PHONE else ContentOrigin.CAR
            "reminders" -> if (hasCalendarLink(argumentsJson, resultJson)) ContentOrigin.PHONE else ContentOrigin.CAR
            else -> ContentOrigin.CAR
        }
    }

    /** True for the tools that only show what the model passes them, so they take their turn's mark. */
    fun isCardTool(name: String): Boolean = name.trim().lowercase(Locale.ROOT) in CARD_TOOLS

    /** True when card arguments name an event, contact, thread or reminder, or are unknown. */
    private fun cardNamesPhoneData(argumentsJson: String?): Boolean =
        argumentsJson.isNullOrBlank() || PHONE_REF.containsMatchIn(argumentsJson)

    /** The origin of a tool call that never ran (cancelled, skipped) from its source capability. */
    fun toolCallOrigin(name: String, argumentsJson: String?): ContentOrigin = toolContentOrigin(name, argumentsJson, null)

    /**
     * Legacy predicate kept for callers that only have a tool call's name and payloads:
     * true when the tool is backed by phone data.
     */
    fun isLinkContentTool(name: String, argumentsJson: String?, resultJson: String?): Boolean =
        toolContentOrigin(name, argumentsJson, resultJson).isPhoneContent

    /** Legacy predicate: true when the tool call is backed by phone data. */
    fun isLinkContentExchange(name: String, argumentsJson: String?, resultJson: String?): Boolean =
        toolContentOrigin(name, argumentsJson, resultJson).isPhoneContent

    /** True when a SYSTEM trigger of [kind] carries untrusted text; phone trigger marks come from [TurnInput.SystemTrigger.contentOrigin]. */
    fun isLinkContentTrigger(@Suppress("UNUSED_PARAMETER") kind: String?, hasUntrusted: Boolean): Boolean = hasUntrusted

    /**
     * True when the `<context …/>` line of the turn [message] carries phone data: the next
     * calendar event, unread senders, a call, a message or missed-call strip on screen, or a
     * card naming an event, contact or thread ref.
     */
    fun contextCarriesPhoneData(message: String): Boolean {
        // Attribute values are escaped, so a quote after `name=` can only open a real attribute.
        val context = message.substringBefore('\n')
        return PHONE_CONTEXT_ATTRIBUTES.any { context.contains(" $it=\"") } ||
            STRIP_ON_SCREEN.containsMatchIn(context) ||
            PHONE_REF_ON_SCREEN.containsMatchIn(context)
    }

    /** Listener of [notifyTurnCommitted]; the voice journal registers it. */
    @Volatile
    private var turnCommitListener: ((Long, Boolean) -> Unit)? = null

    /** Installs or removes (null) the turn-commit listener. */
    fun setTurnCommitListener(listener: ((startedCarMs: Long, phoneContent: Boolean) -> Unit)?) {
        turnCommitListener = listener
    }

    /**
     * Reports a committed (completed, failed or cancelled) turn that started at car time
     * [startedCarMs] and whether it holds [phoneContent].
     */
    fun notifyTurnCommitted(startedCarMs: Long, phoneContent: Boolean) {
        turnCommitListener?.invoke(startedCarMs, phoneContent)
    }

    /**
     * True when a queued event line is a message/popup line or a send-message proposal line
     * (MSG-11: cleared with message content on power off).
     */
    fun isMessageEvent(text: String): Boolean {
        val line = text.trimStart()
        return MESSAGE_PROPOSAL_LINE.containsMatchIn(line) ||
            line.startsWith("new message ") ||
            line.startsWith("message ") ||
            line.startsWith("reply to ") ||
            line.startsWith("message to ") ||
            line.startsWith("while the phone was disconnected:")
    }

    /** True when a queued event line is a call line (missed, started, ended or answered call). */
    fun isCallEvent(text: String): Boolean {
        val line = text.trimStart()
        return line.startsWith("missed call ") ||
            line.startsWith("call with ") ||
            line.startsWith("incoming call ")
    }

    /**
     * True when a queued event line is a calendar proposal line carrying event title, place,
     * timing or calendar label (D-9, D-1). Calendar-write Appendix B lines quote the phone
     * calendar event in their summary; message and other proposal lines do not mention a
     * calendar.
     */
    fun isCalendarEvent(text: String): Boolean {
        val line = text.trimStart()
        if (!line.startsWith("proposal ")) return false
        return line.contains(", calendar ") || line.contains(" in the phone calendar")
    }

    /** True when a queued event line carries phone content (message, call or calendar). */
    fun isPhoneEvent(text: String): Boolean = isMessageEvent(text) || isCallEvent(text) || isCalendarEvent(text)

    /**
     * The phone content [kind] a queued event line carries, or null when it is car-originated
     * (D-1: switching a kind off clears its queued events). [origin] is the event's D-9 mark; a
     * phone-marked proposal line that isn't a send-message one is a calendar-write line even when
     * its summary was framed without the planner's calendar suffix.
     */
    fun eventContentKind(text: String, origin: ContentOrigin = ContentOrigin.CAR): PhoneContentKind? = when {
        isMessageEvent(text) -> PhoneContentKind.MESSAGES
        isCallEvent(text) -> PhoneContentKind.CALLS
        isCalendarEvent(text) -> PhoneContentKind.CALENDAR
        origin.isPhoneContent && text.trimStart().startsWith("proposal ") -> PhoneContentKind.CALENDAR
        else -> null
    }

    /** True when a persisted JSON payload carries the untrusted marker. */
    fun isUntrustedPayload(resultJson: String?): Boolean {
        if (resultJson.isNullOrBlank()) return false
        val parsed = runCatching { JSONObject(resultJson) }.getOrNull()
        if (parsed?.optBoolean("untrusted", false) == true) return true
        return UNTRUSTED_JSON.containsMatchIn(resultJson)
    }

    // --- Process-memory sensitive phrase registry for the online TTS phrase cache (HAR-15) ---

    private const val MAX_SENSITIVE_PHRASES = 256
    private const val MIN_CONTAINED_PHRASE_CHARS = 8
    private const val MESSAGE_PLAYED_KIND = "message_played"

    private val allPhoneKinds: Set<PhoneContentKind> = PhoneContentKind.entries.toSet()

    private class Mark(val kinds: MutableSet<PhoneContentKind>, var isName: Boolean)

    private val sensitivePhrases = object : LinkedHashMap<String, Mark>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Mark>?): Boolean =
            size > MAX_SENSITIVE_PHRASES
    }

    /**
     * Marks [text] as carrying phone content so it never enters the TTS memory or disk cache.
     * The mark is kept for every [PhoneContentKind] until a kind's marks are cleared; callers
     * that know the kind pass it to [markSensitivePhrase] instead.
     */
    fun markSensitivePhrase(text: String?) {
        addSensitivePhrase(text, allPhoneKinds)
    }

    /** Marks [text] as phone content of [kind] so it never enters the TTS memory or disk cache. */
    fun markSensitivePhrase(text: String?, kind: PhoneContentKind) {
        addSensitivePhrase(text, setOf(kind))
    }

    /** Marks [text] as phone content of [kinds] so it never enters the TTS memory or disk cache. */
    fun markSensitivePhrase(text: String?, kinds: Set<PhoneContentKind>) {
        addSensitivePhrase(text, kinds)
    }

    /**
     * Marks a person's [name] of [kind]: unlike a marked phrase, even a short name keeps any
     * phrase that contains it as whole words ("Ik bel Anna") out of the cache.
     */
    fun markSensitiveName(name: String?, kind: PhoneContentKind) {
        addSensitivePhrase(name, setOf(kind), isName = true)
    }

    private fun addSensitivePhrase(text: String?, kinds: Set<PhoneContentKind>, isName: Boolean = false) {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (kinds.isEmpty()) return
        synchronized(sensitivePhrases) {
            val current = sensitivePhrases[clean]
            if (current == null) {
                sensitivePhrases[clean] = Mark(kinds.toMutableSet(), isName)
            } else {
                current.kinds.addAll(kinds)
                current.isName = current.isName || isName
            }
        }
    }

    /** True when [text] carries phone content (or contains a marked phrase) and must bypass the cache. */
    fun isSensitivePhrase(text: String?): Boolean {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        synchronized(sensitivePhrases) {
            if (sensitivePhrases.containsKey(clean)) return true
            return sensitivePhrases.entries.any { (marked, mark) ->
                marked.length >= MIN_CONTAINED_PHRASE_CHARS &&
                    (clean.contains(marked) || marked.contains(clean)) ||
                    mark.isName && containsWords(clean, marked)
            }
        }
    }

    /** True when [part] occurs in [text] bounded by non-letters on both sides. */
    private fun containsWords(text: String, part: String): Boolean =
        Regex("(?<![\\p{L}\\p{N}])${Regex.escape(part)}(?![\\p{L}\\p{N}])").containsMatchIn(text)

    /**
     * Marks every phrase of a turn that touched phone content so the online TTS cache skips it.
     * Each mark is tagged with the [PhoneContentKind] of the turn's phone source; a source
     * whose kind cannot be identified marks the phrase under every kind, so it is only dropped
     * once all phone kinds are off.
     */
    fun markOutputPhrases(input: TurnInput?, output: TurnOutput?) {
        val origin = turnContentOrigin(input, output)
        if (!origin.isPhoneContent) return
        val kinds = turnPhoneKinds(input, output)
        fun mark(text: String?) {
            if (text == null) return
            if (kinds == null) markSensitivePhrase(text) else markSensitivePhrase(text, kinds)
        }
        if (input is TurnInput.SystemTrigger) {
            mark(input.spokenTemplate)
            mark(input.text)
            input.untrustedBlocks.forEach { block -> mark(block) }
        }
        mark(output?.finalReply)
        output?.callAnnouncement?.name?.let { markSensitiveName(it, PhoneContentKind.CALLS) }
    }

    /** Drops every process-memory phone phrase mark (D-1: all phone kinds switched off, or reset). */
    fun clearSensitivePhrases() {
        synchronized(sensitivePhrases) { sensitivePhrases.clear() }
    }

    /** Drops only the marks tagged with revoked [kind]; other kinds' marks stay protected. */
    fun clearSensitivePhrases(kind: PhoneContentKind) {
        synchronized(sensitivePhrases) {
            val iterator = sensitivePhrases.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                entry.value.kinds.remove(kind)
                if (entry.value.kinds.isEmpty()) iterator.remove()
            }
        }
    }

    /** The phone kinds behind a turn's phone content, or null when any source kind is unknown. */
    private fun turnPhoneKinds(input: TurnInput?, output: TurnOutput?): Set<PhoneContentKind>? {
        var unknown = false
        val kinds = linkedSetOf<PhoneContentKind>()
        fun add(kind: PhoneContentKind?) {
            if (kind == null) unknown = true else kinds += kind
        }
        if (input is TurnInput.SystemTrigger && input.contentOrigin.isPhoneContent) {
            add(if (input.kind == MESSAGE_PLAYED_KIND) PhoneContentKind.MESSAGES else null)
        }
        output?.events?.forEach { event ->
            if (event.origin.isPhoneContent) add(eventContentKind(event.text, event.origin))
        }
        output?.toolOutcomes?.forEach { outcome ->
            if (outcome.contentOrigin.isPhoneContent) {
                add(toolPhoneKind(outcome.name, outcome.argumentsJson, outcome.resultJson))
            }
        }
        return if (unknown || kinds.isEmpty()) null else kinds
    }

    private fun toolPhoneKind(name: String, argumentsJson: String?, resultJson: String?): PhoneContentKind? =
        when (name.trim().lowercase(Locale.ROOT)) {
            "calendar", "calendar_change" -> PhoneContentKind.CALENDAR
            "messages", "send_message" -> PhoneContentKind.MESSAGES
            "call", "call_history" -> PhoneContentKind.CALLS
            "reminders" -> if (hasCalendarLink(argumentsJson, resultJson)) PhoneContentKind.CALENDAR else null
            else -> null
        }

    private const val PHONE_CALENDAR = "phone calendar"

    private val CARD_TOOLS = setOf("show_card", "show_list", "show_info")
    private val PHONE_REF = Regex("""(?<![\p{L}\p{N}])[ectr][1-9]\d*(?![\p{L}\p{N}])""")
    private val PHONE_CONTEXT_ATTRIBUTES = listOf("next", "unread", "call")
    private val STRIP_ON_SCREEN = Regex(""" screen="(?:[^"]*; )?strip """)
    private val PHONE_REF_ON_SCREEN = Regex(""" screen="[^"]*(?<![\p{L}\p{N}])[ect][1-9]\d*(?![\p{L}\p{N}])""")

    /** A proposal line whose summary is one of `send_message`'s. */
    private val MESSAGE_PROPOSAL_LINE = Regex("""^proposal \S+ \((?:Reply to |Message to )""")

    private val UNTRUSTED_JSON = Regex("""["']?untrusted["']?\s*:\s*true""")

    private fun hasCalendarLink(argumentsJson: String?, resultJson: String?): Boolean {
        if (!resultJson.isNullOrBlank() && resultJson.contains(PHONE_CALENDAR)) return true
        if (argumentsJson.isNullOrBlank()) return false
        val args = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: return false
        return args.has("at") || args.has("in_min")
    }
}
