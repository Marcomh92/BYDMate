package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.media.GoogleMapsStartButton

/**
 * Reads the destination from the Google Maps screens that precede guidance: the directions preview
 * and the place page. Uses view ids by their entry name (a patched APK keeps another resource
 * package than its window package), then structure, never visible words; anything ambiguous reads
 * as [Result.None].
 */
@Suppress("TooManyFunctions") // one small reader per screen shape
internal object GoogleMapsDestinationReader {

    sealed interface Result {
        /** Directions preview; [destination] is the final one, [stops] the destinations before and including it. */
        data class Preview(val destination: String, val stops: Int) : Result

        /** Place page: [destination] is the place's name and address. */
        data class Place(val destination: String) : Result

        object None : Result
    }

    /** A detached copy of the readable part of a node, so parsing owns no framework nodes. */
    private class Node(
        val id: String,
        val className: String,
        val text: String,
        val description: String,
        val isClickable: Boolean,
        val children: List<Node>,
    ) {
        /** This node and its descendants, depth first. */
        fun walk(): Sequence<Node> = sequence {
            yield(this@Node)
            children.forEach { yieldAll(it.walk()) }
        }
    }

    /**
     * Reads the window [root], which stays the caller's. The id lookups are cheap; [allowWalk]
     * permits copying the whole tree when they find nothing.
     */
    fun read(root: AccessibilityNodeInfo?, allowWalk: Boolean = true): Result {
        if (root == null) return Result.None
        for (id in ANCHOR_IDS) {
            val anchor = findById(root, id) ?: continue
            val result = parse(anchor)
            if (result != Result.None) return result
        }
        if (!allowWalk) return Result.None
        return parse(copy(root) ?: return Result.None)
    }

    /**
     * True when the clicked [source] starts guidance: a known Start control, or on a place page
     * of [placeDestination] the second item of the action row whose first item is Directions.
     * [source] stays the caller's.
     */
    fun isStartControl(source: AccessibilityNodeInfo, placeDestination: String?): Boolean {
        if (GoogleMapsStartButton.isStartControl(source)) return true
        if (placeDestination == null) return false
        val item = runCatching { source.parent }.getOrNull() ?: return false
        val row = runCatching { item.parent }.getOrNull()
        val isSecondItem = row != null && row.childCount >= 2 && row.getChild(1) == item
        val first = if (isSecondItem) row?.getChild(0) else null
        val directions = first?.let { copy(it) }
        return directions?.walk()?.any { sanitize(it.description).endsWith(placeDestination) } ?: false
    }

    /**
     * Third-party screen text as a destination label: one line, no control or format characters,
     * trimmed and capped at [MAX_LENGTH]; "" when nothing remains.
     */
    fun sanitize(raw: String): String =
        raw.replace(UNPRINTABLE, " ").replace(WHITESPACE, " ").trim().take(MAX_LENGTH).trim()

    private fun parse(tree: Node): Result {
        val endpoint = find(tree, ENDPOINT_BOX)
        if (endpoint != null) return preview(firstText(endpoint), stops = 1)
        val multiStop = find(tree, HEADER)?.let(::multiStopPreview)
        if (multiStop != null) return multiStop
        val place = placePage(tree)
        if (place != Result.None) return place
        return previewByStructure(tree)
    }

    private fun preview(raw: String, stops: Int): Result {
        val destination = sanitize(raw)
        if (destination.isEmpty()) return Result.None
        return Result.Preview(destination, stops)
    }

    /** The multi-stop header is a column of origin, stop count and final destination. */
    private fun multiStopPreview(header: Node): Result? {
        val column = header.walk().map { node ->
            node.children.filter { it.className.endsWith(TEXT_VIEW) && it.text.isNotBlank() }
        }.firstOrNull { it.size == 3 } ?: return null
        // The header counts the stops before the final destination.
        val intermediates = DIGITS.find(column[1].text)?.value?.toIntOrNull() ?: return null
        return preview(column[2].text, stops = intermediates + 1)
    }

    /**
     * The Directions button's description ends in "<place title>, <address>" after a localised
     * prefix. Without the card id the title is the TextView described by its own text. A list of
     * search results has the same shape once per result, so it names no single destination.
     */
    private fun placePage(tree: Node): Result {
        val page = find(tree, PLACE_PAGE)
        if (page == null && isResultsList(tree)) return Result.None
        val scope = page ?: tree
        val nodes = scope.walk().toList()
        val card = find(scope, PLACE_CARD)
        val title = card?.walk()?.firstOrNull { it.className.endsWith(TEXT_VIEW) && it.text.isNotBlank() }
            ?: nodes.firstOrNull { it.className.endsWith(TEXT_VIEW) && it.text.isNotBlank() && it.text == it.description }
            ?: return Result.None
        val name = title.text.trim()
        if (name.length < 2) return Result.None
        val directions = nodes.asSequence()
            .dropWhile { it !== title }
            .firstOrNull { node ->
                node.isClickable && node.className.endsWith(BUTTON) &&
                    node.description.contains(name) && node.description.trim() != name
            } ?: return Result.None
        val destination = sanitize(directions.description.substring(directions.description.indexOf(name)))
        return Result.Place(destination)
    }

