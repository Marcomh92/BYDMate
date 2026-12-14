package com.bydmate.app.navdata

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Reads the Google Maps guidance panel from its a11y tree.
 *
 * Google Maps exposes no documented, version-stable view ids for its navigation panel (unlike the
 * Yandex layouts [NavA11yExtractor] reads), so this extractor works from the visible text instead.
 * A guidance report needs:
 *
 * 1. a turn instruction [NavManeuverCodes] recognises;
 * 2. a distance coupled to it — inside its parent subtree, inside the instruction text itself
 *    (Maps sometimes merges "Поверните направо, 200 м"), or a bare number beside a unit sibling;
 * 3. neither text inside a scrollable container. Maps' step list is a scrolling list whose rows
 *    pair an instruction with a distance exactly like the driving card does, so the scroll test is
 *    what separates the driving card from a route preview.
 *
 * This is a text heuristic, not a contract. [Result.Panel] reports the weaker evidence — an
 * instruction with no coupled distance — so a repaint during guidance can be told apart from a
 * screen that never had a panel. An instruction in a language the dictionary does not know fails
 * closed to [Result.None] (DPP-003). Only text is read: lane guidance, camera icons and the map
 * itself are graphics and stay invisible to this path.
 */
internal object GoogleMapsA11yExtractor {

    /** The strongest statement the tree supports for one read. */
    sealed interface Result {
        /** Instruction and a coupled distance: feed the hub. */
        data class Guidance(val data: NavGuidance) : Result

        /** An instruction is on screen but no distance coupled to it. */
        data class Panel(val maneuverGaode: Int) : Result

        /** Nothing usable. [truncated] says the visited-node budget stopped the walk early. */
        data class None(val visited: Int, val truncated: Boolean) : Result
    }

    /** One text node with the ancestry and sibling position needed to couple it to another node. */
    private class Visit(
        val text: String,
        val parentId: Int,
        val ancestors: List<Int>,
        val siblingIndex: Int,
    )

    private class Walk {
        val instructions = ArrayList<Visit>()
        val distances = ArrayList<Visit>()
        val numbers = ArrayList<Visit>()
        val units = ArrayList<Visit>()
        var visited = 0
        var truncated = false
    }

    fun read(root: AccessibilityNodeInfo?): Result {
        if (root == null) return Result.None(0, false)
        val walk = Walk()
        walkNode(root, walk, parentId = -1, ancestors = emptyList(), depth = 0, siblingIndex = 0, inScrollable = false)
        // A summary line ("Прибытие 12:34") can match the dictionary before the maneuver card is
        // reached, so take the first instruction that actually has a distance, not the first one.
        val coupled = walk.instructions.firstNotNullOfOrNull { instruction ->
            coupledMeters(instruction, walk)?.let { meters -> instruction to meters }
        } ?: return panelOrNone(walk)
        val (instruction, meters) = coupled
        val code = NavManeuverCodes.fromA11yDescription(instruction.text)
        return Result.Guidance(
            NavGuidance(
                maneuverGaode = code,
                distanceMeters = meters,
                // The panel names the street inside the instruction; no separate street widget is
                // known, so road stays empty and the raw text is kept for the journal.
                maneuverRaw = NavManeuverRaw.text("desc", instruction.text),
                roadIsNextStreet = false,
            ),
        )
    }

    /** The distance this instruction carries, or null when nothing couples to it. */
    private fun coupledMeters(instruction: Visit, walk: Walk): Int? {
        // A root child has no card around it: only the root id would be "its parent", and that id
        // is shared by the whole window (it is deliberately absent from every ancestor chain).
        if (instruction.ancestors.isEmpty()) return null
        val cardId = instruction.parentId
        walk.distances.firstOrNull { cardId in it.ancestors }
            ?.let { distance -> parseMeters(distance.text)?.let { return it } }
        // Maps sometimes merges the distance into the instruction's own content description.
        if (!TIME_MARKER.containsMatchIn(instruction.text)) {
            NavGuidanceParser.parseDistanceMeters(instruction.text)?.let { return it }
        }
        // Or splits it into a bare number and a unit as adjacent siblings inside the card.
        val number = walk.numbers.firstOrNull { it.parentId == cardId }
        val unit = walk.units.firstOrNull { it.parentId == cardId && it.siblingIndex == number?.siblingIndex?.plus(1) }
        if (number != null && unit != null) return parseMeters("${number.text} ${unit.text}")
        return null
    }

