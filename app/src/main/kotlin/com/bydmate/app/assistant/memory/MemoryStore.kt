package com.bydmate.app.assistant.memory

import android.content.SharedPreferences
import android.util.Log
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.DriverMemorySource
import com.bydmate.app.assistant.ports.COORD_PRECISION_EXACT
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.ForgetOutcome
import com.bydmate.app.assistant.ports.MemoryChange
import com.bydmate.app.assistant.ports.MemoryChangeKind
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.NameHint
import com.bydmate.app.assistant.ports.NameHintsPort
import com.bydmate.app.assistant.ports.PLACE_SLOT_HOME
import com.bydmate.app.assistant.ports.PLACE_SLOT_WORK
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.ports.homeWorkSlotLabel
import com.bydmate.app.assistant.ports.normalizeCoordPrecision
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import com.bydmate.app.assistant.ports.spokenKey
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Immutable view of stored driver memory; [facts] are oldest first and [places] are in canonical order. */
data class MemorySnapshot(
    val places: List<PlaceSlot> = emptyList(),
    val comfort: Map<ComfortPreference, String> = emptyMap(),
    val facts: List<MemoryFact> = emptyList(),
    /** Names with their misheard forms, oldest first; rendered by [NameHintsBlock], not [MemoryPromptBlock]. */
    val names: List<NameHint> = emptyList(),
) {
    /** True when no place slot, comfort preference, fact or name is stored. */
    val isEmpty: Boolean get() = places.isEmpty() && comfort.isEmpty() && facts.isEmpty() && names.isEmpty()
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
 * utterance) and are limited live by `agent_memory_max_facts` ([AssistantSettings.memoryMaxFacts])
 * and by the [MemoryPromptBlock.MAX_BLOCK_BYTES] rendered block budget. At the count limit or a
 * fact, comfort or place-slot write that would not fit the budget, the write is refused with a
 * `MemoryFull` outcome carrying the five oldest fact ids ([RememberOutcome.MemoryFull],
 * [PlaceSlotSaveOutcome.MemoryFull]) and nothing is evicted. Only the legacy migration import
 * ([MemoryMigration]) merges data without that guard.
 *
 * Names speech recognition gets wrong ([NameHint], ids `n<n>`) are kept in the same JSON and
 * rendered as the separate NAMES block with its own budget ([NameHintsBlock]).
 *
 * Every mutation appends a [MemoryChange] to the conversation change list (oldest first). The
 * store also implements [DriverMemorySource] by rendering [MemoryPromptBlock] from a snapshot, so
 * System[1] carries the DRIVER MEMORY block.
 *
 * A place slot the driver cleared ([clearPlaceSlot], [forgetAll]) is remembered in the persisted
 * state, so the startup Home/Work link ([MemoryMigration]) never recreates it. Saving the slot
 * again clears that mark. [placeSlotResolved] reads the coordinates through the slot's linked
 * saved Place, so an edit in the Places screen reaches navigation; coordinates that differ from
 * the stored slot (a real Places-screen edit or map pick) are synthesised as
 * [COORD_PRECISION_EXACT], while a mirror row keeps the slot's own precision. A slot's optional
 * `coord_precision` is stored in the same v3 JSON (absent means legacy or unknown precision; the
 * schema version stays 3).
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
) : DriverMemorySource, NameHintsPort {

    private data class StoredComfort(val text: String, val source: String, val updatedAtMs: Long)

    private data class State(
        val nextFactId: Int = 1,
        val places: Map<String, PlaceSlot> = emptyMap(),
        val comfort: Map<ComfortPreference, StoredComfort> = emptyMap(),
        val facts: List<MemoryFact> = emptyList(),
        /** Normalized labels the driver explicitly cleared; the startup Home/Work link skips them. */
        val clearedPlaces: Set<String> = emptySet(),
        val nextNameId: Int = 1,
        val names: List<NameHint> = emptyList(),
    )

    /** Result of linking a slot to a saved Place; [ok] is false when the Place repository failed. */
    private data class LinkResult(val placeId: Long?, val ok: Boolean)

    private var cached: State? = null
    private val changes = ArrayList<MemoryChange>()
    private var recordedChanges = 0L
    private val placeWriteMutex = Mutex()

    // --- Reads ---

    /** The DRIVER MEMORY and NAMES blocks for System[1]; blank when nothing is stored. */
    override fun promptBlock(): String {
        val snapshot = snapshot()
        return listOf(MemoryPromptBlock.render(snapshot), NameHintsBlock.render(snapshot.names))
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    /** Snapshot of the stored memory: places in canonical order, comfort values, facts oldest first. */
    @Synchronized
    fun snapshot(): MemorySnapshot {
        val state = load()
        return MemorySnapshot(
            places = orderedPlaces(state.places.values),
            comfort = orderedComfort(state.comfort),
            facts = state.facts,
            names = state.names,
        )
    }

    /** The fact limit from `agent_memory_max_facts` (clamped by [AssistantSettings.memoryMaxFacts]), default 30. */
    fun maxFacts(): Int = settings?.memoryMaxFacts() ?: AssistantSettings.DEFAULT_MEMORY_MAX_FACTS

    /** The place slot stored under [label] (normalized with [normalizePlaceSlotLabel]), or null when not set. */
    @Synchronized
    fun placeSlot(label: String): PlaceSlot? = load().places[normalizePlaceSlotLabel(label)]

    /**
     * The place slot stored under [label] with its coordinates taken from the linked saved Place
     * ([PlaceSlot.placeId]), so an edit of that Place in the Places screen reaches navigation.
     *
     * A Place row whose coordinates differ from the stored slot's is a real edit (Places-screen
     * edit or map pick), so its override carries [COORD_PRECISION_EXACT] (D3.3). A mirror row
     * with the slot's own coordinates is not an edit and keeps [PlaceSlot.coordPrecision], so a
     * legacy linked slot stays legacy and routes by its house-number address text on Google Maps
     * (D3.4) while a stored `HOUSE` precision stays visible.
     *
     * A slot without a linked Place, a slot whose Place row no longer exists, a row with
     * non-finite coordinates or a failed repository read returns the stored copy unchanged.
     * Navigation and weather read slots through this method.
     */
    suspend fun placeSlotResolved(label: String): PlaceSlot? {
        val slot = synchronized(this) { load().places[normalizePlaceSlotLabel(label)] } ?: return null
        val placeId = slot.placeId ?: return slot
        val repository = places ?: return slot
        val place = repositoryCall { repository.getById(placeId) }.getOrNull() ?: return slot
        if (validCoordinates(place.lat, place.lon) == null) return slot
        val placeEdited = place.lat != slot.lat || place.lon != slot.lon
        return slot.copy(
            lat = place.lat,
            lon = place.lon,
            coordPrecision = if (placeEdited) COORD_PRECISION_EXACT else slot.coordPrecision,
        )
    }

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

    @Synchronized
    override fun names(): List<NameHint> = load().names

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
     * unlinked. [PlaceSlotWrite.coordPrecision] is normalised and stored only when the write has
     * coordinates; an absent or unknown value stays null. Returns
     * [PlaceSlotSaveOutcome.MemoryFull] with the five oldest fact ids when the written slot would
     * not stay rendered in the DRIVER MEMORY block within
     * [MemoryPromptBlock.MAX_BLOCK_BYTES] (the block budget is checked with
     * [MemoryPromptBlock.fitsPlace], so the slot being written is never the one trimmed to fit),
     * storing nothing and creating no Place, and [PlaceSlotSaveOutcome.Failure] for a blank
     * label, no address and no coordinates, or a Place repository failure.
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
        val coordPrecision = coordinates?.let { normalizeCoordPrecision(write.coordPrecision) }
        val current = synchronized(this) { load() }
        val existing = current.places[label]
        val prospective = PlaceSlot(
            label = label,
            address = address,
            lat = coordinates?.first,
            lon = coordinates?.second,
            updatedAtMs = clock(),
            source = cleanSource(write.source),
            coordPrecision = coordPrecision,
        )
        val prospectiveSnapshot = snapshot(current, places = current.places + (label to prospective))
        if (!MemoryPromptBlock.fitsPlace(prospectiveSnapshot, label)) {
            return@withLock PlaceSlotSaveOutcome.MemoryFull(oldestFactIds(current.facts)) to emptyList()
        }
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
                coordPrecision = coordPrecision,
            )
            save(
                state.copy(
                    places = state.places + (label to slot),
                    clearedPlaces = state.clearedPlaces - label,
                ),
            )
            record(MemoryChangeKind.PLACE_SAVED, "Saved place $label: ${address ?: CURRENT_LOCATION_TEXT}")
            PlaceSlotSaveOutcome.Saved(slot)
        }
    }

    /**
     * Removes the place slot stored under [label] and marks it as cleared, so the startup
     * Home/Work link never recreates it; returns true when a slot was removed. Clearing a label
     * that holds no slot changes nothing, so it never blocks a later auto-link. The linked saved
     * Place (if any) is left untouched so automations keep working.
     */
    @Synchronized
    fun clearPlaceSlot(label: String): Boolean {
        val key = normalizePlaceSlotLabel(label)
        if (key.isEmpty()) return false
        val state = load()
        if (key !in state.places) return false
        save(state.copy(places = state.places - key, clearedPlaces = state.clearedPlaces + key))
        record(MemoryChangeKind.PLACE_SAVED, "Removed place $key")
        return true
    }

    /**
     * True when a startup link may fill [label]: no slot is stored under it and the driver never
     * cleared it. [MemoryMigration] checks this before linking a saved Home or Work Place.
     */
    @Synchronized
    fun canAutoLinkPlaceSlot(label: String): Boolean {
        val key = normalizePlaceSlotLabel(label)
        if (key.isEmpty()) return false
        val state = load()
        return key !in state.places && key !in state.clearedPlaces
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
     * [RememberOutcome.MemoryFull] with the five oldest fact ids when the comfort line would no
     * longer stay rendered within [MemoryPromptBlock.MAX_BLOCK_BYTES]; the stored comfort is
     * then left unchanged.
     */
    @Synchronized
    fun setComfort(preference: ComfortPreference, text: String, source: String): RememberOutcome {
        val clean = cleanText(text).take(MAX_TEXT_CHARS)
        if (clean.isEmpty()) return RememberOutcome.Failure(PortFailure.FAILED)
        val state = load()
        val existed = preference in state.comfort
        val entry = StoredComfort(clean, cleanSource(source), clock())
        val comfort = state.comfort + (preference to entry)
        if (!MemoryPromptBlock.fitsComfort(snapshot(state, comfort = comfort))) {
            return RememberOutcome.MemoryFull(oldestFactIds(state.facts))
        }
        save(state.copy(comfort = comfort))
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
     * returns [RememberOutcome.Duplicate]. Nothing is ever evicted: at the `agent_memory_max_facts`
     * limit, or when the new fact would push the rendered DRIVER MEMORY block past
     * [MemoryPromptBlock.MAX_BLOCK_BYTES], [RememberOutcome.MemoryFull] carries the five oldest
     * fact ids.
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
        val facts = state.facts + fact
        if (!fitsPromptBlock(state, facts)) return RememberOutcome.MemoryFull(oldestFactIds(state.facts))
        save(state.copy(nextFactId = nextFactId, facts = facts))
        record(MemoryChangeKind.FACT_SAVED, "Saved fact $id: $clean")
        return RememberOutcome.Saved(id)
    }

    /**
     * Updates the fact [id]; a null [topic] keeps the stored topic and a null [source] keeps the
     * stored source. Returns [RememberOutcome.Duplicate] when the new text matches another stored
     * fact (ignoring case), and [RememberOutcome.Failure] with [PortFailure.NOT_FOUND] for an
     * unknown id. An update that would push the rendered DRIVER MEMORY block past
     * [MemoryPromptBlock.MAX_BLOCK_BYTES] returns [RememberOutcome.MemoryFull] with the five
     * oldest fact ids and keeps the stored fact unchanged.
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
        if (!fitsPromptBlock(state, facts)) return RememberOutcome.MemoryFull(oldestFactIds(state.facts))
        save(state.copy(facts = facts))
        record(MemoryChangeKind.FACT_UPDATED, "Updated fact $key: $clean")
        return RememberOutcome.Updated(key)
    }

    /**
     * Snapshot of [state] with the given [facts], [comfort] and [places] substituted, in the
     * store's canonical order; used to check a prospective write against the block budget.
     */
    private fun snapshot(
        state: State,
        facts: List<MemoryFact> = state.facts,
        comfort: Map<ComfortPreference, StoredComfort> = state.comfort,
        places: Map<String, PlaceSlot> = state.places,
    ): MemorySnapshot = MemorySnapshot(orderedPlaces(places.values), orderedComfort(comfort), facts)

    /** True when [facts] rendered with the rest of [state] stays within [MemoryPromptBlock.MAX_BLOCK_BYTES]. */
    private fun fitsPromptBlock(state: State, facts: List<MemoryFact>): Boolean =
        MemoryPromptBlock.fits(snapshot(state, facts = facts))

    // --- Names ---

    /**
     * Adds the misheard form [heard] to the name [name], saving the name first when it is new.
     * [RememberOutcome.Duplicate] when nothing would change.
     */
    @Synchronized
    fun addHeardName(name: String, heard: String): RememberOutcome {
        val clean = cleanName(name)
        val existing = load().names.firstOrNull { spokenKey(it.name) == spokenKey(clean) }
        val forms = cleanHeard(existing?.name ?: clean, existing?.heard.orEmpty() + heard)
        if (existing != null && forms == existing.heard) return RememberOutcome.Duplicate
        return saveName(existing?.id, existing?.name ?: clean, forms)
    }

    /**
     * Saves a new name (null [id]) or replaces the name [id] and its misheard forms. Only the last
     * [MAX_HEARD_FORMS] forms are kept. Returns [RememberOutcome.Duplicate] when another entry has
     * this name, [RememberOutcome.MemoryFull] with the oldest name ids at [MAX_NAMES] or over
     * [NameHintsBlock.MAX_BLOCK_BYTES], and [RememberOutcome.Failure] for a name without letters or
     * digits or an unknown [id].
     */
    @Synchronized
    fun saveName(id: String?, name: String, heard: List<String>): RememberOutcome {
        val clean = cleanName(name)
        val key = spokenKey(clean)
        if (key.isEmpty()) return RememberOutcome.Failure(PortFailure.FAILED)
        val state = load()
        if (state.names.any { it.id != id && spokenKey(it.name) == key }) return RememberOutcome.Duplicate
        val index = state.names.indexOfFirst { it.id == id }
        if (id != null && index < 0) return RememberOutcome.Failure(PortFailure.NOT_FOUND)
        val hint = NameHint(id ?: "$NAME_ID_PREFIX${state.nextNameId}", clean, cleanHeard(clean, heard))
        val names = if (id == null) state.names + hint else state.names.map { if (it.id == id) hint else it }
        if (names.size > MAX_NAMES || !NameHintsBlock.fits(names)) {
            return RememberOutcome.MemoryFull(state.names.take(OLDEST_IDS_IN_HINT).map { it.id })
        }
        save(state.copy(names = names, nextNameId = if (id == null) state.nextNameId + 1 else state.nextNameId))
        val forms = hint.heard.joinToString(", ") { "\"$it\"" }.ifEmpty { "similar-sounding words" }
        record(MemoryChangeKind.NAME_SAVED, "Speech recognition may write the name ${hint.name} as $forms")
        return if (id == null) RememberOutcome.Saved(hint.id) else RememberOutcome.Updated(hint.id)
    }

    /**
     * Removes the fact or name [id] (`m<n>` or `n<n>`); [ForgetOutcome.NotFound] when neither has
     * that id.
     */
    @Synchronized
    fun forgetFact(id: String): ForgetOutcome {
        val key = id.trim()
        val state = load()
        state.names.firstOrNull { it.id == key }?.let { hint ->
            save(state.copy(names = state.names - hint))
            record(MemoryChangeKind.NAME_FORGOTTEN, "Forgot the misheard forms of the name ${hint.name}")
            return ForgetOutcome.Forgotten
        }
        val fact = state.facts.firstOrNull { it.id == key } ?: return ForgetOutcome.NotFound
        save(state.copy(facts = state.facts.filterNot { it.id == key }))
        record(MemoryChangeKind.FACT_FORGOTTEN, "Forgot fact $key: ${fact.text}")
        return ForgetOutcome.Forgotten
    }

    /**
     * Removes every fact, name, place slot and comfort preference, marks `home` and `work` as cleared
     * so the startup link does not recreate them, and deletes the legacy assistant prefs keys
     * (`agent_memory`, `agent_day_memory`, `close_after_command`) and the raw backup of an
     * unreadable store ([KEY_MEMORY_V3_CORRUPT]). The fact id counter is kept so
     * ids are never reused; a change is recorded only when something was actually cleared. Saved
     * Places and the "earlier today" digests are outside this store.
     */
    @Synchronized
    fun forgetAll(): ForgetOutcome {
        val state = load()
        val hadItems = !snapshot().isEmpty
        val cleared = state.clearedPlaces + HOME_WORK_LABELS
        if (hadItems || cleared != state.clearedPlaces) {
            save(State(nextFactId = state.nextFactId, clearedPlaces = cleared, nextNameId = state.nextNameId))
            if (hadItems) record(MemoryChangeKind.ALL_FORGOTTEN, "Forgot all memory")
        }
        purgeLegacyKeys()
        return ForgetOutcome.Forgotten
    }

    /**
     * Deletes the legacy v1 prefs keys and the corrupt-store backup ([KEY_MEMORY_V3_CORRUPT]) that
     * would otherwise survive "Forget everything".
     */
    private fun purgeLegacyKeys() {
        val editor = prefs?.edit() ?: return
        editor.remove(MemoryMigration.KEY_LEGACY_MEMORY)
            .remove(MemoryMigration.KEY_LEGACY_DAY_MEMORY)
            .remove(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND)
            .remove(KEY_MEMORY_V3_CORRUPT)
            .apply()
    }

    // --- Legacy migration import ---

    /**
     * Merges legacy items from [MemoryMigration] without overwriting stored data: a place slot is
     * added only when its label is not stored and the driver never cleared it, a comfort
     * preference only when it was never set, and a fact only when no stored fact has the same
     * text (ignoring case). No conversation change is recorded and no event is emitted. Returns
     * true when the stored memory changed.
     */
    @Synchronized
    fun mergeMigrated(migrated: MigratedMemory): Boolean {
        val state = load()
        val now = clock()
        val places = mergeMigratedPlaces(state, migrated.slots)
        val comfort = mergeMigratedComfort(state, migrated.comfort, now)
        val (facts, nextFactId) = mergeMigratedFacts(state, migrated.facts, now)
        val changed = places != state.places || comfort != state.comfort || facts != state.facts
        if (changed) save(state.copy(nextFactId = nextFactId, places = places, comfort = comfort, facts = facts))
        return changed
    }

    /** Adds each migrated slot with a non-blank, new and uncleared label; stored slots are never replaced. */
    private fun mergeMigratedPlaces(state: State, slots: List<PlaceSlot>): Map<String, PlaceSlot> {
        val places = LinkedHashMap(state.places)
        slots.forEach { slot ->
            val label = normalizePlaceSlotLabel(slot.label)
            if (label.isNotEmpty() && label !in places && label !in state.clearedPlaces) {
                places[label] = slot.copy(label = label)
            }
        }
        return places
    }

    /** Adds each migrated comfort text for a preference that was never set, stamped [nowMs]. */
    private fun mergeMigratedComfort(
        state: State,
        incoming: Map<ComfortPreference, String>,
        nowMs: Long,
    ): Map<ComfortPreference, StoredComfort> {
        val comfort = LinkedHashMap(state.comfort)
        incoming.forEach { (preference, text) ->
            val clean = cleanText(text).take(MAX_TEXT_CHARS)
            if (clean.isNotEmpty() && preference !in comfort) {
                comfort[preference] = StoredComfort(clean, SOURCE_MIGRATED, nowMs)
            }
        }
        return comfort
    }

    /**
     * Appends each migrated fact that is non-blank and not already stored (ignoring case), stamped
     * with its legacy timestamp or [nowMs]. Returns the resulting facts and the next fact id.
     */
    private fun mergeMigratedFacts(
        state: State,
        incoming: List<MigratedFact>,
        nowMs: Long,
    ): Pair<List<MemoryFact>, Int> {
        val facts = state.facts.toMutableList()
        var nextFactId = state.nextFactId
        incoming.forEach { item ->
            val clean = cleanText(item.text).take(MAX_TEXT_CHARS)
            if (clean.isEmpty() || facts.any { it.text.equals(clean, ignoreCase = true) }) return@forEach
            val (id, following) = freshFact(nextFactId, facts)
            nextFactId = following
            val createdAt = item.createdAtMs?.takeIf { it > 0L } ?: nowMs
            facts += MemoryFact(
                id = id,
                topic = item.topic,
                text = clean,
                source = cleanSource(item.source).ifEmpty { SOURCE_MIGRATED },
                createdAtMs = createdAt,
                updatedAtMs = createdAt,
            )
        }
        return facts to nextFactId
    }

    // --- Persistence and helpers ---

    private fun load(): State {
        cached?.let { return it }
        val raw = prefs?.getString(AssistantSettings.KEY_MEMORY_V3, null)
        val stored = runCatching { decode(raw) }.getOrElse {
            backUpCorrupt(raw)
            State()
        }
        cached = stored
        return stored
    }

    /**
     * Keeps the unparseable stored string under [KEY_MEMORY_V3_CORRUPT] (the latest only), so the
     * next write of the empty fallback does not destroy the only copy. Never logs the content.
     */
    private fun backUpCorrupt(raw: String?) {
        if (raw.isNullOrBlank()) return
        prefs?.edit()?.putString(KEY_MEMORY_V3_CORRUPT, raw)?.apply()
        Log.w(TAG, "assistant memory unreadable; raw copy kept under $KEY_MEMORY_V3_CORRUPT")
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

        /** Maximum number of saved names. */
        const val MAX_NAMES = 30

        /** Maximum length of a name and of each misheard form. */
        const val MAX_NAME_CHARS = 60

        /** Misheard forms kept per name. */
        const val MAX_HEARD_FORMS = 6

        private const val NAME_ID_PREFIX = "n"
        private val NAME_BREAKING = Regex("[\"<>\\[\\];]")

        /** Number of oldest fact ids reported in [RememberOutcome.MemoryFull]. */
        const val OLDEST_IDS_IN_HINT = 5

        /** Normalized label of the Home slot. */
        const val LABEL_HOME = PLACE_SLOT_HOME

        /** Normalized label of the Work slot. */
        const val LABEL_WORK = PLACE_SLOT_WORK

        /** Labels [forgetAll] marks cleared, so the startup Home/Work link never recreates them. */
        private val HOME_WORK_LABELS: Set<String> = setOf(LABEL_HOME, LABEL_WORK)

        /**
         * Prefs key of the raw copy of an `assistant_memory_v3` value that could not be parsed.
         * Personal data: excluded from the backup ([com.bydmate.app.data.backup.BackupManager]).
         */
        const val KEY_MEMORY_V3_CORRUPT = "${AssistantSettings.KEY_MEMORY_V3}_corrupt"

        private const val TAG = "MemoryStore"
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

        /** `home`, `work`, then extras by label, using the same slot-label rule as the prompt block. */
        private fun orderedPlaces(places: Collection<PlaceSlot>): List<PlaceSlot> {
            val home = places.firstOrNull { homeWorkSlotLabel(it.label) == LABEL_HOME }
            val work = places.firstOrNull { homeWorkSlotLabel(it.label) == LABEL_WORK }
            val extras = places
                .filter { homeWorkSlotLabel(it.label) == null }
                .sortedBy { it.label }
            return listOfNotNull(home, work) + extras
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

        /** One line without the characters that delimit an entry of the NAMES block. */
        private fun cleanName(raw: String): String =
            cleanText(raw.replace(NAME_BREAKING, " ")).take(MAX_NAME_CHARS).trim()

        /**
         * Distinct, non-blank forms that differ from [name] itself; the newest are kept. Commas are
         * dropped because Settings separates forms with them.
         */
        private fun cleanHeard(name: String, heard: List<String>): List<String> = heard
            .map { cleanName(it.replace(',', ' ')) }
            .filter { form -> spokenKey(form).let { it.isNotEmpty() && it != spokenKey(name) } }
            .distinctBy(::spokenKey)
            .takeLast(MAX_HEARD_FORMS)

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
                slot.coordPrecision?.let { item.put("coord_precision", it) }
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
            val clearedArray = JSONArray()
            state.clearedPlaces.sorted().forEach(clearedArray::put)
            val namesArray = JSONArray()
            state.names.forEach { hint ->
                namesArray.put(
                    JSONObject().put("id", hint.id).put("name", hint.name).put("heard", JSONArray(hint.heard)),
                )
            }
            return JSONObject()
                .put("v", SCHEMA_VERSION)
                .put("nextFactId", state.nextFactId)
                .put("places", placesArray)
                .put("comfort", comfortObject)
                .put("facts", factsArray)
                .put("clearedPlaces", clearedArray)
                .put("nextNameId", state.nextNameId)
                .put("names", namesArray)
                .toString()
        }

        private fun decode(raw: String?): State {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return State()
            val root = JSONObject(text)
            val places = decodePlaces(root.optJSONArray("places"))
            val comfort = decodeComfort(root.optJSONObject("comfort"))
            val facts = decodeFacts(root.optJSONArray("facts"))
            val maxNumericId = facts.mapNotNull { it.id.removePrefix("m").toIntOrNull() }.maxOrNull() ?: 0
            val nextFactId = maxOf(root.optInt("nextFactId", 1), maxNumericId + 1, 1)
            val names = decodeNames(root.optJSONArray("names"))
            val maxNameId = names.mapNotNull { it.id.removePrefix(NAME_ID_PREFIX).toIntOrNull() }.maxOrNull() ?: 0
            return State(
                nextFactId = nextFactId,
                places = places,
                comfort = comfort,
                facts = facts,
                clearedPlaces = decodeClearedPlaces(root.optJSONArray("clearedPlaces")),
                nextNameId = maxOf(root.optInt("nextNameId", 1), maxNameId + 1),
                names = names,
            )
        }

        private fun decodeNames(array: JSONArray?): List<NameHint> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id", "").trim()
                val name = cleanName(item.optString("name", ""))
                if (id.isEmpty() || spokenKey(name).isEmpty()) return@mapNotNull null
                val heard = item.optJSONArray("heard")
                val forms = (0 until (heard?.length() ?: 0)).map { heard?.optString(it, "").orEmpty() }
                NameHint(id, name, cleanHeard(name, forms))
            }
        }

        private fun decodeClearedPlaces(array: JSONArray?): Set<String> {
            if (array == null) return emptySet()
            val result = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val label = normalizePlaceSlotLabel(array.optString(index, ""))
                if (label.isNotEmpty()) result += label
            }
            return result
        }

        /**
         * Decodes the stored slots keyed by normalized label. A canonical entry (its raw label
         * already equals the normalized label, e.g. `home`) wins over a duplicate legacy entry
         * that only normalizes to it (e.g. the Russian Home name); otherwise the later entry wins.
         */
        private fun decodePlaces(array: JSONArray?): Map<String, PlaceSlot> {
            if (array == null) return emptyMap()
            val result = LinkedHashMap<String, PlaceSlot>()
            val fromCanonicalLabel = HashMap<String, Boolean>()
            for (index in 0 until array.length()) {
                val entry = decodedPlaceEntry(array.optJSONObject(index)) ?: continue
                val (slot, canonical) = entry
                val existingCanonical = fromCanonicalLabel[slot.label]
                if (existingCanonical == null || canonical || !existingCanonical) {
                    result[slot.label] = slot
                    fromCanonicalLabel[slot.label] = canonical
                }
            }
            return result
        }

        /**
         * One stored place entry as its decoded [PlaceSlot] and whether its raw label already
         * equals the normalized label (a canonical entry), or null when the item is not a slot.
         */
        private fun decodedPlaceEntry(item: JSONObject?): Pair<PlaceSlot, Boolean>? {
            if (item == null) return null
            val slot = decodePlace(item) ?: return null
            val rawLabel = item.optString("label", "").trim()
            return slot to rawLabel.equals(slot.label, ignoreCase = true)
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
                coordPrecision = normalizeCoordPrecision(item.optString("coord_precision", "")),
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
