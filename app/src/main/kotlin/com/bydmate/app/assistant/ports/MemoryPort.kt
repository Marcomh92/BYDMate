package com.bydmate.app.assistant.ports

import com.bydmate.app.voice.HomeWorkPlaceKeywords
import java.util.Locale

/** Canonical normalized label of the Home place slot. */
const val PLACE_SLOT_HOME = HomeWorkPlaceKeywords.HOME_KEYWORD

/** Canonical normalized label of the Work place slot. */
const val PLACE_SLOT_WORK = HomeWorkPlaceKeywords.WORK_KEYWORD

/**
 * The canonical slot label named by [raw] when [raw] is a Home or Work slot label: the canonical
 * `home`/`work` label or a localized Home/Work place name in any supported driver language
 * ([HomeWorkPlaceKeywords.slotLabel]); null otherwise.
 *
 * [normalizePlaceSlotLabel] and the startup Home/Work saved-Place link (`MemoryMigration`) use
 * this label tier, so `" Home "` and the localized Home names ("Casa", "Zuhause", the Russian
 * word for home) all name the `home` slot.
 */
fun homeWorkSlotLabel(raw: String): String? = HomeWorkPlaceKeywords.slotLabel(raw)

/**
 * The canonical slot label named by [raw] only when [raw] is literally `home` or `work`
 * (trimmed, case-insensitive); null for localized keywords and other text. Navigation gives
 * these canonical keywords precedence over saved places.
 */
fun canonicalSlotLabel(raw: String): String? = HomeWorkPlaceKeywords.canonicalSlot(raw)

/**
 * Normalizes a place-slot label: trimmed and lowercased with [Locale.ROOT], with every Home or
 * Work slot label of any supported driver language mapped onto [PLACE_SLOT_HOME]/[PLACE_SLOT_WORK]
 * ([homeWorkSlotLabel]), so `" Home "` and localized Home names such as "Casa" become `home`. A
 * custom label such as "Office" stays a labelled extra slot.
 *
 * The write and read sides of [MemoryPort] both use this form, so `set_place{name:"Home"}` is
 * stored and found as `home`.
 */
fun normalizePlaceSlotLabel(raw: String): String =
    homeWorkSlotLabel(raw) ?: raw.trim().lowercase(Locale.ROOT)

/** Fact topic as the `remember.topic` schema enum (Section 4.7). */
enum class MemoryTopic(val wire: String) {
    PREFERENCE("preference"),
    PERSON("person"),
    ROUTINE("routine"),
    VEHICLE("vehicle"),
    OTHER("other");

    companion object {
        /** Maps a wire value to a topic; null or unknown values fall back to [OTHER]. */
        fun fromWire(value: String?): MemoryTopic =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: OTHER
    }
}

/** Comfort preferences offline voice commands read (Section 4.12). */
enum class ComfortPreference(val wire: String) {
    CLIMATE("climate"),
    SEAT("seat");

    companion object {
        /** Maps a wire value to a comfort preference, or null when it is absent or unknown. */
        fun fromWire(value: String?): ComfortPreference? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/** Value of [PlaceSlot.coordPrecision] for coordinates from a live fix, map pick or Places row (D3.3). */
const val COORD_PRECISION_EXACT = "EXACT"

/** Value of [PlaceSlot.coordPrecision] for a house-level geocode match (D3.3). */
const val COORD_PRECISION_HOUSE = "HOUSE"

/**
 * Normalizes a stored or incoming `coord_precision` to [COORD_PRECISION_EXACT] or
 * [COORD_PRECISION_HOUSE] (trimmed, case-insensitive); null for an absent or unknown value,
 * which means legacy or unknown precision.
 */
fun normalizeCoordPrecision(raw: String?): String? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
    COORD_PRECISION_EXACT -> COORD_PRECISION_EXACT
    COORD_PRECISION_HOUSE -> COORD_PRECISION_HOUSE
    else -> null
}

/** A place slot: `home`, `work` or a labelled extra (Section 4.12); [label] is always normalized with [normalizePlaceSlotLabel]. */
data class PlaceSlot(
    val label: String,
    val address: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** Linked saved Place id when the slot has coordinates; null for a text-only slot. */
    val placeId: Long? = null,
    val updatedAtMs: Long = 0L,
    /** Where the slot came from: the driver's utterance, or `(migrated)` for migrated data. */
    val source: String? = null,
    /**
     * How exact the slot coordinates are: [COORD_PRECISION_EXACT] (live fix, map pick, Places
     * row) or [COORD_PRECISION_HOUSE] (house-level geocode); null for a legacy or unknown
     * precision, which the Google Maps slot routing rule treats as not exact (D3.3, D3.4).
     */
    val coordPrecision: String? = null,
) {
    /** True when the slot carries coordinates that can be geofenced and routed by coordinate. */
    val hasCoordinates: Boolean get() = lat != null && lon != null
}

/** Outcome of reading one place slot. */
sealed interface PlaceSlotOutcome {
    data class Found(val slot: PlaceSlot) : PlaceSlotOutcome

