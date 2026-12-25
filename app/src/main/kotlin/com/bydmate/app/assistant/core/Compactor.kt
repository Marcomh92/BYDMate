package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.assistant.llm.contentOrigin
import com.bydmate.app.assistant.safety.ActionTarget
import org.json.JSONObject

/**
 * One committed exchange of a conversation: the driver's words and the reply that answered them.
 * [phoneContent] is true when the exchange touched link content (Section 4.10, item 16); its
 * [driver] and [answer] then both hold [PhoneContentPolicy.OMITTED] instead of the real text.
 */
data class Exchange(val driver: String, val answer: String, val phoneContent: Boolean = false)

/**
 * Deterministic compaction digest of a conversation (Section 4.14).
 *
 * When the history passes [AssistantBudgets.COMPACTION_MAX_HISTORY_BYTES] or
 * [AssistantBudgets.COMPACTION_MAX_MESSAGES], [ConversationStore] replaces the conversation with
 * a new session seeded with [digest]: the last [MAX_EXCHANGES] exchanges clipped, the refs still
 * relevant, the open items (pending confirmation, visible card) and this conversation's memory
 * changes. The same inputs always produce the same text: no clock or randomness is read.
 */
@Suppress("TooManyFunctions") // history assembly, digest rendering and link-content filtering
class Compactor {
    /** True when [conversation] history passed either compaction limit (Section 4.14). */
    fun shouldCompact(conversation: Conversation): Boolean =
        conversation.historySize > AssistantBudgets.COMPACTION_MAX_MESSAGES ||
            historyBytes(conversation.history) > AssistantBudgets.COMPACTION_MAX_HISTORY_BYTES

    /** UTF-8 bytes of [history] as the 40 KB limit counts them: message text, tool calls and provider metadata. */
    fun historyBytes(history: List<LlmMessage>): Long {
        var total = 0L
        history.forEach { message ->
            total += when (message) {
                is LlmMessage.System -> utf8Length(message.content)
                is LlmMessage.User -> utf8Length(message.content)
                is LlmMessage.Tool -> utf8Length(message.toolCallId) + utf8Length(message.content)
                is LlmMessage.Assistant -> (message.content?.let { utf8Length(it) } ?: 0) +
                    message.toolCalls.sumOf { utf8Length(it.id) + utf8Length(it.name) + utf8Length(it.arguments) } +
                    providerMetadataBytes(message.metadata)
            }
        }
        return total
    }

    /**
     * Builds the deterministic digest for a compacted session, or blank when the conversation
     * carries nothing worth keeping. [screen] is the card currently visible (open items).
     */
    fun digest(conversation: Conversation, screen: VisibleCard? = null): String {
        val exchanges = exchanges(conversation.history).takeLast(MAX_EXCHANGES)
        val sections = mutableListOf<String>()
        sections += exchangeLines(exchanges)
        relevantRefs(conversation, exchanges, screen)
            .takeIf { it.isNotEmpty() }
            ?.let { sections += "Refs still known: " + it.joinToString("; ") }
        openItems(conversation, screen)
            .takeIf { it.isNotEmpty() }
            ?.let { sections += "Open items: " + it.joinToString("; ") }
        conversation.memoryChanges.takeLast(MAX_MEMORY_CHANGES)
            .takeIf { it.isNotEmpty() }
            ?.let { changes ->
                sections += "Memory changes in this conversation: " +
                    changes.joinToString("; ") { clip(oneLine(it), MAX_CHANGE_CHARS) }
            }
        val body = sections.filter { it.isNotEmpty() }.joinToString("\n")
        return if (body.isEmpty()) "" else "$HEADER\n$body"
    }