    private fun parseMeters(text: String): Int? = NavGuidanceParser.parseDistanceMeters(text)

    private fun panelOrNone(walk: Walk): Result {
        val first = walk.instructions.firstOrNull()
        if (first == null) {
            if (walk.truncated) Log.w(TAG, "walk truncated at ${walk.visited} nodes")
            return Result.None(walk.visited, walk.truncated)
        }
        val code = NavManeuverCodes.fromA11yDescription(first.text)
        if (code != lastPanelCode) {
            lastPanelCode = code
            Log.i(TAG, "panel without coupled distance: code=$code " +
                "distances=${walk.distances.size} numbers=${walk.numbers.size}")
        }
        return Result.Panel(code)
    }

    // One recursive walk carries the whole traversal state; splitting it would thread the same
    // seven values through helpers without making either half easier to follow.
    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    private fun walkNode(
        node: AccessibilityNodeInfo,
        walk: Walk,
        parentId: Int,
        ancestors: List<Int>,
        depth: Int,
        siblingIndex: Int,
        inScrollable: Boolean,
    ) {
        if (depth > MAX_DEPTH) return
        if (walk.visited >= MAX_VISITED) {
            walk.truncated = true
            return
        }
        walk.visited++
        val id = walk.visited
        val scrollable = inScrollable || runCatching { node.isScrollable }.getOrDefault(false)
        if (!scrollable && runCatching { node.isVisibleToUser }.getOrDefault(false)) {
            nodeText(node)?.let { text ->
                val visit = { Visit(text, parentId, ancestors, siblingIndex) }
                when {
                    NavManeuverCodes.fromA11yDescription(text) != 0 -> walk.instructions += visit()
                    BARE_NUMBER.matches(text) -> walk.numbers += visit()
                    UNIT_ONLY.matches(text) -> walk.units += visit()
                    isPureDistance(text) -> walk.distances += visit()
                }
            }
        }
        if (walk.visited >= MAX_VISITED) {
            walk.truncated = true
            return
        }
        // The root's own id never enters an ancestor chain: every node would inherit it, and any
        // distance on screen would then couple to a root-level instruction.
        val childAncestors = if (depth == 0) emptyList() else ancestors + id
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(count, MAX_CHILDREN)) {
            if (walk.visited >= MAX_VISITED) {
                walk.truncated = true
                return
            }
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                walkNode(child, walk, id, childAncestors, depth + 1, i, scrollable)
            } finally {
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }
    }

    /** The node's own text, content description as the fallback; null when blank or unreadable. */
    private fun nodeText(node: AccessibilityNodeInfo): String? {
        val text = runCatching { node.text?.toString() }.getOrNull()?.trim()
        if (!text.isNullOrBlank()) return text
        return runCatching { node.contentDescription?.toString() }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }

    /** A distance with no time component: the route summary ("12 мин · 5,4 км") is not a maneuver
     *  distance, and the pure "5,4 км" alone is not coupled to an instruction. Anchored to a number
     *  so a street name that starts with "min"/"час" cannot reject a real distance. */
    private fun isPureDistance(text: String): Boolean {
        if (TIME_MARKER.containsMatchIn(text)) return false
        return NavGuidanceParser.parseDistanceMeters(text) != null
    }

    private const val TAG = "GoogleMapsA11y"
    private const val MAX_DEPTH = 14
    private const val MAX_VISITED = 600
    private const val MAX_CHILDREN = 24
    private var lastPanelCode = -1
    private val TIME_MARKER = Regex("(?i)\\d+\\s*(мин|min|час|hour|ч\\b)")
    private val BARE_NUMBER = Regex("^\\d{1,4}$")
    private val UNIT_ONLY = Regex("(?i)^(м|км|m|km)$")
}