    /** No slot with this label exists. */
    data object NotSet : PlaceSlotOutcome

    data class Failure(val reason: PortFailure) : PlaceSlotOutcome
}

/** A write of one place slot; [address] is null when only coordinates are known. */
data class PlaceSlotWrite(
    /** Slot label as given; [MemoryPort.savePlaceSlot] normalizes it with [normalizePlaceSlotLabel] before storing. */
    val label: String,
    val address: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val source: String,
    /**
     * Precision of the written coordinates: [COORD_PRECISION_EXACT] or [COORD_PRECISION_HOUSE];
     * null or an unknown value stores a slot without precision ([normalizeCoordPrecision]).
     */
    val coordPrecision: String? = null,
)

/** Outcome of saving a place slot. */
sealed interface PlaceSlotSaveOutcome {
    data class Saved(val slot: PlaceSlot) : PlaceSlotSaveOutcome

    /**
     * The slot would not stay rendered in the DRIVER MEMORY block within its budget; nothing was
     * stored and [oldestIds] lists the five oldest fact ids to forget first.
     */
    data class MemoryFull(val oldestIds: List<String>) : PlaceSlotSaveOutcome

    data class Failure(val reason: PortFailure) : PlaceSlotSaveOutcome
}

/** One stored fact; [source] is the driver's utterance recorded by the harness (AV-09). */
data class MemoryFact(
    val id: String,
    val topic: MemoryTopic,
    val text: String,
    val source: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/** Kind of a memory change, for compaction digests and `memory_changed` events (Section 4.12). */
enum class MemoryChangeKind {
    FACT_SAVED,
    FACT_UPDATED,
    FACT_FORGOTTEN,
    ALL_FORGOTTEN,
    PLACE_SAVED,
    COMFORT_SAVED,
    NAME_SAVED,
    NAME_FORGOTTEN,
}

/** One memory change made during the current conversation, oldest first. */
data class MemoryChange(
    val kind: MemoryChangeKind,
    val summary: String,
    val atMs: Long = 0L,
)

/** Outcome of a `remember` write. */
sealed interface RememberOutcome {
    /** A fact was stored; [id] is its `m<n>` id (null for a comfort preference). */
    data class Saved(val id: String? = null) : RememberOutcome

    /** An existing fact or comfort preference was updated; [id] is null for a comfort preference. */
    data class Updated(val id: String? = null) : RememberOutcome

    /** An identical fact is already stored. */
    data object Duplicate : RememberOutcome

    /** The fact limit or the memory block budget is reached; [oldestIds] lists the five oldest fact ids. */
    data class MemoryFull(val oldestIds: List<String>) : RememberOutcome

    data class Failure(val reason: PortFailure) : RememberOutcome
}

/** Outcome of a `forget` write. */
sealed interface ForgetOutcome {
    data object Forgotten : ForgetOutcome

    /** No fact has the requested id. */
    data object NotFound : ForgetOutcome

    data class Failure(val reason: PortFailure) : ForgetOutcome
}

/** Outcome of reading a comfort preference. */
sealed interface ComfortOutcome {
    /** [text] is the stored preference, or null when it was never set. */
    data class Value(val text: String?) : ComfortOutcome

    data class Failure(val reason: PortFailure) : ComfortOutcome
}

/**
 * Driver memory v2: place slots, facts, comfort preferences and conversation change deltas
 * (Section 4.12).
 *
 * The tools apply the write guard (`MemoryWriteGuard`) and the sensitive-action gate; this port
 * enforces the fact limit and the rendered DRIVER MEMORY block budget with no silent eviction
 * ([RememberOutcome.MemoryFull], [PlaceSlotSaveOutcome.MemoryFull]), and records each fact's
 * [MemoryFact.source]. Implemented by `MemoryService` over `MemoryStore` and bound to it in
 * `di/AssistantPortsModule`.
 */
@Suppress("TooManyFunctions") // one method per memory operation of the port contract
interface MemoryPort {
    /**
     * Reads a place slot by its label; implementations normalize [label] with [normalizePlaceSlotLabel]
     * before the lookup (`home`, `work`, or a short custom label).
     */
    suspend fun placeSlot(label: String): PlaceSlotOutcome

    /**
     * Saves or replaces a place slot. Implementations normalize [PlaceSlotWrite.label] with
     * [normalizePlaceSlotLabel] before storing and return the slot with its normalized label.
     * A slot with coordinates is linked to a saved Place (updated in place so automations stay
     * valid); a missing address may be filled from the location. Returns
     * [PlaceSlotSaveOutcome.MemoryFull] with the five oldest fact ids when the slot would not
     * stay rendered in the memory block within its budget (the written slot is never the one
     * trimmed to fit), storing nothing.
     */
    suspend fun savePlaceSlot(write: PlaceSlotWrite): PlaceSlotSaveOutcome

    /**
     * Stores a new fact; returns [RememberOutcome.MemoryFull] with the five oldest ids over the
     * fact limit or the rendered memory block budget.
     */
    suspend fun rememberFact(text: String, topic: MemoryTopic, source: String): RememberOutcome

    /**
     * Updates the fact [id]; a null [topic] keeps the stored topic. Returns
     * [RememberOutcome.MemoryFull] when the update would exceed the rendered memory block budget.
     */
    suspend fun updateFact(id: String, text: String, topic: MemoryTopic?, source: String): RememberOutcome

    /**
     * Stores the preferred cabin temperature or seat setting that offline voice commands read.
     * Returns [RememberOutcome.MemoryFull] with the five oldest fact ids when the comfort line
     * would no longer fit the rendered memory block.
     */
    suspend fun setComfort(preference: ComfortPreference, text: String, source: String): RememberOutcome

    /** Reads one comfort preference; [ComfortOutcome.Value] with a null text means it was never set. */
    suspend fun comfort(preference: ComfortPreference): ComfortOutcome

    /**
     * Saves [heard] as something speech recognition wrote for the name [name]; the name is added
     * when it is new. Returns [RememberOutcome.Duplicate] when that form is already known and
     * [RememberOutcome.MemoryFull] with the oldest name ids when no more names fit.
     */
    suspend fun rememberHeardName(name: String, heard: String): RememberOutcome =
        RememberOutcome.Failure(PortFailure.UNAVAILABLE)

    /** Removes one fact (`m<n>`) or saved name (`n<n>`) by id. */
    suspend fun forgetFact(id: String): ForgetOutcome

    /** Removes every fact, saved name, place slot and comfort preference. */
    suspend fun forgetAll(): ForgetOutcome

    /** Memory changes made during the current conversation, oldest first (compaction deltas). */
    suspend fun conversationChanges(): List<MemoryChange>

    /** Drops the conversation change list; called when the conversation ends. */
    suspend fun clearConversationChanges()

    /**
     * Returns the conversation change list and clears it in one step, oldest first. The default
     * implementation is the two calls `conversationChanges()` then `clearConversationChanges()`,
     * so implementations that keep the list in one store override it with an atomic take; then
     * a change recorded concurrently is never lost between a read and a clear.
     */
    suspend fun takeConversationChanges(): List<MemoryChange> {
        val changes = conversationChanges()
        clearConversationChanges()
        return changes
    }
}
