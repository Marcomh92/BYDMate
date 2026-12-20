package com.bydmate.app.assistant.memory

import android.content.SharedPreferences
import android.util.Log
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PLACE_SLOT_HOME
import com.bydmate.app.assistant.ports.PLACE_SLOT_WORK
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.homeWorkSlotLabel
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.repository.PlaceRepository
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Startup migration of the legacy prefs memory data (`agent_memory`) into [MemoryStore] v3 and
 * Home/Work linking of saved Places (Section 4.12).
 *
 * The old prefs JSON is read directly under [KEY_LEGACY_MEMORY] (v1 string array or v2 slots and
 * facts object). Legacy slots map as: `climate_pref` → comfort `climate`, `seat_pref` → comfort
 * `seat`, `name`, `charge_pref` and `nav_pref` → facts; legacy free facts become facts with
 * source [MemoryStore.SOURCE_MIGRATED]. After a successful merge, or when no legacy payload is
 * stored, [KEY_LEGACY_MEMORY] and the unmigrated v1 [KEY_LEGACY_DAY_MEMORY] key are deleted and
 * [KEY_MIGRATION_DONE] records that the migration ran; a payload that does not parse is logged
 * and left in prefs for manual recovery instead of being discarded. The marker lives in the same
 * `voice` prefs as the store, so a backup that already contains the v3 store skips the migration
 * after a restore, while a restore of an older backup without the marker runs it again.
 *
 * Saved Places named Home or Work in any supported driver language ([homeWorkSlotLabel]),
 * including the legacy Russian names, are linked into the `home`/`work` slots through
 * [MemoryStore.mergeMigrated]: during the legacy migration and at every startup for drivers
 * without legacy data, until both slots are set. A
 * stored slot is never overwritten and a slot the driver cleared is never recreated
 * ([MemoryStore.canAutoLinkPlaceSlot]). Existing v3 items are never overwritten, so both paths
 * are idempotent. Call [migrateIfNeeded] on startup and after a backup restore.
 */
