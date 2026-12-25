package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.tools.CapabilityAvailability

/**
 * One live assistant conversation (Sections 4.2, 4.8, 4.14).
 *
 * A conversation is one LLM session: it owns the session-frozen [systemMessages] (System[0]
 * and System[1], AV-08), the append-only [history] of committed messages, the entity store,
 * presentation log, sensitive-action gate and memory write guard, the harness event queue and
 * this conversation's memory changes. [id] is the stable `session_id` sent to OpenRouter for
 * the life of the conversation.
 *
 * Created only by [ConversationStore]. A conversation ends when the driver has been idle
 * longer than `assistant_idle_minutes` (unless idle expiry is suspended), when a model-facing
 * setting changed (AV-15), or when its history was compacted. Compaction hands the entity
 * store, presentation log, gate, memory guard, event queue, turn counter and memory changes
 * to the successor conversation (Section 4.14: the entity store survives compaction); idle
 * expiry drops them with the conversation. A compaction successor also keeps its
 * predecessor's persisted [capabilities] snapshot so System[0]'s capability lines keep
 * matching the tool registry's offered set (Section 4.10 items 7 and 8, AV-08/AV-22).
 *
 * [chainId] is the session transcript chain this conversation belongs to: the conversation
 * context sent to the LLM API. A conversation that opens a context starts a fresh chain (its
 * own id); a compaction successor inherits its predecessor's [chainId], while idle expiry and a
 * model-facing settings change start fresh chains with the new conversation.
 */
@Suppress("TooManyFunctions", "LongParameterList") // small state-holder API; internal aggregate created only by ConversationStore
class Conversation internal constructor(
    val id: String,
    /** Monotonic time (ms) when the conversation was created. */
    val createdAtMs: Long,
    /** The two frozen system messages of this session, System[0] then System[1] (Section 4.5, AV-08). */
    val systemMessages: List<LlmMessage.System>,
    /**
     * Persisted capability snapshot fixed when the session started (Section 4.10 item 8, AV-22);
     * a compaction successor inherits its predecessor's so System[0] matches the offered tools.
     */
    val capabilities: CapabilityAvailability,
    /** Entities of this conversation; survives compaction, dies with the conversation (Section 4.8). */
    val entityStore: EntityStore,
    /** Presentations of this conversation; survives compaction, dies with the conversation (Section 4.8). */
    val presentationLog: PresentationLog,
    /** Sensitive-action gate of this conversation; survives compaction, dies with the conversation (Section 4.9). */
    val gate: SensitiveActionGate,
    /** Memory write guard of this conversation (AV-09). */
    val memoryGuard: MemoryWriteGuard,
    /** Snapshot of the model-facing settings [id] was started with; a change starts a new conversation (AV-15). */
    internal val modelFacingSignature: String,
    initialHistory: List<LlmMessage>,
    lastActivityAtMs: Long,
    lastActivityWallMs: Long,
    nextTurnId: Long,
    initialEvents: List<ConversationEvent>,
    initialMemoryChanges: List<String>,
    private val clock: () -> Long,
    private val wallClock: () -> Long,
    /** Session transcript chain inherited by a compaction successor; defaults to this conversation's own id. */
    val chainId: String = id,
) {
    private val historyList = ArrayList(initialHistory)
    private val eventList = ArrayList(initialEvents)
    private val memoryChangeList = ArrayList(initialMemoryChanges)
    private var turnCounter = nextTurnId
    private var lastActivity = lastActivityAtMs
    private var lastActivityWall = lastActivityWallMs

    /** Snapshot of the committed conversation history, oldest first. */
    val history: List<LlmMessage>
        @Synchronized get() = historyList.toList()

    /** Number of committed history messages (compaction threshold check). */
    val historySize: Int
        @Synchronized get() = historyList.size

    /** Monotonic time (ms) of the last activity; idle expiry counts from here. */
    val lastActivityAtMs: Long
        @Synchronized get() = lastActivity

    /** Wall-clock time (epoch ms) of the last activity; stamps earlier-today digest entries. */
    val lastActivityWallMs: Long
        @Synchronized get() = lastActivityWall

    /** Snapshot of this conversation's recorded memory changes, oldest first (compaction digest). */
    val memoryChanges: List<String>
        @Synchronized get() = memoryChangeList.toList()

    /** The next turn id [allocateTurnId] will return; carried into the compacted successor. */
    internal val nextTurnId: Long
        @Synchronized get() = turnCounter

    /** Allocates the next turn id of this conversation; ids continue across compaction. */
    @Synchronized
    fun allocateTurnId(): Long = ++turnCounter

    /** Appends committed messages to the history (AV-07, AV-08: append-only within a session) and marks activity. */
    @Synchronized
    fun append(messages: List<LlmMessage>) {
        if (messages.isEmpty()) return
        historyList.addAll(messages)
        touchLocked()
    }

    /** Appends one committed message to the history and marks activity. */
    fun append(message: LlmMessage) = append(listOf(message))

    /**
     * Appends committed messages without marking driver activity (Section 4.8.5): SYSTEM turns
     * are things the app noticed or said, so the idle timeout keeps counting from the last real
     * driver turn.
     */
    @Synchronized
    fun appendWithoutActivity(messages: List<LlmMessage>) {
        if (messages.isEmpty()) return
        historyList.addAll(messages)
    }

    /** Appends one committed message without marking driver activity. */
    fun appendWithoutActivity(message: LlmMessage) = appendWithoutActivity(listOf(message))

    /**
     * Queues a harness event line stamped at [atMs] (wall-clock milliseconds) with its content
     * [origin] (D-9) for the next turn's `<events>`.
     */
    @Synchronized
    fun recordEvent(
        text: String,
        atMs: Long = wallClock(),
        origin: ContentOrigin = ContentOrigin.CAR,
    ) {
        eventList += ConversationEvent(text, atMs, origin)
    }

    /** Queues [event] for the next turn's `<events>`. */
    @Synchronized
    fun recordEvent(event: ConversationEvent) {
        eventList += event
    }

    /** Queues [events] in order. */
    @Synchronized
    fun recordEvents(events: List<ConversationEvent>) {
        eventList.addAll(events)
    }

    /** Returns and clears the queued events, oldest first. */
    @Synchronized
    fun drainEvents(): List<ConversationEvent> {
        if (eventList.isEmpty()) return emptyList()
        val drained = eventList.toList()
        eventList.clear()
        return drained
    }

    /** Records a summary of one memory change made in this conversation; the compaction digest carries it. */
    @Synchronized
    fun recordMemoryChange(summary: String) {
        val text = summary.trim()
        if (text.isNotEmpty()) memoryChangeList += text
    }

    /** Marks activity at monotonic [nowMs] and wall-clock [wallMs]. */
    internal fun touchAt(nowMs: Long, wallMs: Long) {
        synchronized(this) {
            lastActivity = nowMs
            lastActivityWall = wallMs
        }
    }

    private fun touchLocked() {
        lastActivity = clock()
        lastActivityWall = wallClock()
    }
}
