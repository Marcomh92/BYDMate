package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import java.util.UUID

/**
 * Owns the live conversation and its Section 4.14 lifetime.
 *
 * [acquire] reuses the live conversation or starts a new one when:
 * - the driver has been idle longer than `assistant_idle_minutes` — unless [ScreenState]
 *   reports a visible list or confirmation card (idle expiry is suspended while one is shown),
 *   or the gate holds a visible confirmation;
 * - the model-facing settings changed ([AssistantSettings.modelFacingSignature], AV-15);
 * - the history is compacted (Section 4.14; [compactIfNeeded] normally does this right after
 *   a turn, [acquire] covers a missed check).
 *
 * On idle expiry the last exchange is kept as an "earlier today" digest when
 * `assistant_earlier_today` is on ([EarlierTodayStore]); a settings-changed or compacted
 * successor carries the entity store, presentation log, gate, memory guard, queued events,
 * turn counter and memory changes of the conversation it replaces, and the compaction digest
 * becomes part of the new session's System[1] (Section 4.14: the entity store survives
 * compaction; refs stay valid).
 *
 * All methods are safe to call from the main thread and the turn coroutine: the state is
 * guarded by the store's monitor. [acquire] reads settings and the System[1] pull seams (driver
 * memory, earlier-today prefs, car passport) under that monitor, so the engine calls it off the
 * main thread.
 */
@Suppress("TooManyFunctions", "LongParameterList") // lifetime transitions plus the small read helpers
class ConversationStore(
    private val settings: AssistantSettings,
    private val screenState: ScreenState,
    private val assembler: ContextAssembler,
    private val earlierToday: EarlierTodayStore? = null,
    private val compactor: Compactor = Compactor(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private var live: Conversation? = null

    /** The live conversation, or null before the first turn and after [invalidate]. */
    @Synchronized
    fun current(): Conversation? = live

    /**
     * Returns the conversation for a turn starting at monotonic time [now] (ms): the live one
     * when it is still valid, otherwise a new one. Pulls pending [ScreenState] events into the
     * conversation; events of an ended conversation are discarded, and a suspended idle expiry
     * returns the live conversation without touching its activity time, so the idle window keeps
     * counting from the last real activity.
     */
    @Synchronized
    fun acquire(now: Long = clock()): Conversation {
        val existing = live
        if (existing != null) {
            existing.recordEvents(screenState.drainEvents())
            if (expirySuspended(existing, now)) return existing
            if (isIdleExpired(existing, now)) {
                recordEarlierToday(existing)
                live = null
            } else if (modelFacingChanged(existing)) {
                live = null
            } else if (compactor.shouldCompact(existing)) {
                return compactLocked(existing, now)
            } else {
                existing.touchAt(now, wallClock())
                return existing
            }
        }
        // Stale screen events of the ended conversation never reach the new one.
        screenState.drainEvents()
        val created = buildConversation(now)
        live = created
        return created
    }

    /**
     * Compacts the live conversation when its history passed the Section 4.14 limits: builds the
     * deterministic digest, replaces the conversation with a new session seeded with it and
     * returns true. Call after a turn commits; a no-op without a live conversation.
     */
    @Synchronized
    fun compactIfNeeded(now: Long = clock()): Boolean {
        val conversation = live ?: return false
        if (!compactor.shouldCompact(conversation)) return false
        compactLocked(conversation, now)
        return true
    }

    /** Ends the live conversation without an "earlier today" digest; the next acquire starts fresh. */
    @Synchronized
    fun invalidate() {
        live = null
    }

    /** Clears the "earlier today" digests; the forget-everything seam (Section 4.12). */
    fun clearEarlierToday() {
        earlierToday?.clear()
    }

    private fun compactLocked(conversation: Conversation, now: Long): Conversation {
        conversation.recordEvents(screenState.drainEvents())
        val digest = compactor.digest(conversation, screenState.visibleCard())
        val successor = buildConversation(now = now, predecessor = conversation, digest = digest)
        live = successor
        return successor
    }

    private fun expirySuspended(conversation: Conversation, now: Long): Boolean =
        screenState.isIdleExpirySuspended() || conversation.gate.hasVisibleConfirmation(now)

    private fun isIdleExpired(conversation: Conversation, now: Long): Boolean {
        val idleMs = now - conversation.lastActivityAtMs
        if (idleMs <= 0L) return false
        return idleMs > settings.idleMinutes() * MINUTE_MS
    }

    private fun modelFacingChanged(conversation: Conversation): Boolean =
        settings.modelFacingSignature() != conversation.modelFacingSignature

    private fun recordEarlierToday(conversation: Conversation) {
        if (!settings.earlierTodayEnabled()) return
        val store = earlierToday ?: return
        val exchange = compactor.lastExchange(conversation.history) ?: return
        store.remember(
            EarlierTodayEntry(
                atMs = conversation.lastActivityWallMs,
                driver = exchange.driver,
                answer = exchange.answer,
            ),
        )
    }

    private fun buildConversation(now: Long, predecessor: Conversation? = null, digest: String = ""): Conversation {
        val presentationLog = predecessor?.presentationLog ?: PresentationLog(clock)
        val gate = predecessor?.gate ?: SensitiveActionGate(presentationLog, clock)
        val wall = wallClock()
        return Conversation(
            id = idGenerator(),
            createdAtMs = now,
            systemMessages = assembler.sessionSystem(nowMs = wall, digest = digest).toMessages(),
            entityStore = predecessor?.entityStore ?: EntityStore(),
            presentationLog = presentationLog,
            gate = gate,
            memoryGuard = predecessor?.memoryGuard ?: MemoryWriteGuard(),
            modelFacingSignature = settings.modelFacingSignature(),
            initialHistory = emptyList(),
            lastActivityAtMs = now,
            lastActivityWallMs = wall,
            nextTurnId = predecessor?.nextTurnId ?: 0L,
            initialEvents = predecessor?.drainEvents().orEmpty(),
            initialMemoryChanges = predecessor?.memoryChanges.orEmpty(),
            clock = clock,
            wallClock = wallClock,
        )
    }

    companion object {
        private const val MINUTE_MS = 60_000L
    }
}
