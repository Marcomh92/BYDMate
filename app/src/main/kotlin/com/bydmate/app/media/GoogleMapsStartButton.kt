package com.bydmate.app.media

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.navdata.NavPackages
import java.util.Locale

/**
 * The Google Maps "Start" button on the directions preview — the button the driver would tap
 * to turn a preview into active guidance — read and pressed through the accessibility tree.
 *
 * Mirrors [NaviGoButton]: the button is matched inside a Google Maps package window only, never
 * while guidance is on screen, by one of these, compared trimmed and without case:
 *  - a [START_VIEW_IDS] view id (unless it is labelled as a route simulation);
 *  - a "start navigation" content description ([NAVIGATION_DESCRIPTIONS]), which only the
 *    preview button carries, so it also serves Maps versions without view ids;
 *  - a bare Start label ([START_LABELS]) on a directions preview;
 *  - a bare Start label on a screen without known directions ids (newer Maps builds), only when
 *    nothing marks it as a place page, which has a "Start" of its own, and it leads to exactly
 *    one button. Callers additionally hold such a press until Maps had time to handle the link
 *    ([isBareLabelOnly]).
 * The matched node, a clickable child covering it or the nearest clickable ancestor must be
 * visible to the user.
 */
@Suppress("TooManyFunctions") // one small matcher per way Maps names the button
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

    /** True when [node] itself, as clicked by the driver, reads as a control that starts guidance. */
    fun isStartControl(node: AccessibilityNodeInfo): Boolean {
        if (hasText(node, SIMULATION_LABELS)) return false
        val id = runCatching { node.viewIdResourceName }.getOrNull()?.substringAfter(":id/")
        return id in START_VIEW_IDS || hasText(node, NAVIGATION_DESCRIPTIONS) || hasText(node, START_LABELS)
    }

    /** [isStartControl] for a clicked control that is already gone, by the [labels] its event carries. */
    fun isStartLabel(labels: List<CharSequence?>): Boolean {
        val wanted = (START_LABELS + NAVIGATION_DESCRIPTIONS).mapNotNull(::normalized)
        return labels.any { normalized(it?.toString()) in wanted }
    }

    /** True when the only sign of a directions preview in [root] is the bare Start label itself. */
    fun isBareLabelOnly(root: AccessibilityNodeInfo): Boolean =
        findStart(root)?.source == LABEL_SOURCE && !GoogleMapsScreenReader.isDirectionsPreview(root)

    /** Which Start ids and label classes [root] holds, as counts and names fit for the log. */
    fun candidateShape(root: AccessibilityNodeInfo): String {
        val ids = START_VIEW_IDS.filter { GoogleMapsScreenReader.viewNodes(root, it).isNotEmpty() }
        val labels = textNodes(root, START_LABELS).size
        val descriptions = textNodes(root, NAVIGATION_DESCRIPTIONS).size
        return "ids=${ids.joinToString(",").ifEmpty { "none" }} labels=$labels descriptions=$descriptions"
    }

    /** A matched clickable node and how it was found (`id`, `description` or `label`). */
    private data class Match(val node: AccessibilityNodeInfo, val source: String)

    private fun findStart(root: AccessibilityNodeInfo): Match? {
        val pkg = runCatching { root.packageName?.toString() }.getOrNull() ?: return null
        if (pkg !in NavPackages.GOOGLE_MAPS || GoogleMapsScreenReader.isGuidance(root)) return null
        val byId = START_VIEW_IDS.asSequence()
            .flatMap { GoogleMapsScreenReader.viewNodes(root, it) }
            .filterNot { hasText(it, SIMULATION_LABELS) }
        firstMatch(byId, pkg, "id")?.let { return it }
        firstMatch(textNodes(root, NAVIGATION_DESCRIPTIONS).asSequence(), pkg, "description")?.let { return it }
        return findByLabel(root, pkg)
    }

    private fun findByLabel(root: AccessibilityNodeInfo, pkg: String): Match? {
        val targets = textNodes(root, START_LABELS).mapNotNull { clickableTarget(it, pkg) }.distinct()
        val target = targets.firstOrNull() ?: return null
        val accepted = GoogleMapsScreenReader.isDirectionsPreview(root) ||
            (targets.size == 1 && !isPlacePage(root, target))
        return Match(target, LABEL_SOURCE).takeIf { accepted }
    }

    private fun firstMatch(candidates: Sequence<AccessibilityNodeInfo>, pkg: String, source: String): Match? =
        candidates.firstNotNullOfOrNull { clickableTarget(it, pkg) }?.let { Match(it, source) }

    /** The nodes of [root] whose text or content description is exactly one of [texts]. */
    private fun textNodes(root: AccessibilityNodeInfo, texts: Set<String>): List<AccessibilityNodeInfo> =
        texts.flatMap { text ->
            runCatching { root.findAccessibilityNodeInfosByText(text) }.getOrNull().orEmpty()
                .filter { hasText(it, texts) }
        }.distinct()

    private fun hasText(node: AccessibilityNodeInfo, texts: Set<String>): Boolean {
        val wanted = texts.mapNotNull(::normalized)
        val text = normalized(runCatching { node.text?.toString() }.getOrNull())
        val description = normalized(runCatching { node.contentDescription?.toString() }.getOrNull())
        return text in wanted || description in wanted
    }

    private fun normalized(value: String?): String? =
        value?.trim()?.replace(WHITESPACE, " ")?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    // Logged under RouteStarter so the LogRecorder allowlist keeps the press line.
    private const val TAG = "RouteStarter"

    private const val LABEL_SOURCE = "label"

    private val WHITESPACE = Regex("\\s+")

    /** Maps exposes no documented stable ids, so the text matches back these up. */
    private val START_VIEW_IDS = listOf(
        "start_button",
        "start_button_directions_list",
        "directions_start_button",
        "route_start_button",
        "navigation_start_button",
    )

    // en/pl, nl/de, fr, es/pt, it, then three ru labels and pl "Rozpocznij" (D2.4). Escapes keep
    // non-ASCII literals out of source.
    private val START_LABELS = setOf(
        "Start",
        "Starten",
        "D\u00e9marrer",
        "Iniciar",
        "Avvia",
        "\u041d\u0430\u0447\u0430\u0442\u044c",
        "\u041f\u043e\u0435\u0445\u0430\u043b\u0438",
        "\u0412 \u043f\u0443\u0442\u044c",
        "Rozpocznij",
    )

    // en, nl, de, fr, es, it (two), pt, ru (two), pl (two).
    private val NAVIGATION_DESCRIPTIONS = setOf(
        "Start navigation",
        "Navigatie starten",
        "Navigation starten",
        "D\u00e9marrer la navigation",
        "Iniciar navegaci\u00f3n",
        "Avvia il Navigatore",
        "Avvia navigazione",
        "Iniciar navega\u00e7\u00e3o",
        "\u041d\u0430\u0447\u0430\u0442\u044c \u043d\u0430\u0432\u0438\u0433\u0430\u0446\u0438\u044e",
        "\u0417\u0430\u043f\u0443\u0441\u0442\u0438\u0442\u044c " +
            "\u043d\u0430\u0432\u0438\u0433\u0430\u0446\u0438\u044e",
        "Rozpocznij nawigacj\u0119",
        "Uruchom nawigacj\u0119",
    )

    /** Labels of the button that only replays a route the car is not standing at. */
    private val SIMULATION_LABELS = setOf("Preview", "Simulate", "Voorbeeld", "Simuleren")
}

