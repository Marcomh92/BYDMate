package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.PLACE_SLOT_HOME
import com.bydmate.app.assistant.ports.PLACE_SLOT_WORK
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.homeWorkSlotLabel
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import java.util.Locale

/**
 * Renders the System[1] DRIVER MEMORY block (Section 4.12).
 *
 * The block is the fixed [HEADER], a `Places:` line, a `Comfort:` line and a `Facts:` list with
 * `- [m<n>] (<topic>) <text>` entries; a section with no data is omitted, and an empty snapshot
 * renders as a blank string so System[1] omits the block. The rendered text stays within
 * [MAX_BLOCK_BYTES] UTF-8 bytes: when it would not, extra place slots (the last label
 * alphabetically) are dropped first, then comfort preferences; `home`/`work` slots and the header
 * always stay and facts are never dropped from the block. The write paths enforce the budget up
 * front, so only a snapshot saved before that guard or imported without one (the legacy memory
 * migration) can exceed [MAX_BLOCK_BYTES], and it then renders with every fact intact:
 * - [MemoryStore.rememberFact] and [MemoryStore.updateFact] return `RememberOutcome.MemoryFull`;
 * - [MemoryStore.savePlaceSlot] returns `PlaceSlotSaveOutcome.MemoryFull` when the written slot
 *   would not stay rendered after the trim policy of [render] ([fitsPlace]); the written slot is
 *   never the slot trimmed to make room;
 * - [MemoryStore.setComfort] returns `RememberOutcome.MemoryFull` when the comfort line would no
 *   longer stay rendered ([fitsComfort]).
 */
object MemoryPromptBlock {

    /** First line of the block. */
    const val HEADER =
        "DRIVER MEMORY (yours to maintain with remember / forget / set_place; changes made in this conversation override this block)"

    /** Maximum size of the rendered block in UTF-8 bytes (3 KB, Section 4.12). */
    const val MAX_BLOCK_BYTES = 3 * 1024

    /** Heading line of the facts section. */
    const val FACTS_HEADER = "Facts:"

    /** Renders [snapshot] as the DRIVER MEMORY block, or a blank string when nothing is stored. */
    fun render(snapshot: MemorySnapshot): String {
        if (snapshot.isEmpty) return ""
        var places = orderedPlaces(snapshot.places)
        var comfort = snapshot.comfort
        val facts = snapshot.facts
        var block = assembleBlock(places, comfort, facts)
        while (block.utf8Size() > MAX_BLOCK_BYTES) {
            val trimmedPlaces = dropLastExtraPlace(places)
            if (trimmedPlaces != null) {
                places = trimmedPlaces
            } else if (comfort.isNotEmpty()) {
                val lastKey = comfort.keys.last()
                comfort = comfort.filterKeys { it != lastKey }
            } else {
                // Facts are never dropped: the write paths refuse a fact that would not fit
                // (Section 4.12, no silent eviction).
                return block
            }
            block = assembleBlock(places, comfort, facts)
        }
        return block
    }

    /**
     * True when [snapshot] renders within [MAX_BLOCK_BYTES]; false when the `home`/`work` slots
     * and facts alone do not fit, which the fact write path refuses with its `MemoryFull`
     * outcome. Extra place slots and comfort preferences may be trimmed by [render] here.
     */
    fun fits(snapshot: MemorySnapshot): Boolean = render(snapshot).utf8Size() <= MAX_BLOCK_BYTES

    /**
     * True when [snapshot] renders within [MAX_BLOCK_BYTES] with the place slot labelled [label]
     * still rendered. The trim policy is [render]'s: extra place slots from the last label down
     * are dropped before comfort, so a written extra survives only when the block already fits
     * after dropping the extras that come after it, before [render] would reach it. A written
     * `home`/`work` slot is never trimmed and fits when [fits] does. The place-slot write path
     * refuses a slot for which this is false instead of storing a slot [render] would omit.
     */
    fun fitsPlace(snapshot: MemorySnapshot, label: String): Boolean {
        val key = normalizePlaceSlotLabel(label)
        val places = orderedPlaces(snapshot.places)
        val written = places.firstOrNull { normalizePlaceSlotLabel(it.label) == key }
            ?: return fits(snapshot)
        if (homeWorkSlotLabel(written.label) != null) return fits(snapshot)
        // render drops extra places from the last label down; keep the written extra and every
        // extra before it in that order (labels at or below the written one), dropping the rest.
        val kept = places.filter { homeWorkSlotLabel(it.label) != null || it.label <= written.label }
        return assembleBlock(kept, snapshot.comfort, snapshot.facts).utf8Size() <= MAX_BLOCK_BYTES
    }

