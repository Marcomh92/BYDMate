package com.bydmate.app.assistant.memory

import android.content.SharedPreferences
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/**
 * One-time migration of the legacy prefs memory data (`agent_memory`) into [MemoryStore] v3
 * (Section 4.12).
 *
 * The old prefs JSON is read directly under [KEY_LEGACY_MEMORY] (v1 string array or v2 slots and
 * facts object). Legacy slots
 * map as: `climate_pref` → comfort `climate`, `seat_pref` → comfort `seat`, `name`,
 * `charge_pref` and `nav_pref` → facts; legacy free facts become facts with source
 * [MemoryStore.SOURCE_MIGRATED]. Saved Places named Home or Work in any [VoiceLanguage], or by
 * the legacy Russian names, become linked `home`/`work` slots. Existing v3 items are never
 * overwritten, so the merge is idempotent.
 *
 * [KEY_MIGRATION_DONE] records that the migration ran. It lives in the same `voice` prefs as the
 * store, so a backup that already contains the v3 store skips the migration after a restore,
 * while a restore of an older backup without the marker runs it again. Call [migrateIfNeeded]
 * on startup and after a backup restore; it is a cheap no-op once done.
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
     * Imports the legacy data when [KEY_MIGRATION_DONE] is not set; safe to call on every
     * startup and after a backup restore. Returns true when legacy items were added to the store
     * now. When the saved Places cannot be read it returns false without marking the migration
     * done, so a later call retries.
     */
    suspend fun migrateIfNeeded(): Boolean {
        if (prefs.getBoolean(KEY_MIGRATION_DONE, false)) return false
        val legacy = parseLegacy(prefs.getString(KEY_LEGACY_MEMORY, null))
        if (legacy == null) {
            markDone()
            return false
        }
        val slots = homeWorkSlots() ?: return false
        val merged = store.mergeMigrated(
            MigratedMemory(slots = slots, comfort = legacy.comfort, facts = legacy.facts),
        )
        markDone()
        return merged
    }

    private fun markDone() {
        prefs.edit().putBoolean(KEY_MIGRATION_DONE, true).apply()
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
        all.firstOrNull { normalizeName(it.name) in HOME_NAMES }?.let { slots += placeSlot(MemoryStore.LABEL_HOME, it, now) }
        all.firstOrNull { normalizeName(it.name) in WORK_NAMES }?.let { slots += placeSlot(MemoryStore.LABEL_WORK, it, now) }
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

    private fun parseLegacy(raw: String?): LegacyData? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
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

    companion object {
        /** Legacy prefs key holding the old memory facts (`agent_memory`). */
        const val KEY_LEGACY_MEMORY = "agent_memory"

        /**
         * Marker in the `voice` prefs: the legacy data has been merged into the v3 store. It is
         * backed up with the file, so a restore of a v3 backup skips the migration and a restore
         * of an older backup (no marker) runs it again.
         */
        const val KEY_MIGRATION_DONE = "assistant_memory_v3_migrated"

        // Legacy slot keys (`name`, `climate_pref`, `seat_pref`, `charge_pref`, `nav_pref`).
        private const val LEGACY_SLOT_NAME = "name"
        private const val LEGACY_SLOT_CLIMATE = "climate_pref"
        private const val LEGACY_SLOT_SEAT = "seat_pref"
        private const val LEGACY_SLOT_CHARGE = "charge_pref"
        private const val LEGACY_SLOT_NAV = "nav_pref"

        private const val FACT_PREFIX_NAME = "Driver name"
        private const val FACT_PREFIX_CHARGE = "Charging preference"
        private const val FACT_PREFIX_NAV = "Navigation preference"

        // Legacy Russian names of the Home and Work Places, as unicode escapes only (AV-11).
        private const val LEGACY_HOME_NAME = "\u0414\u043e\u043c"
        private const val LEGACY_WORK_NAME = "\u0420\u0430\u0431\u043e\u0442\u0430"

        /** Lowercased names that identify a saved Place as Home, in every voice language. */
        private val HOME_NAMES: Set<String> = namesOf(MemoryStore.LABEL_HOME, LEGACY_HOME_NAME)

        /** Lowercased names that identify a saved Place as Work, in every voice language. */
        private val WORK_NAMES: Set<String> = namesOf(MemoryStore.LABEL_WORK, LEGACY_WORK_NAME)

        private fun namesOf(label: String, legacyName: String): Set<String> = buildSet {
            add(normalizeName(label))
            add(normalizeName(legacyName))
            VoiceLanguage.entries.forEach { language ->
                VoiceOverlayText.homeWorkPlaceName(language, label)?.let { add(normalizeName(it)) }
            }
        }

        private fun normalizeName(name: String): String = name.trim().lowercase(Locale.ROOT)
    }
}
