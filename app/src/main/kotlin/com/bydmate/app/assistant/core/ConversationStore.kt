package com.bydmate.app.assistant.core

import android.content.SharedPreferences
import android.util.Log
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.tools.CapabilityAvailability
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
 * compaction; refs stay valid). A genuinely new conversation resolves the persisted capability
 * snapshot once ([resolveCapabilities]) and shares it between System[0] and [onSessionStart];
 * a compaction successor keeps its predecessor's snapshot so System[0]'s capability lines
 * still name only the offered tools (Section 4.10 items 7 and 8, AV-08/AV-22).
 *
 * All methods are safe to call from the main thread and the turn coroutine: the state is
 * guarded by the store's monitor. [acquire] reads settings and the System[1] pull seams (driver
 * memory, earlier-today prefs, car passport) under that monitor, so the engine calls it off the
 * main thread.
 *
 * Transcript chain lifecycle (item 1 D1): a conversation that opens a context starts a fresh
 * chain and binds it through [SessionTranscriptRecorder.onSessionBound]; idle expiry and a
 * model-facing settings change close the previous chain ([SessionTranscriptRecorder.onChainClosed]);
 * a compaction successor inherits its predecessor's chain id and records the compaction marker
 * through [SessionTranscriptRecorder.onCompaction] without finalizing the parent chain.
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
    private val transcript: SessionTranscriptRecorder? = null,
    /**
     * True while a call is active or ringing: suspends the conversation idle timer (Section 4.10
     * item 12). Defaults to the [CallActivityProbe] kept by the call-state port.
     */
    private val isCallActive: () -> Boolean = { CallActivityProbe.active() },
    /**
     * Resolves the persisted capability snapshot once when [acquire] starts a new conversation
     * (Section 4.10 items 7 and 8, AV-08/AV-22). The same snapshot feeds [onSessionStart] and
     * System[0], and compaction successors reuse their predecessor's snapshot instead of
     * resolving again. Defaults to the no-phone snapshot.
     */
    private val resolveCapabilities: () -> CapabilityAvailability = { CapabilityAvailability() },
    /**
     * Called with the new conversation's frozen capability snapshot when [acquire] starts a new
     * conversation (the first one, an idle expiry or a model-facing settings change), never for
     * a compaction successor. The tool registry refreshes its persisted capability snapshot here
     * so the offered tool set is fixed per session and matches System[0]'s capability lines
     * (Section 4.10 items 7 and 8, AV-08/AV-22).
     */
    private val onSessionStart: (CapabilityAvailability) -> Unit = {},
) {
    private var live: Conversation? = null

    /**
     * Missed calls not yet part of a conversation (plan CLL-13): [acquire] gives each caller a
     * `c<n>` ref of the conversation it returns and records the event there, so the event and
     * its ref never end up in different conversations.
     */
    private val pendingMissedCalls = ArrayList<PendingMissedCall>()

    private class PendingMissedCall(val contact: Entity.Contact, val atMs: Long, val origin: ContentOrigin)

    /** Phone content permissions last observed for clearing queued events on a switch-off (D-1). */
    private var phonePermissions: PhoneContentPermissions = settings.phoneContentPermissions()

    private val phoneContentListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in PHONE_CONTENT_KEYS) onPhoneContentSettingsChanged()
    }

    init {
        settings.registerPhoneContentListener(phoneContentListener)
    }

    /**
     * D-1 revocation: when a phone content kind switches off, drops queued events of that kind
     * from the live conversation so cleared calendar, message or call lines never reach the
     * next turn's `<events>`.
     */
    private fun onPhoneContentSettingsChanged() {
        val next = settings.phoneContentPermissions()
        val previous = synchronized(this) {
            val old = phonePermissions
            phonePermissions = next
            old
        }
        for (kind in PhoneContentKind.entries) {
            if (previous.allows(kind) && !next.allows(kind)) clearQueuedEvents(kind)
        }
    }

    /**
     * Drops queued events carrying phone content of [kind] from the live conversation (D-1).
     * Events of other kinds and car events stay in order for the next turn.
     */
    @Synchronized
    fun clearQueuedEvents(kind: PhoneContentKind) {
        if (kind == PhoneContentKind.CALLS) dropPendingMissedCalls()
        val conversation = live ?: return
        val events = conversation.drainEvents()
        if (events.isEmpty()) return
        val kept = events.filterNot { event ->
            PhoneContentPolicy.eventContentKind(event.text, event.origin) == kind
        }
        if (kept.size != events.size) conversation.recordEvents(kept)
    }

    /** The live conversation, or null before the first turn. */
    @Synchronized
    fun current(): Conversation? = live

    /**
     * Queues a missed call of [contact] for the conversation the next [acquire] returns; its
     * event carries content [origin] (D-9) and the phone clock, as message events do. The ref of [contact] is only a placeholder: the
     * receiving conversation reuses its ref of the same caller or allocates one.
     */
    @Synchronized
    fun queueMissedCall(contact: Entity.Contact, origin: ContentOrigin) {
        pendingMissedCalls += PendingMissedCall(contact, assembler.phoneNowMs(), origin)
        while (pendingMissedCalls.size > MAX_PENDING_MISSED_CALLS) pendingMissedCalls.removeAt(0)
    }

    /** Drops the queued missed calls (calls switched off or the phone content cleared). */
    @Synchronized
    fun dropPendingMissedCalls() {
        pendingMissedCalls.clear()
    }

    /** Records every queued missed call in [conversation] and returns it; callers hold the monitor. */
    private fun deliverPendingMissedCalls(conversation: Conversation): Conversation {
        if (pendingMissedCalls.isEmpty()) return conversation
        val store = conversation.entityStore
        // A caller who called twice is registered with the number of the last call.
        val latest = pendingMissedCalls.associateBy { it.contact.lookupKey }
        val events = pendingMissedCalls.map { call ->
            val key = call.contact.lookupKey
            val caller = key?.let(store::contactByLookupKey)
                ?: latest.getValue(key).contact.copy(ref = store.allocate(EntityKind.CONTACT))
                    .also { store.put(it) }
            val text = ConversationEvents.missedCall(caller.name, caller.ref)
            ConversationEvent.of(text, atMs = call.atMs, origin = call.origin)
        }
        conversation.recordEvents(events)
        pendingMissedCalls.clear()
        return conversation
    }

    /**
     * Returns the conversation for a turn starting at monotonic time [now] (ms): the live one
     * when it is still valid, otherwise a new one. Pulls pending [ScreenState] events into the
     * conversation; events of an ended conversation are discarded, and a suspended idle expiry
     * returns the live conversation without touching its activity time, so the idle window keeps
     * counting from the last real activity. A new conversation (idle expiry or a model-facing
     * settings change) starts a fresh transcript chain; a compaction successor inherits the chain.
     *
     * [markActivity] false is for SYSTEM turns (Section 4.8.5): reusing the live conversation
     * leaves its activity time untouched, so a proactive turn never resets the idle timer.
     */
    @Synchronized
    fun acquire(now: Long = clock(), markActivity: Boolean = true): Conversation {
        val existing = live
        if (existing != null) {
            existing.recordEvents(screenState.drainEvents())
            if (expirySuspended(existing, now)) return deliverPendingMissedCalls(existing)
            if (isIdleExpired(existing, now)) {
                recordEarlierToday(existing)
                closeChain(existing)
                live = null
            } else if (modelFacingChanged(existing)) {
                closeChain(existing)
                live = null
            } else if (compactor.shouldCompact(existing)) {
                return compactLocked(existing, now)
            } else {
                if (markActivity) existing.touchAt(now, wallClock())
                return deliverPendingMissedCalls(existing)
            }
        }
        // Stale screen events of the ended conversation never reach the new one.
        screenState.drainEvents()
        val capabilities = resolveCapabilities()
        notifySessionStart(capabilities)
        val created = bindConversation(buildConversation(now, capabilities))
        live = created
        return deliverPendingMissedCalls(created)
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

    private fun compactLocked(conversation: Conversation, now: Long): Conversation {
        conversation.recordEvents(screenState.drainEvents())
        val digest = compactor.digest(conversation, screenState.visibleCard())
        val successor = bindConversation(
            buildConversation(
                now = now,
                capabilities = conversation.capabilities,
                predecessor = conversation,
                digest = digest,
                inheritedChainId = conversation.chainId,
            ),
        )
        transcript?.onCompaction(conversation.chainId, digest, wallClock())
        live = successor
        return deliverPendingMissedCalls(successor)
    }

    /** Closes the chain of a conversation that ended (idle expiry or a model-facing settings change). */
    private fun closeChain(conversation: Conversation) {
        transcript?.onChainClosed(conversation.chainId, wallClock())
    }

    /** Binds a freshly created conversation to its transcript chain so its first rounds attach there. */
    private fun bindConversation(conversation: Conversation): Conversation {
        transcript?.onSessionBound(conversation.id, conversation.chainId)
        return conversation
    }

    private fun expirySuspended(conversation: Conversation, now: Long): Boolean =
        screenState.isIdleExpirySuspended() || conversation.gate.hasVisibleConfirmation(now) ||
            isCallActiveSafely()

    /**
     * Runs the session-start hook with the new conversation's frozen [capabilities]; a failure
     * is logged by class name and never blocks the new conversation.
     */
    private fun notifySessionStart(capabilities: CapabilityAvailability) {
        runCatching { onSessionStart(capabilities) }.onFailure { error ->
            Log.w(TAG, "session start hook failed: ${error.javaClass.simpleName}")
        }
    }

    private fun isCallActiveSafely(): Boolean = runCatching(isCallActive).getOrDefault(false)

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

    /**
     * Builds the conversation starting at monotonic [now] with [capabilities] as its frozen
     * persisted capability snapshot, shared with [onSessionStart] and System[0] (Section 4.10
     * items 7 and 8, AV-08/AV-22).
     */
    private fun buildConversation(
        now: Long,
        capabilities: CapabilityAvailability,
        predecessor: Conversation? = null,
        digest: String = "",
        inheritedChainId: String? = null,
    ): Conversation {
        val presentationLog = predecessor?.presentationLog ?: PresentationLog(clock)
        val gate = predecessor?.gate ?: SensitiveActionGate(presentationLog, clock)
        val wall = wallClock()
        val id = idGenerator()
        return Conversation(
            id = id,
            createdAtMs = now,
            systemMessages = assembler.sessionSystem(
                nowMs = wall,
                digest = digest,
                capabilities = capabilities,
            ).toMessages(),
            capabilities = capabilities,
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
            chainId = inheritedChainId ?: id,
        ).also { created ->
            // Appendix B proposal lines of this conversation (P8-U2 gate emits them through the
            // sink); phone-content lines keep their D-9 mark on the recorded event.
            gate.setProposalEventSinkWithOrigin { line, origin -> created.recordEvent(line, origin = origin) }
        }
    }

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val TAG = "ConversationStore"
        private const val MAX_PENDING_MISSED_CALLS = 8

        /** The preferences whose change alters a phone content permission (D-1). */
        private val PHONE_CONTENT_KEYS = setOf(
            AssistantSettings.KEY_LINK_USE_CALENDAR,
            AssistantSettings.KEY_LINK_USE_MESSAGES,
            AssistantSettings.KEY_LINK_USE_CALLS,
            AssistantSettings.KEY_MESSAGES_ENABLED,
        )
    }
}