    /**
     * True when [snapshot] fits with every comfort preference still rendered: the extra place
     * slots may be trimmed, but the full comfort line and all facts stay. The comfort write path
     * refuses a value that would otherwise be trimmed out of the block.
     */
    fun fitsComfort(snapshot: MemorySnapshot): Boolean {
        val homeAndWork = orderedPlaces(snapshot.places).filter { homeWorkSlotLabel(it.label) != null }
        return assembleBlock(homeAndWork, snapshot.comfort, snapshot.facts).utf8Size() <= MAX_BLOCK_BYTES
    }
}

private val WHITESPACE = Regex("\\s+")

private fun assembleBlock(
    places: List<PlaceSlot>,
    comfort: Map<ComfortPreference, String>,
    facts: List<MemoryFact>,
): String {
    val placeLine = placesLine(places)
    val comfortLine = comfortLine(comfort)
    val factLines = facts.mapNotNull(::factLine)
    if (placeLine == null && comfortLine == null && factLines.isEmpty()) return ""
    return buildList {
        add(MemoryPromptBlock.HEADER)
        if (placeLine != null) add(placeLine)
        if (comfortLine != null) add(comfortLine)
        if (factLines.isNotEmpty()) {
            add(MemoryPromptBlock.FACTS_HEADER)
            addAll(factLines)
        }
    }.joinToString("\n")
}

private fun orderedPlaces(places: List<PlaceSlot>): List<PlaceSlot> {
    val home = places.firstOrNull { homeWorkSlotLabel(it.label) == PLACE_SLOT_HOME }
    val work = places.firstOrNull { homeWorkSlotLabel(it.label) == PLACE_SLOT_WORK }
    val extras = places
        .filter { homeWorkSlotLabel(it.label) == null }
        .sortedBy { it.label }
    return listOfNotNull(home, work) + extras
}

/** Without the last extra place slot, or null when [places] holds only `home`/`work`. */
private fun dropLastExtraPlace(places: List<PlaceSlot>): List<PlaceSlot>? {
    val index = places.indexOfLast { homeWorkSlotLabel(it.label) == null }
    if (index < 0) return null
    return places.filterIndexed { position, _ -> position != index }
}

private fun placesLine(places: List<PlaceSlot>): String? {
    val rendered = places.mapNotNull { slot ->
        val value = slotValue(slot) ?: return@mapNotNull null
        "${slot.label} = $value"
    }
    return if (rendered.isEmpty()) null else "Places: " + rendered.joinToString("; ")
}

private fun slotValue(slot: PlaceSlot): String? {
    val address = oneLine(slot.address.orEmpty())
    if (address.isNotEmpty()) return address
    val lat = slot.lat
    val lon = slot.lon
    if (lat != null && lon != null) return String.format(Locale.ROOT, "%.5f, %.5f", lat, lon)
    return null
}

private fun comfortLine(comfort: Map<ComfortPreference, String>): String? {
    val parts = ComfortPreference.entries.mapNotNull { preference ->
        val value = oneLine(comfort[preference].orEmpty())
        if (value.isEmpty()) null else "${preference.wire} = $value"
    }
    return if (parts.isEmpty()) null else "Comfort: " + parts.joinToString("; ")
}

private fun factLine(fact: MemoryFact): String? {
    val text = oneLine(fact.text)
    if (text.isEmpty()) return null
    return "- [${fact.id}] (${fact.topic.wire}) $text"
}

private fun oneLine(text: String): String = text.replace(WHITESPACE, " ").trim()

private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size