    /**
     * Every committed driver exchange of [history], oldest first.
     *
     * A user message without a driver block (the soft-deadline `<note>` of Appendix B) continues
     * the pending exchange instead of starting or flushing one. A `<driver_action .../>` turn
     * (CARD_ACTION) starts its own exchange too. The answer is the last non-empty assistant text
     * of the exchange that was actually spoken: a response marked [LlmMessage.Assistant.spoken]
     * whose calls are empty, or whose calls are all final-when-ok and all succeeded with
     * terminal results (Section 4.3 step 3d). Text alongside non-final tool calls, and partial
     * text committed unspoken after a failed or cancelled turn, never becomes the answer.
     * Exchanges whose turn is tainted by untrusted output (a `web_search` call or an
     * `untrusted:true` result) are skipped so "earlier today" never carries text shaped by
     * untrusted content. An exchange that touched link content ([PhoneContentPolicy.isLinkContentExchange]
     * or a SYSTEM read-out) is replaced by [PhoneContentPolicy.OMITTED] (Section 4.10, item 16).
     */
    fun exchanges(history: List<LlmMessage>): List<Exchange> = ExchangeCollector().collect(history)

    /** Single-pass scanner that accumulates the committed exchanges of one history. */
    private inner class ExchangeCollector {
        private val exchanges = mutableListOf<Exchange>()
        private val calls = mutableMapOf<String, LlmToolCall>()
        private var pendingDriver: String? = null
        private var lastAnswer = ""
        private var tainted = false
        private var phoneContent = false

        fun collect(history: List<LlmMessage>): List<Exchange> {
            history.forEachIndexed { index, message -> onMessage(history, index, message) }
            flush()
            return exchanges
        }

        private fun onMessage(history: List<LlmMessage>, index: Int, message: LlmMessage) {
            when (message) {
                is LlmMessage.User -> onUser(message)
                is LlmMessage.Assistant -> onAssistant(history, index, message)
                is LlmMessage.Tool -> onTool(message)
                else -> Unit
            }
        }

        private fun onUser(message: LlmMessage.User) {
            val driver = driverText(message.content) ?: return
            flush()
            pendingDriver = driver
            val origin = message.contentOrigin
            if (origin == ContentOrigin.THIRD_PARTY) tainted = true
            if (origin.isPhoneContent) phoneContent = true
        }

        private fun onAssistant(history: List<LlmMessage>, index: Int, message: LlmMessage.Assistant) {
            val origin = message.contentOrigin
            if (origin == ContentOrigin.THIRD_PARTY) tainted = true
            if (origin.isPhoneContent) phoneContent = true
            message.toolCalls.forEach { call ->
                calls[call.id] = call
                val callOrigin = PhoneContentPolicy.toolCallOrigin(call.name, call.arguments)
                if (callOrigin == ContentOrigin.THIRD_PARTY) tainted = true
                if (callOrigin.isPhoneContent) phoneContent = true
            }
            val content = message.content?.trim().orEmpty()
            if (pendingDriver == null || content.isEmpty()) return
            val spoken = message.spoken &&
                (message.toolCalls.isEmpty() || isSpokenFinalToolResponse(history, index, message))
            if (spoken) lastAnswer = content
        }

        private fun onTool(message: LlmMessage.Tool) {
            val content = message.content
            val call = calls[message.toolCallId]
            var origin = message.contentOrigin
            if (call != null) {
                origin = origin.merge(PhoneContentPolicy.toolContentOrigin(call.name, call.arguments, content))
            }
            if (origin == ContentOrigin.THIRD_PARTY || isUntrustedToolResult(content)) tainted = true
            if (origin.isPhoneContent) phoneContent = true
        }

        private fun flush() {
            val driver = pendingDriver
            if (driver != null && !tainted) {
                exchanges += if (phoneContent) {
                    Exchange(PhoneContentPolicy.OMITTED, PhoneContentPolicy.OMITTED, phoneContent = true)
                } else {
                    Exchange(driver, lastAnswer)
                }
            }
            pendingDriver = null
            lastAnswer = ""
            tainted = false
            phoneContent = false
            calls.clear()
        }
    }

    /** True when an assistant message with tool calls was a spoken final-when-ok reply. */
    private fun isSpokenFinalToolResponse(
        history: List<LlmMessage>,
        assistantIndex: Int,
        message: LlmMessage.Assistant,
    ): Boolean {
        if (message.toolCalls.isEmpty()) return false
        if (message.toolCalls.any { it.name !in FINAL_WHEN_OK_TOOLS }) return false
        val results = LinkedHashMap<String, String>()
        var index = assistantIndex + 1
        while (index < history.size && history[index] is LlmMessage.Tool) {
            val tool = history[index] as LlmMessage.Tool
            if (tool.toolCallId !in results) results[tool.toolCallId] = tool.content
            index++
        }
        return message.toolCalls.all { call ->
            val raw = results[call.id] ?: return@all false
            val payload = runCatching { JSONObject(raw) }.getOrNull() ?: return@all false
            val status = payload.optString("status")
            payload.optBoolean("ok", false) &&
                status !in NON_TERMINAL_STATUSES &&
                !status.startsWith(BLOCKED_STATUS_PREFIX)
        }
    }

