package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.PlaceSlot
import java.util.Locale

/**
 * Renders the System[1] DRIVER MEMORY block (Section 4.12).
 *
 * The block is the fixed [HEADER], a `Places:` line, a `Comfort:` line and a `Facts:` list with
 * `- [m<n>] (<topic>) <text>` entries; a section with no data is omitted, and an empty snapshot
 * renders as a blank string so System[1] omits the block. The rendered text never exceeds
 * [MAX_BLOCK_BYTES] UTF-8 bytes: when it would, the oldest facts are dropped first, then extra
 * place slots (the last label alphabetically), then comfort preferences. `home` and `work` stay
 * as long as they exist, and the header always stays.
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
        var facts = snapshot.facts
        var block = assembleBlock(places, comfort, facts)
        while (block.utf8Size() > MAX_BLOCK_BYTES) {
            if (facts.isNotEmpty()) {
                facts = facts.drop(1)
            } else {
                val trimmedPlaces = dropLastExtraPlace(places)
                if (trimmedPlaces != null) {
                    places = trimmedPlaces
                } else if (comfort.isNotEmpty()) {
                    val lastKey = comfort.keys.last()
                    comfort = comfort.filterKeys { it != lastKey }
                } else {
                    return block
                }
            }
            block = assembleBlock(places, comfort, facts)
        }
        return block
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
    val home = places.firstOrNull { it.label == MemoryStore.LABEL_HOME }
    val work = places.firstOrNull { it.label == MemoryStore.LABEL_WORK }
    val extras = places
        .filter { it.label != MemoryStore.LABEL_HOME && it.label != MemoryStore.LABEL_WORK }
        .sortedBy { it.label }
    return listOfNotNull(home, work) + extras
}

/** Without the last extra place slot, or null when [places] holds only `home`/`work`. */
private fun dropLastExtraPlace(places: List<PlaceSlot>): List<PlaceSlot>? {
    val index = places.indexOfLast { it.label != MemoryStore.LABEL_HOME && it.label != MemoryStore.LABEL_WORK }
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