/** How far up from a matched node to look for its clickable button container. */
private const val PARENT_HOPS = 6

// Measured on the place page of Maps 11.71; none of them exists on a directions preview.
private val PLACE_PAGE_VIEW_IDS = listOf(
    "place_page_view",
    "business_place_card",
    "place_page_tabs_container",
    "overflow_button",
    "mod_app_bar_button",
    "street_view_thumbnail",
)

// How the description of a place page's directions button starts: en, nl (two), de, fr, es, it,
// pt, ru, pl.
private val DIRECTIONS_TO_PREFIXES = listOf(
    "Directions to",
    "Route naar",
    "Routebeschrijving naar",
    "Route nach",
    "Itin\u00e9raire vers",
    "C\u00f3mo llegar a",
    "Indicazioni per",
    "Rotas para",
    "\u041a\u0430\u043a \u0434\u043e\u0431\u0440\u0430\u0442\u044c\u0441\u044f",
    "Trasa do",
)

/** True when [root] is a place page: by its view ids, or by a directions button in [start]'s row. */
private fun isPlacePage(root: AccessibilityNodeInfo, start: AccessibilityNodeInfo): Boolean {
    if (PLACE_PAGE_VIEW_IDS.any { GoogleMapsScreenReader.viewNodes(root, it).any(::isVisible) }) return true
    return DIRECTIONS_TO_PREFIXES.any { prefix ->
        runCatching { root.findAccessibilityNodeInfosByText(prefix) }.getOrNull().orEmpty().any { node ->
            val description = runCatching { node.contentDescription?.toString() }.getOrNull()
            description?.startsWith(prefix, ignoreCase = true) == true && isClickable(node) && sharesRow(node, start)
        }
    }
}

private fun sharesRow(first: AccessibilityNodeInfo, second: AccessibilityNodeInfo): Boolean = runCatching {
    val one = Rect().also(first::getBoundsInScreen)
    val other = Rect().also(second::getBoundsInScreen)
    one.top < other.bottom && other.top < one.bottom
}.getOrDefault(false)

/** The node to press for [candidate], visible and owned by the Google Maps [pkg]. */
private fun clickableTarget(candidate: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
    if (!isVisible(candidate)) return null
    val target = if (isClickable(candidate)) {
        candidate
    } else {
        coveringChild(candidate) ?: clickableAncestor(candidate) ?: return null
    }
    val owner = runCatching { target.packageName?.toString() }.getOrNull()
    return target.takeIf { isVisible(it) && (owner == null || owner == pkg) }
}

private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var parent = runCatching { node.parent }.getOrNull()
    var hops = 1
    while (parent != null && !isClickable(parent) && hops < PARENT_HOPS) {
        parent = runCatching { parent?.parent }.getOrNull()
        hops++
    }
    return parent?.takeIf(::isClickable)
}

/** A clickable child lying over the whole of [node], as Compose lays a button over its label. */
private fun coveringChild(node: AccessibilityNodeInfo): AccessibilityNodeInfo? = runCatching {
    val bounds = Rect().also(node::getBoundsInScreen)
    (0 until node.childCount).asSequence()
        .mapNotNull { node.getChild(it) }
        .firstOrNull { isClickable(it) && Rect().also(it::getBoundsInScreen).contains(bounds) }
}.getOrNull()

private fun isClickable(node: AccessibilityNodeInfo): Boolean =
    runCatching { node.isClickable }.getOrDefault(false)

private fun isVisible(node: AccessibilityNodeInfo): Boolean =
    runCatching { node.isVisibleToUser }.getOrDefault(false)
