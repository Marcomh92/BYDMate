package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.ports.ComfortOutcome
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.ForgetOutcome
import com.bydmate.app.assistant.ports.MemoryChange
import com.bydmate.app.assistant.ports.MemoryChangeKind
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel

/**
 * Deterministic in-memory [MemoryPort] (Section 4.12 semantics).
 *
 * Place slots are keyed by normalized label; facts keep insertion order with ids `m<n>`,
 * identical text+topic is a duplicate, and reaching [maxFacts] reports
 * [RememberOutcome.MemoryFull] with the five oldest ids instead of evicting. Every write
 * appends a [MemoryChange] stamped by [nowMs] for compaction digests. A slot saved with
 * coordinates gets a stable synthetic place id, kept when the slot is updated.
 */
class FakeMemoryPort(
    private val nowMs: () -> Long = { 0L },
    var maxFacts: Int = DEFAULT_MAX_FACTS,
) : MemoryPort {

    private val slots = LinkedHashMap<String, PlaceSlot>()
    private val facts = LinkedHashMap<String, MemoryFact>()
    private val comfort = mutableMapOf<ComfortPreference, String>()
    private val changes = mutableListOf<MemoryChange>()

    private var nextFactNumber = 1
    private var nextPlaceId = FIRST_SYNTHETIC_PLACE_ID

    /** Test-only knob: when set, [savePlaceSlot] returns it without storing (budget refusal). */
    var forcedPlaceSaveOutcome: PlaceSlotSaveOutcome? = null

    /** Test-only knob: when set, [setComfort] returns it without storing (budget refusal). */
    var forcedComfortOutcome: RememberOutcome? = null

    /** Seeds a place slot (label normalized) without recording a change. */
    fun seedSlot(slot: PlaceSlot) {
        slots[normalizePlaceSlotLabel(slot.label)] = slot.copy(label = normalizePlaceSlotLabel(slot.label))
    }

    /** Seeds a fact without recording a change; advances the id counter past [id]'s number. */
    fun seedFact(
        id: String,
        text: String,
        topic: MemoryTopic = MemoryTopic.OTHER,
        source: String = "seeded",
        atMs: Long = nowMs(),
    ): MemoryFact {
        val fact = MemoryFact(id = id, topic = topic, text = text, source = source, createdAtMs = atMs, updatedAtMs = atMs)
        facts[id] = fact
        val numeric = id.removePrefix("m").toIntOrNull()
        if (numeric != null && numeric >= nextFactNumber) nextFactNumber = numeric + 1
        return fact
    }

    /** Seeds a comfort preference without recording a change. */
    fun seedComfort(preference: ComfortPreference, text: String) {
        comfort[preference] = text
    }

    fun fact(id: String): MemoryFact? = facts[id]

    fun factIds(): List<String> = facts.keys.toList()

    fun allFacts(): List<MemoryFact> = facts.values.toList()

    fun slot(label: String): PlaceSlot? = slots[normalizePlaceSlotLabel(label)]

    fun comfortText(preference: ComfortPreference): String? = comfort[preference]

    override suspend fun placeSlot(label: String): PlaceSlotOutcome {
        val slot = slots[normalizePlaceSlotLabel(label)] ?: return PlaceSlotOutcome.NotSet
        return PlaceSlotOutcome.Found(slot)
    }

    override suspend fun savePlaceSlot(write: PlaceSlotWrite): PlaceSlotSaveOutcome {
        forcedPlaceSaveOutcome?.let { return it }
        val label = normalizePlaceSlotLabel(write.label)
        val existing = slots[label]
        val placeId = existing?.placeId
            ?: if (write.lat != null && write.lon != null) nextPlaceId++ else null
        val slot = PlaceSlot(
            label = label,
            address = write.address,
            lat = write.lat,
            lon = write.lon,
            placeId = placeId,
            updatedAtMs = nowMs(),
            source = write.source,
        )
        slots[label] = slot
        record(
            MemoryChangeKind.PLACE_SAVED,
            "Saved place $label: ${write.address ?: "current location"}",
        )
        return PlaceSlotSaveOutcome.Saved(slot)
    }

    override suspend fun rememberFact(text: String, topic: MemoryTopic, source: String): RememberOutcome {
        val clean = text.trim()
        if (facts.values.any { it.topic == topic && it.text.trim() == clean }) {
            return RememberOutcome.Duplicate
        }
        if (facts.size >= maxFacts) {
            return RememberOutcome.MemoryFull(oldestIds = facts.keys.take(OLDEST_IDS_IN_HINT))
        }
        val id = freshFactId()
        val now = nowMs()
        facts[id] = MemoryFact(id = id, topic = topic, text = clean, source = source, createdAtMs = now, updatedAtMs = now)
        record(MemoryChangeKind.FACT_SAVED, "Saved fact $id: $clean")
        return RememberOutcome.Saved(id)
    }

    override suspend fun updateFact(id: String, text: String, topic: MemoryTopic?, source: String): RememberOutcome {
        val existing = facts[id] ?: return RememberOutcome.Failure(PortFailure.NOT_FOUND)
        val clean = text.trim()
        facts[id] = existing.copy(
            topic = topic ?: existing.topic,
            text = clean,
            source = source,
            updatedAtMs = nowMs(),
        )
        record(MemoryChangeKind.FACT_UPDATED, "Updated fact $id: $clean")
        return RememberOutcome.Updated(id)
    }

    override suspend fun setComfort(preference: ComfortPreference, text: String, source: String): RememberOutcome {
        forcedComfortOutcome?.let { return it }
        val existed = preference in comfort
        comfort[preference] = text.trim()
        record(MemoryChangeKind.COMFORT_SAVED, "Saved ${preference.wire} preference: ${text.trim()}")
        return if (existed) RememberOutcome.Updated(null) else RememberOutcome.Saved(null)
    }

    override suspend fun comfort(preference: ComfortPreference): ComfortOutcome =
        ComfortOutcome.Value(comfort[preference])

    override suspend fun forgetFact(id: String): ForgetOutcome {
        val removed = facts.remove(id) ?: return ForgetOutcome.NotFound
        record(MemoryChangeKind.FACT_FORGOTTEN, "Forgot fact $id: ${removed.text}")
        return ForgetOutcome.Forgotten
    }

    override suspend fun forgetAll(): ForgetOutcome {
        facts.clear()
        slots.clear()
        comfort.clear()
        record(MemoryChangeKind.ALL_FORGOTTEN, "Forgot all memory")
        return ForgetOutcome.Forgotten
    }

    override suspend fun conversationChanges(): List<MemoryChange> = changes.toList()

    override suspend fun clearConversationChanges() {
        changes.clear()
    }

    private fun freshFactId(): String {
        var id = "m$nextFactNumber"
        while (id in facts) {
            nextFactNumber++
            id = "m$nextFactNumber"
        }
        nextFactNumber++
        return id
    }

    private fun record(kind: MemoryChangeKind, summary: String) {
        changes += MemoryChange(kind = kind, summary = summary, atMs = nowMs())
    }

    companion object {
        const val DEFAULT_MAX_FACTS: Int = 30
        const val OLDEST_IDS_IN_HINT: Int = 5
        private const val FIRST_SYNTHETIC_PLACE_ID: Long = 500L
    }
}
