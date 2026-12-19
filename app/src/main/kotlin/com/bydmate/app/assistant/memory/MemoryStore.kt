package com.bydmate.app.assistant.memory

import android.content.SharedPreferences
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.DriverMemorySource
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.ForgetOutcome
import com.bydmate.app.assistant.ports.MemoryChange
import com.bydmate.app.assistant.ports.MemoryChangeKind
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Immutable view of stored driver memory; [facts] are oldest first and [places] are in canonical order. */
data class MemorySnapshot(
    val places: List<PlaceSlot> = emptyList(),
    val comfort: Map<ComfortPreference, String> = emptyMap(),
    val facts: List<MemoryFact> = emptyList(),
) {
    /** True when no place slot, comfort preference or fact is stored. */
    val isEmpty: Boolean get() = places.isEmpty() && comfort.isEmpty() && facts.isEmpty()
}

/** One fact imported by [MemoryMigration] from the legacy prefs memory store (`agent_memory`). */
data class MigratedFact(
    val text: String,
    val topic: MemoryTopic,
    val source: String = MemoryStore.SOURCE_MIGRATED,
    /** Legacy timestamp when the old fact carried one; null uses the migration clock. */
    val createdAtMs: Long? = null,
)

/** Legacy items handed to [MemoryStore.mergeMigrated] by [MemoryMigration]. */
data class MigratedMemory(
    val slots: List<PlaceSlot> = emptyList(),
    val comfort: Map<ComfortPreference, String> = emptyMap(),
    val facts: List<MigratedFact> = emptyList(),
)

/**
 * Persisted driver memory v3: place slots, comfort preferences and facts (Section 4.12).
 *
 * Stored as JSON under `assistant_memory_v3` ([AssistantSettings.KEY_MEMORY_V3]) in the `voice`
 * prefs file, so it is backed up with that file. A [PlaceSlot] with coordinates is linked to a
 * saved Place through [PlaceRepository] (updated in place so its id stays valid); a text-only
 * slot stores no Place link. Facts carry a stable `m<n>` id, an optional source (the driver's
 * utterance) and are limited live by `agent_memory_max_facts` ([AssistantSettings.memoryMaxFacts]);
 * at the limit a write returns [RememberOutcome.MemoryFull] with the five oldest ids and nothing
 * is evicted.
 *
 * Every mutation appends a [MemoryChange] to the conversation change list (oldest first). The
 * store also implements [DriverMemorySource] by rendering [MemoryPromptBlock] from a snapshot, so
 * System[1] carries the DRIVER MEMORY block.
 *
 * All reads and the non-suspending writes are thread-safe; [savePlaceSlot] serializes its Place
 * linking on an internal mutex so concurrent saves cannot create duplicate Places.
 */