class MemoryMigration(
    private val prefs: SharedPreferences,
    private val store: MemoryStore,
    private val places: PlaceRepository? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private data class LegacyData(
        val comfort: Map<ComfortPreference, String>,
        val facts: List<MigratedFact>,
    )

    /**
     * Runs the legacy import when [KEY_MIGRATION_DONE] is not set and then links saved Home and
     * Work Places into open slots; safe to call on every startup and after a backup restore.
     * Returns true when legacy items or Home/Work slots were added to the store now. When the
     * saved Places cannot be read it returns false without marking the legacy import done, so a
     * later call retries.
     */
    suspend fun migrateIfNeeded(): Boolean {
        if (prefs.getBoolean(KEY_MIGRATION_DONE, false)) {
            purgeLeftoverLegacyKeys()
            return linkHomeWorkPlaces()
        }
        val raw = prefs.getString(KEY_LEGACY_MEMORY, null)
        if (raw.isNullOrBlank()) {
            markDoneAndPurgeLegacy()
            return linkHomeWorkPlaces()
        }
        val legacy = LegacyParser.parse(raw)
        if (legacy == null) {
            // Not ours to discard: the payload exists but does not parse, so the key stays for
            // manual recovery and the import is retried on the next start.
            Log.w(TAG, "legacy agent_memory could not be parsed; left in prefs")
            return linkHomeWorkPlaces()
        }
        val slots = homeWorkSlots() ?: return false
        val merged = store.mergeMigrated(
            MigratedMemory(slots = slots, comfort = legacy.comfort, facts = legacy.facts),
        )
        markDoneAndPurgeLegacy()
        val linked = linkHomeWorkPlaces(slots)
        return merged || linked
    }

    /**
     * Links saved Places named Home or Work into the slots that are neither stored nor cleared by
     * the driver; runs at every startup until both slots are settled, so a driver without legacy
     * memory data still gets the link once a matching Place is saved. Returns true when a slot was
     * added. A repository read failure returns false and is retried by the next call. [savedSlots]
     * reuses the snapshot the legacy import already read.
     */
    private suspend fun linkHomeWorkPlaces(savedSlots: List<PlaceSlot>? = null): Boolean {
        val open = HOME_WORK_LABELS.filter(store::canAutoLinkPlaceSlot)
        if (open.isEmpty()) return false
        val slots = savedSlots ?: homeWorkSlots() ?: return false
        val matching = slots.filter { it.label in open }
        if (matching.isEmpty()) return false
        return store.mergeMigrated(MigratedMemory(slots = matching))
    }

    /** Records the finished legacy import in one edit and drops the consumed legacy keys. */
    private fun markDoneAndPurgeLegacy() {
        prefs.edit()
            .putBoolean(KEY_MIGRATION_DONE, true)
            .remove(KEY_LEGACY_MEMORY)
            .remove(KEY_LEGACY_DAY_MEMORY)
            .apply()
    }

    /** Deletes legacy keys a pre-purge build left behind when the migration marker is already set. */
    private fun purgeLeftoverLegacyKeys() {
        if (!prefs.contains(KEY_LEGACY_MEMORY) && !prefs.contains(KEY_LEGACY_DAY_MEMORY)) return
        prefs.edit().remove(KEY_LEGACY_MEMORY).remove(KEY_LEGACY_DAY_MEMORY).apply()
    }

    private suspend fun homeWorkSlots(): List<PlaceSlot>? {
        val repository = places ?: return emptyList()
        val all = try {
            repository.getAllSnapshot()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return null
        }
        val now = clock()
        val slots = ArrayList<PlaceSlot>(2)
        all.firstOrNull { homeWorkSlotLabel(it.name) == PLACE_SLOT_HOME }?.let {
            slots += placeSlot(MemoryStore.LABEL_HOME, it, now)
        }
        all.firstOrNull { homeWorkSlotLabel(it.name) == PLACE_SLOT_WORK }?.let {
            slots += placeSlot(MemoryStore.LABEL_WORK, it, now)
        }
        return slots
    }

    private fun placeSlot(label: String, place: PlaceEntity, nowMs: Long): PlaceSlot = PlaceSlot(
        label = label,
        address = null,
        lat = place.lat,
        lon = place.lon,
        placeId = place.id,
        updatedAtMs = nowMs,
        source = MemoryStore.SOURCE_MIGRATED,
    )

    /**
     * Decoder of the legacy prefs payloads (v1 string array, v2 slots and facts object), kept
     * separate so [MemoryMigration] stays focused on the prefs and store flow.
     */
    private object LegacyParser {
        // Legacy slot keys (`name`, `climate_pref`, `seat_pref`, `charge_pref`, `nav_pref`).
        private const val LEGACY_SLOT_NAME = "name"
        private const val LEGACY_SLOT_CLIMATE = "climate_pref"
        private const val LEGACY_SLOT_SEAT = "seat_pref"
        private const val LEGACY_SLOT_CHARGE = "charge_pref"
        private const val LEGACY_SLOT_NAV = "nav_pref"

        private const val FACT_PREFIX_NAME = "Driver name"
        private const val FACT_PREFIX_CHARGE = "Charging preference"
        private const val FACT_PREFIX_NAV = "Navigation preference"

        /** Parses a non-blank legacy payload; null when it is neither a v1 array nor a v2 object. */
        fun parse(raw: String): LegacyData? {
            val text = raw.trim()
            return try {
                if (text.startsWith("[")) parseV1(text) else parseV2(text)
            } catch (_: JSONException) {
                null
            }
        }

        /** Legacy v1 payload: a JSON array of free-fact strings. */
        private fun parseV1(raw: String): LegacyData {
            val array = JSONArray(raw)
            val facts = (0 until array.length()).mapNotNull { index ->
                val text = array.optString(index, "").trim()
                if (text.isEmpty()) null else MigratedFact(text = text, topic = MemoryTopic.OTHER)
            }
            return LegacyData(comfort = emptyMap(), facts = facts)
        }

        /** Legacy v2 payload: `{v:2, nextId, slots:{...}, facts:[{id,text,at}]}`. */
        private fun parseV2(raw: String): LegacyData {
            val root = JSONObject(raw)
            val slots = root.optJSONObject("slots")
            val comfort = LinkedHashMap<ComfortPreference, String>()
            val facts = ArrayList<MigratedFact>()
            if (slots != null) {
                legacySlot(slots, LEGACY_SLOT_CLIMATE)?.let { comfort[ComfortPreference.CLIMATE] = it }
                legacySlot(slots, LEGACY_SLOT_SEAT)?.let { comfort[ComfortPreference.SEAT] = it }
                legacySlot(slots, LEGACY_SLOT_NAME)?.let { value ->
                    facts += MigratedFact("$FACT_PREFIX_NAME: $value", MemoryTopic.OTHER)
                }
                legacySlot(slots, LEGACY_SLOT_CHARGE)?.let { value ->
                    facts += MigratedFact("$FACT_PREFIX_CHARGE: $value", MemoryTopic.PREFERENCE)
                }
                legacySlot(slots, LEGACY_SLOT_NAV)?.let { value ->
                    facts += MigratedFact("$FACT_PREFIX_NAV: $value", MemoryTopic.PREFERENCE)
                }
            }
            appendLegacyFacts(root.optJSONArray("facts"), facts)
            return LegacyData(comfort = comfort, facts = facts)
        }

        private fun appendLegacyFacts(array: JSONArray?, target: MutableList<MigratedFact>) {
            if (array == null) return
            for (index in 0 until array.length()) {
                legacyFact(array.optJSONObject(index))?.let(target::add)
            }
        }

        private fun legacyFact(item: JSONObject?): MigratedFact? {
            if (item == null) return null
            val text = item.optString("text", "").trim()
            if (text.isEmpty()) return null
            return MigratedFact(
                text = text,
                topic = MemoryTopic.OTHER,
                createdAtMs = item.optLong("at", 0L).takeIf { it > 0L },
            )
        }

        private fun legacySlot(slots: JSONObject, key: String): String? =
            slots.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val TAG = "MemoryMigration"

        /** Legacy prefs key holding the old memory facts (`agent_memory`). */
        const val KEY_LEGACY_MEMORY = "agent_memory"

        /** Legacy v1 prefs key holding the old day memory; never migrated, deleted once the import ran. */
        const val KEY_LEGACY_DAY_MEMORY = "agent_day_memory"

        /**
         * Marker in the `voice` prefs: the legacy data has been merged into the v3 store. It is
         * backed up with the file, so a restore of a v3 backup skips the migration and a restore
         * of an older backup (no marker) runs it again.
         */
        const val KEY_MIGRATION_DONE = "assistant_memory_v3_migrated"

        /** Slot labels the startup link considers. */
        private val HOME_WORK_LABELS: List<String> = listOf(MemoryStore.LABEL_HOME, MemoryStore.LABEL_WORK)
    }
}