    private fun isUntrustedToolResult(content: String): Boolean {
        val payload = runCatching { JSONObject(content) }.getOrNull()
        if (payload?.optBoolean("untrusted", false) == true) return true
        return UNTRUSTED_RESULT_PATTERN.containsMatchIn(content)
    }

    /**
     * The last exchange of [history] with a non-blank answer and without phone content, or null;
     * used for "earlier today", where an omitted exchange would say nothing.
     */
    fun lastExchange(history: List<LlmMessage>): Exchange? =
        exchanges(history).lastOrNull { !it.phoneContent && it.driver.isNotBlank() && it.answer.isNotBlank() }

    private fun exchangeLines(exchanges: List<Exchange>): String =
        if (exchanges.isEmpty()) {
            ""
        } else {
            buildString {
                append("Recent exchanges:")
                exchanges.forEach { exchange ->
                    append("\n- driver: \"").append(clip(oneLine(exchange.driver), MAX_EXCHANGE_CHARS)).append('"')
                    append(" -> you: \"").append(clip(oneLine(exchange.answer), MAX_EXCHANGE_CHARS)).append('"')
                }
            }
        }

    private fun relevantRefs(
        conversation: Conversation,
        exchanges: List<Exchange>,
        screen: VisibleCard?,
    ): List<String> {
        val ordered = LinkedHashSet<EntityRef>()
        if (screen != null) {
            screen.ref?.let { ordered += it }
            screen.options.forEach { option -> option.ref?.let { ordered += it } }
        }
        conversation.gate.proposals().filter { it.isOpen }.forEach { proposal ->
            (proposal.target as? ActionTarget.Entity)?.ref?.let { ordered += it }
        }
        exchanges.forEach { exchange ->
            REF_PATTERN.findAll("${exchange.driver} ${exchange.answer}").forEach { match ->
                EntityRef.parseOrNull(match.value)?.takeIf { !it.isRoute }?.let { ordered += it }
            }
        }
        conversation.presentationLog.all().asReversed().forEach { record -> ordered += record.ref }
        return ordered.mapNotNull { ref -> describeRef(conversation, ref) }.take(MAX_REFS)
    }

    private fun openItems(conversation: Conversation, screen: VisibleCard?): List<String> {
        val items = mutableListOf<String>()
        conversation.gate.proposals().filter { it.isOpen }.forEach { proposal ->
            items += "confirmation pending for " + describeProposal(proposal.action.wire, proposal.target, conversation)
        }
        // Id and kind only: a card's title and rows can come from phone data, and the digest is
        // persisted. `<context screen>` still shows the card's text while it is visible.
        if (screen != null) items += "visible card ${screen.id} ${screen.tag()}"
        return items
    }

