package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.ComfortOutcome
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.ForgetOutcome
import com.bydmate.app.assistant.ports.MemoryChange
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.RememberOutcome

/**
 * Receives model-facing events produced outside a live turn (Settings memory edits) for the next
 * live turn's `<events>` block (Section 4.12). The engine wires its event queue here through
 * `AssistantEngine.recordSurfaceEvent`.
 */
fun interface MemoryEventSink {
    /** Queues [event] for the next live turn. */
    fun emit(event: ConversationEvent)

    companion object {
        /** Sink that drops every event; used when no conversation can receive them. */
        val None: MemoryEventSink = MemoryEventSink { }
    }
}

/**
 * [MemoryPort] over [MemoryStore] (Section 4.12, P3-U1) plus the Settings → Assistant → Memory
 * edit API (P3-U7).
 *
 * The port methods serve the memory tools (`remember`, `forget`, `set_place`); the tools apply
 * the write guard and gate, while this service enforces the fact limit with no eviction and
 * records each fact's source. [placeSlot] reads the slot with its coordinates resolved through
 * its linked saved Place, so an edit in the Places screen reaches navigation. The `settings*`
 * methods are the Settings edits: they write through the same store and emit one
 * `memory changed in Settings` event per recorded change through [events], so the
 * session-frozen System[1] block is corrected on the next turn. [forgetAll] and
 * [settingsForgetAll] also clear the "earlier today" digests when [earlierToday] is supplied.
 */
@Suppress("TooManyFunctions") // MemoryPort plus the Settings edit API
class MemoryService(
    private val store: MemoryStore,
    private val events: MemoryEventSink = MemoryEventSink.None,
    private val earlierToday: EarlierTodayStore? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : MemoryPort {

    // --- MemoryPort (memory tools) ---

    override suspend fun placeSlot(label: String): PlaceSlotOutcome {
        val slot = store.placeSlotResolved(label) ?: return PlaceSlotOutcome.NotSet
        return PlaceSlotOutcome.Found(slot)
    }

    override suspend fun savePlaceSlot(write: PlaceSlotWrite): PlaceSlotSaveOutcome = store.savePlaceSlot(write)

    override suspend fun rememberFact(text: String, topic: MemoryTopic, source: String): RememberOutcome =
        store.rememberFact(text, topic, source)

    override suspend fun updateFact(id: String, text: String, topic: MemoryTopic?, source: String): RememberOutcome =
        store.updateFact(id, text, topic, source)

    override suspend fun setComfort(preference: ComfortPreference, text: String, source: String): RememberOutcome =
        store.setComfort(preference, text, source)

    override suspend fun comfort(preference: ComfortPreference): ComfortOutcome =
        ComfortOutcome.Value(store.comfortText(preference))

    override suspend fun rememberHeardName(name: String, heard: String): RememberOutcome =
        store.addHeardName(name, heard)

    override suspend fun forgetFact(id: String): ForgetOutcome = store.forgetFact(id)

    override suspend fun forgetAll(): ForgetOutcome {
        val outcome = store.forgetAll()
        earlierToday?.clear()
        return outcome
    }

    override suspend fun conversationChanges(): List<MemoryChange> = store.conversationChanges()

    override suspend fun clearConversationChanges() {
        store.clearConversationChanges()
    }

    /** Atomic take: the store's snapshot and clear run under its one lock. */
    override suspend fun takeConversationChanges(): List<MemoryChange> = store.takeConversationChanges()

    // --- Settings → Assistant → Memory edits (emit `memory_changed` events) ---

    /** Settings save of a place slot; emits the change event when the slot was stored. */
    suspend fun settingsSavePlaceSlot(write: PlaceSlotWrite): PlaceSlotSaveOutcome {
        val (outcome, changes) = store.savePlaceSlotRecording(write)
        emitChanges(changes)
        return outcome
    }

    /**
     * Settings clear of a place slot; returns true when a slot was removed. The linked saved
     * Place is left untouched so automations keep working.
     */
    fun settingsClearPlaceSlot(label: String): Boolean {
        val (removed, changes) = store.mutateWithChanges { store.clearPlaceSlot(label) }
        emitChanges(changes)
        return removed
    }

    /** Settings add of a fact; the source is recorded as [SOURCE_FROM_SETTINGS]. */
    fun settingsAddFact(text: String, topic: MemoryTopic): RememberOutcome {
        val (outcome, changes) = store.mutateWithChanges { store.rememberFact(text, topic, SOURCE_FROM_SETTINGS) }
        emitChanges(changes)
        return outcome
    }

    /** Settings edit of a fact; the stored source (the driver's original utterance) is kept. */
    fun settingsUpdateFact(id: String, text: String, topic: MemoryTopic?): RememberOutcome {
        val (outcome, changes) = store.mutateWithChanges { store.updateFact(id, text, topic, source = null) }
        emitChanges(changes)
        return outcome
    }

    /** Settings save of a name and its misheard forms; a null [id] adds a new name. */
    fun settingsSaveName(id: String?, name: String, heard: List<String>): RememberOutcome {
        val (outcome, changes) = store.mutateWithChanges { store.saveName(id, name, heard) }
        emitChanges(changes)
        return outcome
    }

    /** Settings delete of a fact or saved name. */
    fun settingsDeleteFact(id: String): ForgetOutcome {
        val (outcome, changes) = store.mutateWithChanges { store.forgetFact(id) }
        emitChanges(changes)
        return outcome
    }

    /** Settings edit of a comfort preference. */
    fun settingsSetComfort(preference: ComfortPreference, text: String): RememberOutcome {
        val (outcome, changes) = store.mutateWithChanges { store.setComfort(preference, text, SOURCE_FROM_SETTINGS) }
        emitChanges(changes)
        return outcome
    }

    /** Settings clear of a comfort preference; returns true when it was set. */
    fun settingsClearComfort(preference: ComfortPreference): Boolean {
        val (removed, changes) = store.mutateWithChanges { store.clearComfort(preference) }
        emitChanges(changes)
        return removed
    }

    /**
     * Settings "Forget everything": clears memory and the "earlier today" digests. Emits the
     * change event only when the store or the digests actually held something.
     */
    fun settingsForgetAll(): ForgetOutcome {
        val hadDigests = earlierToday?.entries(clock())?.isNotEmpty() == true
        earlierToday?.clear()
        val (outcome, changes) = store.mutateWithChanges { store.forgetAll() }
        if (changes.isEmpty() && hadDigests) emitChanged(FORGOT_ALL_SUMMARY)
        emitChanges(changes)
        return outcome
    }

    private fun emitChanges(changes: List<MemoryChange>) {
        changes.forEach { change -> emitChanged(change.summary) }
    }

    private fun emitChanged(summary: String) {
        events.emit(ConversationEvent.of(ConversationEvents.memoryChangedInSettings(summary), atMs = clock()))
    }

    companion object {
        /** Source recorded for facts and comfort preferences added in Settings (no driver utterance exists). */
        const val SOURCE_FROM_SETTINGS = "(settings)"

        private const val FORGOT_ALL_SUMMARY = "Forgot all memory"
    }
}