    /** The search box is on screen, or more than one self-described title has a button naming it. */
    private fun isResultsList(tree: Node): Boolean {
        if (find(tree, SEARCH_BOX) != null) return true
        val nodes = tree.walk().toList()
        val buttons = nodes.filter { it.isClickable && it.className.endsWith(BUTTON) }.map { it.description.trim() }
        val titles = nodes.filter { it.className.endsWith(TEXT_VIEW) && it.text.isNotBlank() && it.text == it.description }
            .map { it.text.trim() }
        return titles.count { title -> buttons.any { it != title && it.contains(title) } } > 1
    }

    /** Ids dropped: the preview is the one screen with two sibling text boxes and a travel-mode strip. */
    private fun previewByStructure(tree: Node): Result {
        val nodes = tree.walk().toList()
        if (nodes.none { it.className.endsWith(HORIZONTAL_SCROLL) }) return Result.None
        if (nodes.count { it.className.endsWith(EDIT_TEXT) } != 2) return Result.None
        val boxes = nodes.map { node -> node.children.filter { it.className.endsWith(EDIT_TEXT) } }
            .firstOrNull { it.size == 2 } ?: return Result.None
        return preview(firstText(boxes[1]), stops = 1)
    }

    private fun firstText(node: Node): String = node.walk().firstOrNull { it.text.isNotBlank() }?.text.orEmpty()

    private fun find(tree: Node, id: String): Node? = tree.walk().firstOrNull { it.id == id }

    /** The first visible node with entry name [id] the framework's id index knows, copied. */
    private fun findById(root: AccessibilityNodeInfo, id: String): Node? {
        val windowPackage = runCatching { root.packageName?.toString() }.getOrNull()
        val prefixes = listOfNotNull(windowPackage, NavPackages.GOOGLE_MAPS_ORIGINAL).distinct()
        for (prefix in prefixes) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId("$prefix:id/$id") }
                .getOrNull().orEmpty()
            val found = matches.firstOrNull { it.isVisibleToUser }?.let { copy(it) }
            @Suppress("DEPRECATION")
            matches.forEach { runCatching { it.recycle() } }
            if (found != null) return found
        }
        return null
    }

    /** Copies [root] and its visible descendants, at most [MAX_NODES] and [MAX_DEPTH] deep. */
    private fun copy(root: AccessibilityNodeInfo): Node? = runCatching { copyNode(root, 0, intArrayOf(MAX_NODES)) }
        .getOrNull()

    private fun copyNode(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): Node {
        budget[0]--
        val children = ArrayList<Node>()
        val count = if (depth < MAX_DEPTH) node.childCount else 0
        var index = 0
        while (index < count && budget[0] > 0) {
            val child = node.getChild(index++) ?: continue
            if (child.isVisibleToUser) children += copyNode(child, depth + 1, budget)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
        }
        return Node(
            id = entryName(node),
            className = node.className?.toString().orEmpty(),
            text = node.text?.toString().orEmpty(),
            description = node.contentDescription?.toString().orEmpty(),
            isClickable = node.isClickable,
            children = children,
        )
    }

    private fun entryName(node: AccessibilityNodeInfo): String =
        runCatching { node.viewIdResourceName }.getOrNull()?.substringAfter(":id/").orEmpty()

    const val MAX_LENGTH = 160
    private const val MAX_NODES = 500
    private const val MAX_DEPTH = 30
    private const val ENDPOINT_BOX = "directions_endpoint_textbox"
    private const val HEADER = "header_container"
    private const val PLACE_PAGE = "place_page_view"
    private const val PLACE_CARD = "business_place_card"
    private const val SEARCH_BOX = "search_omnibox_text_box"
    private val ANCHOR_IDS = listOf(ENDPOINT_BOX, HEADER, PLACE_PAGE)
    private const val TEXT_VIEW = "TextView"
    private const val EDIT_TEXT = "EditText"
    private const val BUTTON = "Button"
    private const val HORIZONTAL_SCROLL = "HorizontalScrollView"
    private val UNPRINTABLE = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")
    private val WHITESPACE = Regex("""\s+""")
    private val DIGITS = Regex("""\d+""")
}