@Suppress("TooManyFunctions", "LargeClass") // place-slot, comfort, fact, migration and change-list API
class MemoryStore(
    private val prefs: SharedPreferences?,
    private val settings: AssistantSettings? = null,
    private val places: PlaceRepository? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val language: () -> VoiceLanguage = { settings?.voiceLanguage() ?: VoiceLanguage.RU },
) : DriverMemorySource {

    private data class StoredComfort(val text: String, val source: String, val updatedAtMs: Long)

    private data class State(
        val nextFactId: Int = 1,
        val places: Map<String, PlaceSlot> = emptyMap(),
        val comfort: Map<ComfortPreference, StoredComfort> = emptyMap(),
        val facts: List<MemoryFact> = emptyList(),
    )

    /** Result of linking a slot to a saved Place; [ok] is false when the Place repository failed. */
    private data class LinkResult(val placeId: Long?, val ok: Boolean)

    private var cached: State? = null
    private val changes = ArrayList<MemoryChange>()
    private var recordedChanges = 0L
    private val placeWriteMutex = Mutex()

    // --- Reads ---

    /** The DRIVER MEMORY block for System[1]; blank when nothing is stored. */
    override fun promptBlock(): String = MemoryPromptBlock.render(snapshot())

    /** Snapshot of the stored memory: places in canonical order, comfort values, facts oldest first. */
    @Synchronized
    fun snapshot(): MemorySnapshot {
        val state = load()
        return MemorySnapshot(
            places = orderedPlaces(state.places.values),
            comfort = orderedComfort(state.comfort),
            facts = state.facts,
        )
    }

    /** The fact limit from `agent_memory_max_facts` (clamped by [AssistantSettings.memoryMaxFacts]), default 30. */
    fun maxFacts(): Int = settings?.memoryMaxFacts() ?: AssistantSettings.DEFAULT_MEMORY_MAX_FACTS

    /** The place slot stored under [label] (normalized with [normalizePlaceSlotLabel]), or null when not set. */
    @Synchronized
    fun placeSlot(label: String): PlaceSlot? = load().places[normalizePlaceSlotLabel(label)]

    /** All stored place slots: `home`, `work`, then labelled extras sorted by label. */
    @Synchronized
    fun placeSlots(): List<PlaceSlot> = orderedPlaces(load().places.values)

    /**
     * The stored comfort text for [preference], or null when never set; offline voice commands
     * read it through this accessor.
     */
    @Synchronized
    fun comfortText(preference: ComfortPreference): String? = load().comfort[preference]?.text

    /** Stored facts, oldest first (creation order). */
    @Synchronized
    fun facts(): List<MemoryFact> = load().facts

    /** Memory changes made during the current conversation, oldest first (capped at [MAX_CONVERSATION_CHANGES]). */
    @Synchronized
    fun conversationChanges(): List<MemoryChange> = changes.toList()

    /** Monotonic count of every change ever recorded by this store; never reset by [clearConversationChanges]. */
    @Synchronized
    fun recordedChangeCount(): Long = recordedChanges

    /** The changes recorded after the first [count] changes, oldest first. */
    @Synchronized
    fun changesSince(count: Long): List<MemoryChange> {
        val taken = (recordedChanges - count).coerceIn(0L, changes.size.toLong()).toInt()
        return if (taken == 0) emptyList() else changes.takeLast(taken)
    }

    /** Drops the conversation change list; called when the conversation ends. */
    @Synchronized
    fun clearConversationChanges() {
        changes.clear()
    }

    /**
     * Returns and clears the conversation change list under one lock, oldest first. A mutation
     * that lands concurrently either completes before the take (and is included) or after it
     * (and stays in the list for the next take); it cannot be dropped between a read and a clear.
     */
    @Synchronized
    fun takeConversationChanges(): List<MemoryChange> {
        if (changes.isEmpty()) return emptyList()
        val taken = changes.toList()
        changes.clear()
        return taken
    }

    /**
     * Runs the synchronous mutation [block] and returns its result with the changes [block]
     * recorded (empty for a no-op). The store lock is held across [block], so concurrent
     * mutations cannot leak into the returned list.
     */
    @Synchronized
    internal fun <T> mutateWithChanges(block: () -> T): Pair<T, List<MemoryChange>> {
        val before = recordedChanges
        val result = block()
        return result to changesSince(before)
    }

    // --- Place slots ---

    /**
     * Saves or replaces the place slot described by [write]; [PlaceSlotWrite.label] is normalized
     * with [normalizePlaceSlotLabel].
     *
     * A slot with coordinates is linked to a saved Place: an existing linked Place (by its stored
     * `placeId`, or a saved Place already named like the slot) is updated in place so its id and
     * any automation referencing it stay valid; otherwise a Place is created (the localized
     * Home/Work name for `home`/`work`, else the address or label). A text-only slot stores no
     * coordinates and no Place link. Without a [PlaceRepository] the coordinates are stored
     * unlinked. Returns [PlaceSlotSaveOutcome.Failure] for a blank label, no address and no
     * coordinates, or a Place repository failure.
     */
    suspend fun savePlaceSlot(write: PlaceSlotWrite): PlaceSlotSaveOutcome = savePlaceSlotRecording(write).first

    /**
     * Saves the place slot (see [savePlaceSlot]) and returns the changes it recorded (one on
     * success, none on failure), so the caller emits exactly the events of this save even when
     * another save overlaps.
     */
    internal suspend fun savePlaceSlotRecording(
        write: PlaceSlotWrite,
    ): Pair<PlaceSlotSaveOutcome, List<MemoryChange>> = placeWriteMutex.withLock {
        val failed: Pair<PlaceSlotSaveOutcome, List<MemoryChange>> =
            PlaceSlotSaveOutcome.Failure(PortFailure.FAILED) to emptyList<MemoryChange>()
        val label = normalizePlaceSlotLabel(write.label)
        if (label.isEmpty()) return@withLock failed
        val address = cleanText(write.address).take(MAX_TEXT_CHARS).takeIf { it.isNotEmpty() }
        val coordinates = validCoordinates(write.lat, write.lon)
        if (address == null && coordinates == null) return@withLock failed
        val existing = synchronized(this) { load().places[label] }
        val link = if (coordinates != null) {
            linkPlace(label, address, coordinates, existing)
        } else {
            LinkResult(placeId = null, ok = true)
        }
        if (!link.ok) return@withLock failed
        mutateWithChanges {
            val state = load()
            val slot = PlaceSlot(
                label = label,
                address = address,
                lat = coordinates?.first,
                lon = coordinates?.second,
                placeId = link.placeId,
                updatedAtMs = clock(),
                source = cleanSource(write.source),
            )
            save(state.copy(places = state.places + (label to slot)))
            record(MemoryChangeKind.PLACE_SAVED, "Saved place $label: ${address ?: CURRENT_LOCATION_TEXT}")
            PlaceSlotSaveOutcome.Saved(slot)
        }
    }

    /**
     * Removes the place slot stored under [label]; returns true when a slot was removed. The
     * linked saved Place (if any) is left untouched so automations keep working.
     */
    @Synchronized
    fun clearPlaceSlot(label: String): Boolean {
        val key = normalizePlaceSlotLabel(label)
        val state = load()
        if (key !in state.places) return false
        save(state.copy(places = state.places - key))
        record(MemoryChangeKind.PLACE_SAVED, "Removed place $key")
        return true
    }

    private suspend fun linkPlace(
        label: String,
        address: String?,
        coordinates: Pair<Double, Double>,
        existing: PlaceSlot?,
    ): LinkResult {
        val repository = places ?: return LinkResult(placeId = existing?.placeId, ok = true)
        val (lat, lon) = coordinates
        val linked = existing?.placeId?.let { id ->
            val loaded = repositoryCall { repository.getById(id) }
            // A failed read is not "no such row": fail the save instead of risking a duplicate Place.
            if (loaded.isFailure) return LinkResult(placeId = null, ok = false)
            loaded.getOrNull()
        }
        val target = linked?.copy(lat = lat, lon = lon) ?: newOrNamedPlace(repository, label, address, lat, lon)
            ?: return LinkResult(placeId = null, ok = false)
        val storedId = repositoryCall { repository.upsertById(target) }.getOrNull()
        if (storedId == null || storedId <= 0L) return LinkResult(placeId = null, ok = false)
        return LinkResult(placeId = storedId, ok = true)
    }

    private suspend fun newOrNamedPlace(
        repository: PlaceRepository,
        label: String,
        address: String?,
        lat: Double,
        lon: Double,
    ): PlaceEntity? {
        val all = repositoryCall { repository.getAllSnapshot() }.getOrNull() ?: return null
        val name = placeName(label, address)
        val sameName = all.firstOrNull { it.name.trim().equals(name, ignoreCase = true) }
        return sameName?.copy(lat = lat, lon = lon) ?: PlaceEntity(name = name, lat = lat, lon = lon)
    }

    private fun placeName(label: String, address: String?): String {
        val homeWork = if (label == LABEL_HOME || label == LABEL_WORK) {
            VoiceOverlayText.homeWorkPlaceName(language(), label)
        } else {
            null
        }
        return (homeWork ?: address ?: label).trim()
    }

    // Boundary: any Place repository failure becomes a typed port Failure, never a crash.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> repositoryCall(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        Result.failure(error)
    }

    // --- Comfort preferences ---

    /**
     * Stores [text] as the comfort preference [preference]. Returns [RememberOutcome.Updated]
     * when the preference was already set and [RememberOutcome.Saved] otherwise.
     */
    @Synchronized
    fun setComfort(preference: ComfortPreference, text: String, source: String): RememberOutcome {
        val clean = cleanText(text).take(MAX_TEXT_CHARS)
        if (clean.isEmpty()) return RememberOutcome.Failure(PortFailure.FAILED)
        val state = load()
        val existed = preference in state.comfort
        val entry = StoredComfort(clean, cleanSource(source), clock())
        save(state.copy(comfort = state.comfort + (preference to entry)))
        record(MemoryChangeKind.COMFORT_SAVED, "Saved ${preference.wire} preference: $clean")
        return if (existed) RememberOutcome.Updated(null) else RememberOutcome.Saved(null)
    }

    /** Removes the comfort preference [preference]; returns true when it was set. */
    @Synchronized
    fun clearComfort(preference: ComfortPreference): Boolean {
        val state = load()
        if (preference !in state.comfort) return false
        save(state.copy(comfort = state.comfort - preference))
        record(MemoryChangeKind.COMFORT_SAVED, "Cleared ${preference.wire} preference")
        return true
    }

    // --- Facts ---

    /**
     * Stores a new fact; a stored fact with the same text (ignoring case, whatever its topic)
     * returns [RememberOutcome.Duplicate]. At the `agent_memory_max_facts` limit nothing is
     * evicted: [RememberOutcome.MemoryFull] carries the five oldest fact ids.
     */
    @Synchronized
    fun rememberFact(text: String, topic: MemoryTopic, source: String): RememberOutcome {
        val clean = cleanText(text).take(MAX_TEXT_CHARS)
        if (clean.isEmpty()) return RememberOutcome.Failure(PortFailure.FAILED)
        val state = load()
        if (state.facts.any { it.text.equals(clean, ignoreCase = true) }) return RememberOutcome.Duplicate
        if (state.facts.size >= maxFacts()) {
            return RememberOutcome.MemoryFull(oldestFactIds(state.facts))
        }
        val (id, nextFactId) = freshFact(state)
        val now = clock()
        val fact = MemoryFact(
            id = id,
            topic = topic,
            text = clean,
            source = cleanSource(source),
            createdAtMs = now,
            updatedAtMs = now,
        )
        save(state.copy(nextFactId = nextFactId, facts = state.facts + fact))
        record(MemoryChangeKind.FACT_SAVED, "Saved fact $id: $clean")
        return RememberOutcome.Saved(id)
    }

    /**
     * Updates the fact [id]; a null [topic] keeps the stored topic and a null [source] keeps the
     * stored source. Returns [RememberOutcome.Duplicate] when the new text matches another stored
     * fact (ignoring case), and [RememberOutcome.Failure] with [PortFailure.NOT_FOUND] for an
     * unknown id.
     */
    @Synchronized
    fun updateFact(id: String, text: String, topic: MemoryTopic?, source: String?): RememberOutcome {
        val key = id.trim()
        val state = load()
        val index = state.facts.indexOfFirst { it.id == key }
        if (index < 0) return RememberOutcome.Failure(PortFailure.NOT_FOUND)
        val clean = cleanText(text).take(MAX_TEXT_CHARS)
        if (clean.isEmpty()) return RememberOutcome.Failure(PortFailure.FAILED)
        if (state.facts.any { it.id != key && it.text.equals(clean, ignoreCase = true) }) {
            return RememberOutcome.Duplicate
        }
        val existing = state.facts[index]
        val updated = existing.copy(
            topic = topic ?: existing.topic,
            text = clean,
            source = source?.let(::cleanSource) ?: existing.source,
            updatedAtMs = clock(),
        )
        val facts = state.facts.toMutableList()
        facts[index] = updated
        save(state.copy(facts = facts))
        record(MemoryChangeKind.FACT_UPDATED, "Updated fact $key: $clean")
        return RememberOutcome.Updated(key)
    }

    /** Removes the fact [id]; [ForgetOutcome.NotFound] when no fact has that id. */
    @Synchronized
    fun forgetFact(id: String): ForgetOutcome {
        val key = id.trim()
        val state = load()
        val fact = state.facts.firstOrNull { it.id == key } ?: return ForgetOutcome.NotFound
        save(state.copy(facts = state.facts.filterNot { it.id == key }))
        record(MemoryChangeKind.FACT_FORGOTTEN, "Forgot fact $key: ${fact.text}")
        return ForgetOutcome.Forgotten
    }

    /**
     * Removes every fact, place slot and comfort preference. The fact id counter is kept so ids
     * are never reused; a change is recorded only when something was actually cleared. Saved
     * Places and the "earlier today" digests are outside this store.
     */
    @Synchronized
    fun forgetAll(): ForgetOutcome {
        val state = load()
        val hadItems = state.places.isNotEmpty() || state.comfort.isNotEmpty() || state.facts.isNotEmpty()
        if (hadItems) {
            save(State(nextFactId = state.nextFactId))
            record(MemoryChangeKind.ALL_FORGOTTEN, "Forgot all memory")
        }
        return ForgetOutcome.Forgotten
    }

    // --- Legacy migration import ---

    /**
     * Merges legacy items from [MemoryMigration] without overwriting stored data: a place slot is
     * added only when its label is not stored, a comfort preference only when it was never set,
     * and a fact only when no stored fact has the same text (ignoring case). No conversation
     * change is recorded and no event is emitted. Returns true when the stored memory changed.
     */
    @Synchronized
    fun mergeMigrated(migrated: MigratedMemory): Boolean {
        val state = load()
        val now = clock()
        val places = LinkedHashMap(state.places)
        migrated.slots.forEach { slot ->
            val label = normalizePlaceSlotLabel(slot.label)
            if (label.isNotEmpty() && label !in places) places[label] = slot.copy(label = label)
        }
        val comfort = LinkedHashMap(state.comfort)
        migrated.comfort.forEach { (preference, text) ->
            val clean = cleanText(text).take(MAX_TEXT_CHARS)
            if (clean.isNotEmpty() && preference !in comfort) {
                comfort[preference] = StoredComfort(clean, SOURCE_MIGRATED, now)
            }
        }
        val facts = state.facts.toMutableList()
        var nextFactId = state.nextFactId
        migrated.facts.forEach { item ->
            val clean = cleanText(item.text).take(MAX_TEXT_CHARS)
            if (clean.isEmpty() || facts.any { it.text.equals(clean, ignoreCase = true) }) return@forEach
            val (id, following) = freshFact(nextFactId, facts)
            nextFactId = following
            val createdAt = item.createdAtMs?.takeIf { it > 0L } ?: now
            facts += MemoryFact(
                id = id,
                topic = item.topic,
                text = clean,
                source = cleanSource(item.source).ifEmpty { SOURCE_MIGRATED },
                createdAtMs = createdAt,
                updatedAtMs = createdAt,
            )
        }
        val changed = places != state.places || comfort != state.comfort || facts != state.facts
        if (changed) save(state.copy(nextFactId = nextFactId, places = places, comfort = comfort, facts = facts))
        return changed
    }

    // --- Persistence and helpers ---

    private fun load(): State {
        cached?.let { return it }
        val stored = runCatching { decode(prefs?.getString(AssistantSettings.KEY_MEMORY_V3, null)) }
            .getOrDefault(State())
        cached = stored
        return stored
    }

    private fun save(state: State) {
        cached = state
        prefs?.edit()?.putString(AssistantSettings.KEY_MEMORY_V3, encode(state))?.apply()
    }

    private fun record(kind: MemoryChangeKind, summary: String) {
        changes += MemoryChange(kind = kind, summary = summary, atMs = clock())
        while (changes.size > MAX_CONVERSATION_CHANGES) changes.removeAt(0)
        recordedChanges++
    }

    companion object {
        /** Source marker of facts, comfort preferences and place slots imported from the legacy store. */
        const val SOURCE_MIGRATED = "(migrated)"

        /** The `assistant_memory_v3` JSON schema version. */
        const val SCHEMA_VERSION = 3

        /** Maximum fact text, comfort text, address and source length in characters (Section 4.12). */
        const val MAX_TEXT_CHARS = 160

        /** Maximum number of conversation changes kept in memory (the oldest are dropped). */
        const val MAX_CONVERSATION_CHANGES = 200

        /** Number of oldest fact ids reported in [RememberOutcome.MemoryFull]. */
        const val OLDEST_IDS_IN_HINT = 5

        /** Normalized label of the Home slot. */
        const val LABEL_HOME = "home"

        /** Normalized label of the Work slot. */
        const val LABEL_WORK = "work"

        private const val CURRENT_LOCATION_TEXT = "current location"
        private val WHITESPACE = Regex("\\s+")

        private fun freshFact(state: State): Pair<String, Int> = freshFact(state.nextFactId, state.facts)

        private fun freshFact(start: Int, facts: List<MemoryFact>): Pair<String, Int> {
            var number = start.coerceAtLeast(1)
            var id = "m$number"
            while (facts.any { it.id == id }) {
                number++
                id = "m$number"
            }
            return id to (number + 1)
        }

        private fun oldestFactIds(facts: List<MemoryFact>): List<String> =
            facts.sortedBy { it.createdAtMs }.take(OLDEST_IDS_IN_HINT).map { it.id }

        private fun orderedPlaces(places: Collection<PlaceSlot>): List<PlaceSlot> {
            val byLabel = places.associateBy { it.label }
            val ordered = ArrayList<PlaceSlot>(places.size)
            byLabel[LABEL_HOME]?.let(ordered::add)
            byLabel[LABEL_WORK]?.let(ordered::add)
            places.filter { it.label != LABEL_HOME && it.label != LABEL_WORK }
                .sortedBy { it.label }
                .forEach(ordered::add)
            return ordered
        }

        private fun orderedComfort(comfort: Map<ComfortPreference, StoredComfort>): Map<ComfortPreference, String> {
            val result = LinkedHashMap<ComfortPreference, String>()
            ComfortPreference.entries.forEach { preference ->
                comfort[preference]?.let { result[preference] = it.text }
            }
            return result
        }

        private fun cleanText(raw: String?): String = raw.orEmpty().replace(WHITESPACE, " ").trim()

        private fun cleanSource(raw: String): String = cleanText(raw).take(MAX_TEXT_CHARS)

        private fun validCoordinates(lat: Double?, lon: Double?): Pair<Double, Double>? {
            if (lat == null || lon == null) return null
            if (!lat.isFinite() || !lon.isFinite()) return null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            return lat to lon
        }

        private fun encode(state: State): String {
            val placesArray = JSONArray()
            state.places.values.forEach { slot ->
                val item = JSONObject().put("label", slot.label).put("updatedAt", slot.updatedAtMs)
                slot.address?.let { item.put("address", it) }
                if (slot.lat != null && slot.lon != null) {
                    item.put("lat", slot.lat)
                    item.put("lon", slot.lon)
                }
                slot.placeId?.let { item.put("placeId", it) }
                slot.source?.let { item.put("source", it) }
                placesArray.put(item)
            }
            val comfortObject = JSONObject()
            state.comfort.forEach { (preference, entry) ->
                comfortObject.put(
                    preference.wire,
                    JSONObject()
                        .put("text", entry.text)
                        .put("source", entry.source)
                        .put("updatedAt", entry.updatedAtMs),
                )
            }
            val factsArray = JSONArray()
            state.facts.forEach { fact ->
                factsArray.put(
                    JSONObject()
                        .put("id", fact.id)
                        .put("topic", fact.topic.wire)
                        .put("text", fact.text)
                        .put("source", fact.source)
                        .put("createdAt", fact.createdAtMs)
                        .put("updatedAt", fact.updatedAtMs),
                )
            }
            return JSONObject()
                .put("v", SCHEMA_VERSION)
                .put("nextFactId", state.nextFactId)
                .put("places", placesArray)
                .put("comfort", comfortObject)
                .put("facts", factsArray)
                .toString()
        }

        private fun decode(raw: String?): State {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return State()
            return try {
                val root = JSONObject(text)
                val places = decodePlaces(root.optJSONArray("places"))
                val comfort = decodeComfort(root.optJSONObject("comfort"))
                val facts = decodeFacts(root.optJSONArray("facts"))
                val maxNumericId = facts.mapNotNull { it.id.removePrefix("m").toIntOrNull() }.maxOrNull() ?: 0
                val nextFactId = maxOf(root.optInt("nextFactId", 1), maxNumericId + 1, 1)
                State(nextFactId = nextFactId, places = places, comfort = comfort, facts = facts)
            } catch (_: JSONException) {
                State()
            }
        }

        private fun decodePlaces(array: JSONArray?): Map<String, PlaceSlot> {
            if (array == null) return emptyMap()
            val result = LinkedHashMap<String, PlaceSlot>()
            for (index in 0 until array.length()) {
                val slot = array.optJSONObject(index)?.let(::decodePlace) ?: continue
                result[slot.label] = slot
            }
            return result
        }

        private fun decodePlace(item: JSONObject): PlaceSlot? {
            val label = normalizePlaceSlotLabel(item.optString("label", ""))
            if (label.isEmpty()) return null
            val address = cleanText(item.optString("address", "")).take(MAX_TEXT_CHARS).takeIf { it.isNotEmpty() }
            val lat = if (item.has("lat") && !item.isNull("lat")) item.optDouble("lat", Double.NaN) else null
            val lon = if (item.has("lon") && !item.isNull("lon")) item.optDouble("lon", Double.NaN) else null
            val coordinates = validCoordinates(lat, lon)
            val placeId = item.optLong("placeId", 0L).takeIf { item.has("placeId") && it > 0L }
            return PlaceSlot(
                label = label,
                address = address,
                lat = coordinates?.first,
                lon = coordinates?.second,
                placeId = placeId,
                updatedAtMs = item.optLong("updatedAt", 0L),
                source = cleanSource(item.optString("source", "")).takeIf { it.isNotEmpty() },
            )
        }

        private fun decodeComfort(obj: JSONObject?): Map<ComfortPreference, StoredComfort> {
            if (obj == null) return emptyMap()
            val result = LinkedHashMap<ComfortPreference, StoredComfort>()
            ComfortPreference.entries.forEach { preference ->
                val item = obj.optJSONObject(preference.wire) ?: return@forEach
                val text = cleanText(item.optString("text", "")).take(MAX_TEXT_CHARS)
                if (text.isNotEmpty()) {
                    result[preference] = StoredComfort(
                        text = text,
                        source = cleanSource(item.optString("source", "")),
                        updatedAtMs = item.optLong("updatedAt", 0L),
                    )
                }
            }
            return result
        }

        private fun decodeFacts(array: JSONArray?): List<MemoryFact> {
            if (array == null) return emptyList()
            val result = ArrayList<MemoryFact>()
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let(::decodeFact)?.let(result::add)
            }
            return result
        }

        private fun decodeFact(item: JSONObject): MemoryFact? {
            val id = item.optString("id", "").trim()
            val text = cleanText(item.optString("text", "")).take(MAX_TEXT_CHARS)
            if (id.isEmpty() || text.isEmpty()) return null
            val created = item.optLong("createdAt", 0L)
            return MemoryFact(
                id = id,
                topic = MemoryTopic.fromWire(item.optString("topic", "")),
                text = text,
                source = cleanSource(item.optString("source", "")),
                createdAtMs = created,
                updatedAtMs = item.optLong("updatedAt", created),
            )
        }
    }
}