    companion object {
        /** Header line of the compaction digest block appended to the new session's System[1]. */
        const val HEADER =
            "CONVERSATION SO FAR (summary after compaction; older tool results are gone, these entity refs still work)"

        /** Number of last exchanges the digest keeps (Section 4.14). */
        const val MAX_EXCHANGES = 3

        /** Maximum characters of each clipped driver text or answer in the digest. */
        const val MAX_EXCHANGE_CHARS = 160

        /** Maximum relevant refs listed in the digest. */
        const val MAX_REFS = 8

        /** Maximum memory changes listed in the digest (newest kept). */
        const val MAX_MEMORY_CHANGES = 10

        /** Maximum characters of one memory change summary. */
        const val MAX_CHANGE_CHARS = 120

        /** Maximum characters of an entity name in the digest. */
        const val MAX_NAME_CHARS = 60

        private val REF_PATTERN = Regex("\\b[pcawert][1-9]\\d*\\b")
        private val UNTRUSTED_RESULT_PATTERN = Regex("""["']?untrusted["']?\s*:\s*true""")
        private val WHITESPACE = Regex("\\s+")
        private val FINAL_WHEN_OK_TOOLS = setOf(
            "show_card",
            "show_list",
            "show_info",
            "close_card",
            "remember",
            "forget",
            "end_conversation",
        )
        private val NON_TERMINAL_STATUSES =
            setOf(
                "needs_confirmation",
                "choose_number",
                "multiple",
                "contacts_loading",
                "needs_final_destination",
            )
        private const val BLOCKED_STATUS_PREFIX = "blocked_"

        private fun describeProposal(action: String, target: ActionTarget, conversation: Conversation): String =
            when (target) {
                is ActionTarget.Entity -> {
                    val name = entityName(conversation.entityStore, target.ref)
                    if (name != null) "$action ${target.ref.value} \"$name\"" else "$action ${target.ref.value}"
                }
                is ActionTarget.VehicleCommand -> {
                    val value = target.value?.let { ContextSanitizer.maskPhoneNumbers(it) }
                    if (value != null) "$action ${target.command} $value" else "$action ${target.command}"
                }
                ActionTarget.ForgetAll -> "$action all memory"
                // Write keys can hold phone ids or text; the persisted digest names the action only.
                is ActionTarget.CalendarWrite,
                is ActionTarget.MessageWrite,
                is ActionTarget.ReminderWrite,
                -> action
            }

        private fun describeRef(conversation: Conversation, ref: EntityRef): String? {
            val name = entityName(conversation.entityStore, ref) ?: return null
            return "${ref.value} \"$name\" (${entityKindWire(ref.kind)})"
        }

        /**
         * Entities carry phone content when they came from the calendar, contacts, messages or
         * a route; without an entity-level origin mark no entity name is written into the
         * persisted digest, so only the opaque ref (content-free) can be described.
         */
        @Suppress("FunctionOnlyReturningConstant") // entity names stay withheld until entities carry an origin mark
        private fun entityName(@Suppress("UNUSED_PARAMETER") store: EntityStore, @Suppress("UNUSED_PARAMETER") ref: EntityRef): String? =
            null

        private fun oneLine(text: String): String =
            ContextSanitizer.maskPhoneNumbers(text.replace(WHITESPACE, " ").replace('"', '\'').trim())

        private fun clip(text: String, max: Int): String =
            if (text.length <= max) text else text.take((max - 3).coerceAtLeast(0)).trimEnd() + "..."
    }
}

private val DRIVER_TAG = Regex("""<driver(?:\s[^>]*)?>(.*?)</driver>""", RegexOption.DOT_MATCHES_ALL)
private val PICK_TAG = Regex("""<driver_pick(?:\s[^>]*)?>(.*?)</driver_pick>""", RegexOption.DOT_MATCHES_ALL)
private val TRIGGER_TAG = Regex("""<system_trigger(?:\s[^>]*)?>(.*?)</system_trigger>""", RegexOption.DOT_MATCHES_ALL)
private val ACTION_TAG = Regex("""<driver_action\b([^>]*)/>""", RegexOption.DOT_MATCHES_ALL)
private val ACTION_ATTR = Regex("([A-Za-z_][A-Za-z0-9_-]*)=\"([^\"]*)\"")

/** The driver line of a user message: a driver/pick/trigger tag text or a CARD_ACTION block, else null. */
private fun driverText(content: String): String? {
    DRIVER_TAG.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    PICK_TAG.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    TRIGGER_TAG.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    ACTION_TAG.find(content)?.let { match -> return actionText(match.groupValues[1]) }
    return null
}

/** Readable driver line for a CARD_ACTION `<driver_action .../>` block. */
private fun actionText(attributes: String): String {
    val values = ACTION_ATTR.findAll(attributes).associate { match ->
        match.groupValues[1] to match.groupValues[2]
    }
    val button = values["button"]?.trim()?.takeIf { it.isNotEmpty() }
    val result = values["result"]?.trim()?.takeIf { it.isNotEmpty() }
    val parts = listOfNotNull(button, result)
    return if (parts.isEmpty()) "card action" else "card button " + parts.joinToString(": ")
}
