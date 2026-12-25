package com.bydmate.app.media

import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.navdata.NavPackages

/**
 * What one look at the Google Maps windows showed. [previewKey] is the visible text of the
 * directions header (origin, stop count, destination): it exists only to tell one preview from
 * another in memory and holds addresses, so it is never logged or persisted. [shape] is the
 * content-free description that may be logged. [bareStart] marks a Start button known by its
 * label alone, see [GoogleMapsStartButton.isBareLabelOnly].
 */
data class GoogleMapsScreen(
    val windowFound: Boolean = false,
    val guidance: Boolean = false,
    val preview: Boolean = false,
    val previewKey: String? = null,
    val shape: String = "window=no",
    val bareStart: Boolean = false,
)

/** Recognizes the Google Maps screens the Start button logic cares about, by view ids. */
object GoogleMapsScreenReader {

    /** The screen across [roots], the roots of the Google Maps windows; empty means no window. */
    fun read(roots: List<AccessibilityNodeInfo>): GoogleMapsScreen {
        if (roots.isEmpty()) return GoogleMapsScreen()
        val header = roots.firstOrNull(::isDirectionsPreview)
        return GoogleMapsScreen(
            windowFound = true,
            guidance = roots.any(::isGuidance),
            preview = header != null || roots.any { GoogleMapsStartButton.visible(it) },
            previewKey = header?.let(::headerText),
            shape = roots.joinToString(" | ", prefix = "window=yes ", transform = ::shapeOf),
            bareStart = header == null && roots.any { GoogleMapsStartButton.isBareLabelOnly(it) },
        )
    }

    /** True when [root] shows active turn-by-turn guidance. */
    fun isGuidance(root: AccessibilityNodeInfo): Boolean =
        GUIDANCE_VIEW_IDS.any { id -> viewNodes(root, id).any(::isVisible) }

    /** True when [root] shows the directions header or the trip card of a route preview. */
    fun isDirectionsPreview(root: AccessibilityNodeInfo): Boolean =
        DIRECTIONS_VIEW_IDS.any { id -> viewNodes(root, id).any(::isVisible) }

    /**
     * The nodes of [root] with the view id [id]. Both resource packages are tried because a
     * renamed (patched) APK may keep the original one.
     */
    fun viewNodes(root: AccessibilityNodeInfo, id: String): List<AccessibilityNodeInfo> {
        val windowPackage = runCatching { root.packageName?.toString() }.getOrNull()
        return (listOfNotNull(windowPackage) + NavPackages.GOOGLE_MAPS_ORDERED).distinct().flatMap { pkg ->
            runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$id") }.getOrNull().orEmpty()
        }
    }

    private fun isVisible(node: AccessibilityNodeInfo): Boolean =
        runCatching { node.isVisibleToUser }.getOrDefault(false)

    private fun headerText(root: AccessibilityNodeInfo): String? {
        val texts = mutableListOf<String>()
        viewNodes(root, HEADER_VIEW_ID).forEach { collectTexts(it, texts, depth = 0) }
        return texts.joinToString("\n").takeIf { it.isNotEmpty() }
    }

    /** The travel mode tabs are skipped: their travel time changes while the route stays. */
    private fun collectTexts(node: AccessibilityNodeInfo, into: MutableList<String>, depth: Int) {
        val className = runCatching { node.className?.toString() }.getOrNull().orEmpty()
        if (depth > MAX_DEPTH || className.endsWith(MODE_TABS_CLASS) || !isVisible(node)) return
        runCatching { node.text?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }?.let(into::add)
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            collectTexts(child, into, depth + 1)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
        }
    }

    private fun shapeOf(root: AccessibilityNodeInfo): String {
        val pkg = runCatching { root.packageName?.toString() }.getOrNull()
        val variant = if (pkg == NavPackages.GOOGLE_MAPS_MICROG) "patched" else "original"
        return "variant=$variant header=${isDirectionsPreview(root)} guidance=${isGuidance(root)} " +
            GoogleMapsStartButton.candidateShape(root)
    }

    private const val HEADER_VIEW_ID = "header_container"
    private const val MODE_TABS_CLASS = "HorizontalScrollView"
    private const val MAX_DEPTH = 20

    // Measured on Maps 11.71: none of these exist on a place page or on the guidance screen.
    private val DIRECTIONS_VIEW_IDS = listOf(
        HEADER_VIEW_ID,
        "trip_view",
        "directions_startpoint_textbox",
        "directions_endpoint_textbox",
    )

    private val GUIDANCE_VIEW_IDS = listOf(
        "nav_container",
        "nav_sheet",
        "navigation_time_remaining_label",
    )
}
