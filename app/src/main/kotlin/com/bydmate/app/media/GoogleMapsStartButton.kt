package com.bydmate.app.media

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.navdata.NavPackages
import java.util.Locale

/**
 * The Google Maps "Start" button on the directions preview — the button the driver would tap
 * to turn a preview into active guidance — read and pressed through the accessibility tree.
 *
 * Mirrors [NaviGoButton]: the button is matched inside a Google Maps package window only,
 * either by one of the [START_VIEW_IDS] view ids or by a localized Start label/description
 * ([START_TEXTS], trimmed and compared without case). The matched node (or the nearest
 * clickable ancestor) must be visible to the user; any other control is never tapped.
 */
object GoogleMapsStartButton {

    /** Is a visible, clickable Start button present in [root]'s Google Maps window? */
    fun visible(root: AccessibilityNodeInfo?): Boolean = root != null && findStart(root) != null

    /** Presses the Start button; false when it is absent, not clickable, or the framework refused. */
    fun click(root: AccessibilityNodeInfo?): Boolean {
        val match = root?.let { findStart(it) }
        if (match == null) {
            Log.i(TAG, "start button: found=no pressed=false")
            return false
        }
        val clicked = runCatching { match.node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            .getOrDefault(false)
        Log.i(TAG, "start button: found=${match.source} pressed=$clicked")
        return clicked
    }

    /** A matched clickable node and how it was found (`id` or `text`). */
    private data class Match(val node: AccessibilityNodeInfo, val source: String)

    private fun findStart(root: AccessibilityNodeInfo): Match? {
        val pkg = runCatching { root.packageName?.toString() }.getOrNull() ?: return null
        if (pkg !in NavPackages.GOOGLE_MAPS) return null
        return findByViewId(root, pkg) ?: findByText(root, pkg)
    }

    /** The first visible, clickable candidate found by view id. */
    private fun findByViewId(root: AccessibilityNodeInfo, pkg: String): Match? {
        for (id in START_VIEW_IDS) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$id") }.getOrNull()
                ?: continue
            val found = nodes.firstNotNullOfOrNull { clickableTarget(it, pkg) }
            if (found != null) return Match(found, ID_SOURCE)
        }
        return null
    }

    /** The first visible, clickable node whose label or content description is a Start text. */
    private fun findByText(root: AccessibilityNodeInfo, pkg: String): Match? {
        for (text in START_TEXTS) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(text) }.getOrNull() ?: continue
            val found = nodes.firstNotNullOfOrNull { candidate ->
                if (matchesStartText(candidate)) clickableTarget(candidate, pkg) else null
            }
            if (found != null) return Match(found, TEXT_SOURCE)
        }
        return null
    }

    /** [candidate] or the nearest clickable ancestor, visible and owned by the Google Maps [pkg]. */
    private fun clickableTarget(candidate: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        if (!isVisible(candidate)) return null
        var node: AccessibilityNodeInfo? = candidate
        var hops = 0
        while (node != null && !node.isClickable && hops < PARENT_HOPS) {
            node = runCatching { node?.parent }.getOrNull()
            hops++
        }
        val target = node ?: return null
        if (!runCatching { target.isClickable }.getOrDefault(false)) return null
        if (!isVisible(target)) return null
        val owner = runCatching { target.packageName?.toString() }.getOrNull()
        if (owner != null && owner != pkg) return null
        return target
    }

    private fun isVisible(node: AccessibilityNodeInfo): Boolean =
        runCatching { node.isVisibleToUser }.getOrDefault(false)

    private fun matchesStartText(node: AccessibilityNodeInfo): Boolean {
        val text = normalized(runCatching { node.text?.toString() }.getOrNull())
        if (text != null && text in START_TEXTS_NORMALIZED) return true
        val description = normalized(runCatching { node.contentDescription?.toString() }.getOrNull())
        return description != null && description in START_TEXTS_NORMALIZED
    }

    private fun normalized(value: String?): String? =
        value?.trim()?.replace(WHITESPACE, " ")?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    private const val TAG = "GoogleMapsStartButton"
    private const val ID_SOURCE = "id"
    private const val TEXT_SOURCE = "text"

    /** How far up from a matched text node to look for its clickable button container. */
    private const val PARENT_HOPS = 6

    private val WHITESPACE = Regex("\\s+")

    /**
     * Best-effort view-id names of the Start button inside a Google Maps directions preview;
     * Maps exposes no documented stable ids, so the localized text match is the fallback.
     */
    private val START_VIEW_IDS = listOf(
        "start_button",
        "directions_start_button",
        "route_start_button",
        "navigation_start_button",
    )

    // Localized "Start" labels of the directions preview (D2.4): en/nl Start; nl/de Starten;
    // fr Demarrer with its accent; ru three labels. Escapes keep non-ASCII literals out of source.
    private val START_TEXTS = setOf(
        "Start",
        "Starten",
        "D\u00e9marrer",
        "\u041d\u0430\u0447\u0430\u0442\u044c",
        "\u041f\u043e\u0435\u0445\u0430\u043b\u0438",
        "\u0412 \u043f\u0443\u0442\u044c",
    )

    private val START_TEXTS_NORMALIZED: Set<String> =
        START_TEXTS.mapNotNull(::normalized).toSet()
}
