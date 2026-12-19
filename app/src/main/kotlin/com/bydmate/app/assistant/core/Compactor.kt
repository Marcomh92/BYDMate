package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.safety.ActionTarget

/** One committed exchange of a conversation: the driver's words and the reply that answered them. */
data class Exchange(val driver: String, val answer: String)

/**
 * Deterministic compaction digest of a conversation (Section 4.14).
 *
 * When the history passes [AssistantBudgets.COMPACTION_MAX_HISTORY_BYTES] or
 * [AssistantBudgets.COMPACTION_MAX_MESSAGES], [ConversationStore] replaces the conversation with
 * a new session seeded with [digest]: the last [MAX_EXCHANGES] exchanges clipped, the refs still
 * relevant, the open items (pending confirmation, visible card) and this conversation's memory
 * changes. The same inputs always produce the same text: no clock or randomness is read.
 */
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
     * the pending exchange instead of starting or flushing one. The answer is the last non-empty
     * assistant text of the exchange: either the final reply, or the spoken reply of a response
     * whose tool calls are all final-when-ok (Section 4.3 step 3d; a non-final round's unspoken
     * lead-in is overridden by the final reply when it has text, and remains only when a turn
     * fails without a final reply).
     */
    fun exchanges(history: List<LlmMessage>): List<Exchange> {
        val result = mutableListOf<Exchange>()
        var pendingDriver: String? = null
        var lastAnswer = ""
        fun flush() {
            val driver = pendingDriver
            if (driver != null) result += Exchange(driver, lastAnswer)
            pendingDriver = null
            lastAnswer = ""
        }
        history.forEach { message ->
            when (message) {
                is LlmMessage.User -> {
                    val driver = driverText(message.content)
                    if (driver != null) {
                        flush()
                        pendingDriver = driver
                    }
                }
                is LlmMessage.Assistant -> {
                    val content = message.content?.trim().orEmpty()
                    if (pendingDriver != null && content.isNotEmpty()) lastAnswer = content
                }
                else -> Unit
            }
        }
        flush()
        return result
    }

    /** The last exchange of [history] with a non-blank answer, or null; used for "earlier today". */
    fun lastExchange(history: List<LlmMessage>): Exchange? =
        exchanges(history).lastOrNull { it.driver.isNotBlank() && it.answer.isNotBlank() }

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
        if (screen != null) items += "visible card " + screen.toScreenText()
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

        private val DRIVER_TAG = Regex("""<driver(?:\s[^>]*)?>(.*?)</driver>""", RegexOption.DOT_MATCHES_ALL)
        private val PICK_TAG = Regex("""<driver_pick(?:\s[^>]*)?>(.*?)</driver_pick>""", RegexOption.DOT_MATCHES_ALL)
        private val TRIGGER_TAG = Regex("""<system_trigger(?:\s[^>]*)?>(.*?)</system_trigger>""", RegexOption.DOT_MATCHES_ALL)
        private val REF_PATTERN = Regex("\\b[pcaw][1-9]\\d*\\b")
        private val WHITESPACE = Regex("\\s+")

        private fun describeProposal(action: String, target: ActionTarget, conversation: Conversation): String =
            when (target) {
                is ActionTarget.Entity -> {
                    val name = entityName(conversation.entityStore, target.ref)
                    if (name != null) "$action ${target.ref.value} \"$name\"" else "$action ${target.ref.value}"
                }
                is ActionTarget.VehicleCommand ->
                    if (target.value != null) "$action ${target.command} ${target.value}" else "$action ${target.command}"
                ActionTarget.ForgetAll -> "$action all memory"
                is ActionTarget.CalendarWrite -> "$action ${target.key}"
                is ActionTarget.MessageWrite -> "$action ${target.key}"
            }

        private fun describeRef(conversation: Conversation, ref: EntityRef): String? {
            val name = entityName(conversation.entityStore, ref) ?: return null
            return "${ref.value} \"$name\" (${entityKindWire(ref.kind)})"
        }

        private fun entityName(store: EntityStore, ref: EntityRef): String? {
            val entity = store.get(ref) ?: return null
            val raw = when (entity) {
                is Entity.Place -> entity.name
                is Entity.Contact -> entity.name
                is Entity.Address -> entity.formatted
                is Entity.Weather -> entity.location
            }
            val name = clip(oneLine(raw), MAX_NAME_CHARS)
            return name.ifEmpty { null }
        }

        private fun driverText(content: String): String? {
            DRIVER_TAG.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            PICK_TAG.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            TRIGGER_TAG.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            return null
        }

        private fun oneLine(text: String): String = text.replace(WHITESPACE, " ").replace('"', '\'').trim()

        private fun clip(text: String, max: Int): String =
            if (text.length <= max) text else text.take((max - 3).coerceAtLeast(0)).trimEnd() + "..."
    }
}
