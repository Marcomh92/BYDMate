@file:Suppress("TooManyFunctions")

package com.bydmate.app.ui.assistant

import android.content.Context
import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.ui.overlay.OverlayClamp
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayRect
import kotlin.math.roundToInt

/** Measured display the card window lays out against: pixel size and density. */
internal data class CardDisplayProfile(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
) {
    /** Display width in dp (`widthPx / density`). */
    val widthDp: Float get() = widthPx / density

    /** Display height in dp (`heightPx / density`). */
    val heightDp: Float get() = heightPx / density
}

/** Screen configuration a [CardDisplayProfile] depends on: usable dp size and density. */
internal data class DisplayProfileKey(val widthDp: Int, val heightDp: Int, val densityDpi: Int) {
    companion object {
        /** Key of [context]'s current screen configuration (the fields [CardDisplayProfile] depends on). */
        fun of(context: Context): DisplayProfileKey {
            val configuration = context.resources.configuration
            return DisplayProfileKey(
                widthDp = configuration.screenWidthDp,
                heightDp = configuration.screenHeightDp,
                densityDpi = configuration.densityDpi,
            )
        }
    }
}

/**
 * Single-entry cache of a [CardDisplayProfile] keyed by [DisplayProfileKey]. Reading the profile
 * asks the display service for a fresh `DisplayMetrics`; it only changes with the screen
 * configuration, so repeated readers (the strip polling `CardWindow.lastMetrics()`) share one
 * read per configuration. Thread-safe.
 */
internal class DisplayProfileCache {
    private var key: DisplayProfileKey? = null
    private var profile: CardDisplayProfile? = null

    /** Returns the profile for [key], calling [read] only when the cached key differs. */
    fun of(key: DisplayProfileKey, read: () -> CardDisplayProfile): CardDisplayProfile =
        synchronized(this) {
            val cached = profile
            if (cached != null && key == this.key) {
                cached
            } else {
                read().also { fresh ->
                    this.key = key
                    profile = fresh
                }
            }
        }
}

/** Title line budget of a display profile: two lines on a tall screen, one line below 1000 dp. */
internal enum class CardLayoutProfile(val titleMaxLines: Int) {
    /** Screens at least [ROOMY_MIN_HEIGHT_DP] dp tall: titles wrap to two lines. */
    ROOMY(2),

    /** Shorter screens: titles stay on one line so a card keeps its height margin. */
    COMPACT(1);

    companion object {
        /** Picks [ROOMY] when the display is at least [ROOMY_MIN_HEIGHT_DP] dp tall, else [COMPACT]. */
        fun of(profile: CardDisplayProfile): CardLayoutProfile =
            if (profile.heightDp >= ROOMY_MIN_HEIGHT_DP) ROOMY else COMPACT
    }
}

/**
 * Window rectangle of one shown card in pixels. [maxHeightPx] is the upper bound of the content,
 * beyond which the card body scrolls; [heightPx] is the height the card occupies, which [yPx] was
 * derived from and the drag clamp uses (equal to [maxHeightPx] while the content is unmeasured).
 * [position] is the side of the pill/dialog block the card was placed on, defaulting to
 * [AssistantCardPosition.BELOW] for layouts built without placement information.
 */
internal data class CardWindowLayout(
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val maxHeightPx: Int,
    val position: AssistantCardPosition = AssistantCardPosition.BELOW,
    val heightPx: Int = maxHeightPx,
)

/** Minimum card width in dp (Section 4.11). */
internal const val CARD_MIN_WIDTH_DP = 480f

/** Maximum card width in dp (Section 4.11). */
internal const val CARD_MAX_WIDTH_DP = 640f

private const val CARD_WIDTH_FRACTION = 0.40f
private const val CARD_MIN_AVAILABLE_DP = 120f

// Room a side needs before a taller card scrolls there instead of overlapping the pill/dialog:
// header, a few body lines and one button row.
private const val CARD_COMFORT_HEIGHT_DP = 320f
private const val ENTITY_INFO_MAX_HEIGHT_FRACTION = 0.90f
private const val LIST_CONFIRM_MAX_HEIGHT_FRACTION = 1.0f
private const val ROOMY_MIN_HEIGHT_DP = 1000f
private const val FALLBACK_DENSITY = 1f

// Placement margins and gap are shared with [OverlayClamp] so a zero-offset placement is never
// moved by the clamp; both read the same constants.
private val CARD_MARGIN_DP = OverlayClamp.MARGIN_DP.toFloat()
private val CARD_GAP_DP = OverlayClamp.GAP_DP.toFloat()

/**
 * True when this rectangle and [other] overlap on both axes; a rectangle without a pixel size
 * (width or height zero, e.g. an unmeasured overlay) never overlaps anything. Shared by the card
 * anchor check and the notification strip's live obstacle checks (Section 4.12).
 */
internal fun OverlayRect.overlaps(other: OverlayRect): Boolean {
    if (!(width > 0 && height > 0)) return false
    if (!(other.width > 0 && other.height > 0)) return false
    val horizontal = x < other.right && x + width > other.x
    val vertical = y < other.bottom && y + height > other.y
    return horizontal && vertical
}

/**
 * Inputs of one card placement: the published overlay [geometry], the measured display [profile],
 * the [kind] of card being shown, the user's [preferred] side relative to the pill/dialog and
 * [contentHeightPx], the natural (unscrolled) content height, or null before it was measured.
 */
internal data class CardPlacementRequest(
    val geometry: OverlayGeometry,
    val profile: CardDisplayProfile,
    val kind: VisibleCardKind,
    val preferred: AssistantCardPosition,
    val contentHeightPx: Int? = null,
)

/**
 * Result of [placeCardLayout]: the clamped window rectangle and the drag offset the clamp kept.
 * [offsetXPx]/[offsetYPx] are the requested offset when the card stayed inside the safe area, or
 * the offset of the clamped edge when the clamp absorbed drag slack.
 */
internal data class CardPlacement(
    val layout: CardWindowLayout,
    val offsetXPx: Float,
    val offsetYPx: Float,
)

private val FALLBACK_ORDER = listOf(
    AssistantCardPosition.BELOW,
    AssistantCardPosition.ABOVE,
    AssistantCardPosition.LEFT,
    AssistantCardPosition.RIGHT,
)

/**
 * Computes the card window rectangle below the anchor (Section 4.11) with [AssistantCardPosition.BELOW]
 * as the preferred side; see [computeAssistantCardLayout] for the placement rules.
 */
internal fun computeAssistantCardLayout(
    geometry: OverlayGeometry,
    profile: CardDisplayProfile,
    kind: VisibleCardKind,
): CardWindowLayout? = computeAssistantCardLayout(
    CardPlacementRequest(
        geometry = geometry,
        profile = profile,
        kind = kind,
        preferred = AssistantCardPosition.BELOW,
    ),
)

/**
 * Computes the window rectangle of a card at the preferred side of the pill/dialog block
 * (Section 4.11).
 *
 * The width is 40 % of the screen width clamped to [CARD_MIN_WIDTH_DP]..[CARD_MAX_WIDTH_DP] and
 * never wider than the screen minus the side margins; the height is capped at 90 % of the screen
 * height for entity/info cards and 100 % for lists and confirmations, and always by the safe
 * area. The card sits [CARD_GAP_DP] dp away from the anchor block inside [CARD_MARGIN_DP] dp
 * margins and the system-bar insets: below/above take the anchor's left edge and grow away from
 * it; left/right align with the anchor's top edge and slide up when the content needs the room.
 * A side is a candidate when at least [CARD_MIN_AVAILABLE_DP] dp remain there, its rectangle
 * stays inside the safe area and it overlaps neither the measured pill nor the dialog rectangle.
 *
 * The preferred position wins when the content (the cap, or [CARD_COMFORT_HEIGHT_DP] dp while
 * unmeasured) fits there; otherwise the candidate with the most room wins, ties broken in
 * [FALLBACK_ORDER] (BELOW, ABOVE, LEFT, RIGHT). When even that one has less than
 * [CARD_COMFORT_HEIGHT_DP] dp for a taller card, the card overlaps the anchor inside the safe
 * area instead of being squeezed. Returns null when there is no candidate, which tells the window
 * to dismiss the card. A legacy geometry without measured
 * [OverlayGeometry.pillRect]/[OverlayGeometry.dialogRect] only offers BELOW, because the top and
 * side edges of an unmeasured anchor are unknown.
 */
internal fun computeAssistantCardLayout(request: CardPlacementRequest): CardWindowLayout? {
    val frame = frameOf(request)
    if (!frame.fitsHorizontally) return null
    val preferred = frame.candidate(request.preferred)
    if (preferred != null && preferred.maxHeightPx >= frame.neededPx) return preferred
    val roomiest = FALLBACK_ORDER.mapNotNull { frame.candidate(it) }
        .maxByOrNull { it.maxHeightPx }
        ?: return null
    if (roomiest.maxHeightPx >= minOf(frame.neededPx, frame.comfortPx)) return roomiest
    return frame.overlapping(roomiest)
}

/** Height cap in pixels of a [kind] card on a screen [screenHeightPx] tall, before the safe area. */
internal fun cardHeightCapPx(screenHeightPx: Int, kind: VisibleCardKind): Int {
    val fraction = when (kind) {
        VisibleCardKind.ENTITY, VisibleCardKind.INFO, VisibleCardKind.MESSAGE -> ENTITY_INFO_MAX_HEIGHT_FRACTION
        VisibleCardKind.LIST, VisibleCardKind.CONFIRMATION -> LIST_CONFIRM_MAX_HEIGHT_FRACTION
    }
    return (screenHeightPx * fraction).roundToInt().coerceAtLeast(0)
}

/**
 * Applies the in-memory drag offset [offsetXPx]/[offsetYPx] to the geometry-derived [base] card
 * layout and clamps the result inside the safe screen area with [OverlayClamp.clampCardPosition].
 * A zero offset is clamped too, so every placement path shares the same bounds rule.
 *
 * The clamp geometry uses the effective screen size and density of [computeAssistantCardLayout]:
 * a legacy [anchor] without a published screen size is completed from [profile] (because
 * [OverlayClamp] leaves a geometry with an unknown display unclamped), and an invalid anchor
 * density falls back to the profile density.
 */
internal fun placeCardLayout(
    base: CardWindowLayout,
    anchor: OverlayGeometry,
    profile: CardDisplayProfile,
    offsetXPx: Float,
    offsetYPx: Float,
): CardPlacement {
    val clampGeometry = anchor.copy(
        screenWidthPx = anchor.screenWidthPx.takeIf { it > 0 } ?: profile.widthPx,
        screenHeightPx = anchor.screenHeightPx.takeIf { it > 0 } ?: profile.heightPx,
        density = layoutDensityOf(anchor, profile),
    )
    val requestedX = base.xPx + offsetXPx.roundToInt()
    val requestedY = base.yPx + offsetYPx.roundToInt()
    val clamped = OverlayClamp.clampCardPosition(
        x = requestedX,
        y = requestedY,
        widthPx = base.widthPx,
        heightPx = base.heightPx,
        geometry = clampGeometry,
    )
    return CardPlacement(
        layout = base.copy(xPx = clamped.x, yPx = clamped.y),
        offsetXPx = if (clamped.x == requestedX) offsetXPx else (clamped.x - base.xPx).toFloat(),
        offsetYPx = if (clamped.y == requestedY) offsetYPx else (clamped.y - base.yPx).toFloat(),
    )
}

private fun frameOf(request: CardPlacementRequest): CardFrame {
    val geometry = request.geometry
    val profile = request.profile
    val density = layoutDensityOf(geometry, profile)
    val screenWidthPx = geometry.screenWidthPx.takeIf { it > 0 } ?: profile.widthPx
    val screenHeightPx = geometry.screenHeightPx.takeIf { it > 0 } ?: profile.heightPx
    val marginPx = px(CARD_MARGIN_DP, density)
    val area = SafeAreaPx(
        left = marginPx,
        top = marginPx + geometry.insetTopPx.coerceAtLeast(0),
        right = screenWidthPx - marginPx,
        bottom = screenHeightPx - marginPx - geometry.insetBottomPx.coerceAtLeast(0),
    )
    val capPx = minOf(cardHeightCapPx(screenHeightPx, request.kind), area.bottom - area.top).coerceAtLeast(0)
    return CardFrame(
        geometry = geometry,
        size = CardSizePx(
            widthPx = cardWidthPx(screenWidthPx, density),
            heightCapPx = capPx,
            contentHeightPx = request.contentHeightPx?.coerceIn(0, capPx),
            comfortHeightPx = px(CARD_COMFORT_HEIGHT_DP, density),
        ),
        area = area,
        gapPx = px(CARD_GAP_DP, density),
        minAvailablePx = px(CARD_MIN_AVAILABLE_DP, density),
        anchor = anchorRectOf(geometry),
    )
}

private fun cardWidthPx(screenWidthPx: Int, density: Float): Int {
    val screenWidthDp = screenWidthPx / density
    val availableWidthDp = (screenWidthDp - 2 * CARD_MARGIN_DP).coerceAtLeast(1f)
    val widthDp = (screenWidthDp * CARD_WIDTH_FRACTION)
        .coerceIn(CARD_MIN_WIDTH_DP, CARD_MAX_WIDTH_DP)
        .coerceAtMost(availableWidthDp)
    return px(widthDp, density).coerceAtLeast(1)
}

/**
 * Density for the dp rules: a published geometry carries the display density together with its
 * measured screen width; a legacy geometry without [OverlayGeometry.screenWidthPx] falls back to
 * the measured [CardDisplayProfile.density]. An invalid value falls back to [FALLBACK_DENSITY].
 */
private fun layoutDensityOf(geometry: OverlayGeometry, profile: CardDisplayProfile): Float {
    val geometryDensity = geometry.density
    if (geometry.screenWidthPx > 0 && geometryDensity > 0f && geometryDensity.isFinite()) return geometryDensity
    val profileDensity = profile.density
    return if (profileDensity > 0f && profileDensity.isFinite()) profileDensity else FALLBACK_DENSITY
}

/** Union of the measured pill and dialog rectangles, or null when neither was measured. */
private fun anchorRectOf(geometry: OverlayGeometry): OverlayRect? {
    val pill = geometry.pillRect.takeIf { it.width > 0 && it.height > 0 }
    val dialog = geometry.dialogRect.takeIf { it.width > 0 && it.height > 0 }
    val rects = listOfNotNull(pill, dialog)
    if (rects.isEmpty()) return null
    val left = rects.minOf { it.x }
    val top = rects.minOf { it.y }
    val right = rects.maxOf { it.right }
    val bottom = rects.maxOf { it.bottom }
    return OverlayRect(left, top, right - left, bottom - top)
}

private fun px(dp: Float, density: Float): Int = (dp * density).roundToInt()

/**
 * Card width and height cap in pixels, derived from the screen size and card kind, plus the
 * measured content height (already within the cap) once known and the comfortable side height.
 */
private data class CardSizePx(
    val widthPx: Int,
    val heightCapPx: Int,
    val contentHeightPx: Int?,
    val comfortHeightPx: Int,
)

/** Safe screen rectangle in pixels: margins plus system-bar insets. */
private data class SafeAreaPx(val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * Derived pixel frame of one placement request; evaluates the candidate rectangle on each side
 * of the anchor and rejects candidates that do not fit.
 */
private class CardFrame(
    val geometry: OverlayGeometry,
    val size: CardSizePx,
    val area: SafeAreaPx,
    val gapPx: Int,
    val minAvailablePx: Int,
    val anchor: OverlayRect?,
) {
    val widthPx: Int get() = size.widthPx

    val comfortPx: Int get() = size.comfortHeightPx

    /** Height a side must offer to take the card without scrolling; a guess until measured. */
    val neededPx: Int get() = size.contentHeightPx ?: minOf(comfortPx, size.heightCapPx)

    /** True when the card width fits between the safe left and right edges. */
    val fitsHorizontally: Boolean get() = widthPx <= area.right - area.left

    private val maxX: Int get() = (area.right - widthPx).coerceAtLeast(area.left)

    /** Rectangle of the candidate on [position], or null when that side cannot hold the card. */
    fun candidate(position: AssistantCardPosition): CardWindowLayout? = when (position) {
        AssistantCardPosition.BELOW -> below()
        AssistantCardPosition.ABOVE -> above()
        AssistantCardPosition.LEFT -> anchor?.let { sideAt(it.x - gapPx - widthPx, it.y, position) }
        AssistantCardPosition.RIGHT -> anchor?.let { sideAt(it.right + gapPx, it.y, position) }
    }

    private fun below(): CardWindowLayout? {
        val anchorBottom = anchor?.bottom ?: maxOf(geometry.dialogBottomY, geometry.pillBottomY)
        val x = (anchor?.x ?: geometry.x).coerceIn(area.left, maxX)
        // An anchor ending above the safe area (the bare-screen fallback) still offers the space below it.
        val y = maxOf(anchorBottom + gapPx, area.top)
        val maxHeightPx = availableHeight(area.bottom - y) ?: return null
        return layoutAt(CardWindowLayout(x, y, widthPx, maxHeightPx, AssistantCardPosition.BELOW, heightIn(maxHeightPx)))
    }

    private fun above(): CardWindowLayout? {
        val anchorTop = anchor?.y ?: 0
        val maxHeightPx = availableHeight(anchorTop - gapPx - area.top) ?: return null
        val heightPx = heightIn(maxHeightPx)
        val y = anchorTop - gapPx - heightPx
        val x = (anchor?.x ?: geometry.x).coerceIn(area.left, maxX)
        return layoutAt(CardWindowLayout(x, y, widthPx, maxHeightPx, AssistantCardPosition.ABOVE, heightPx))
    }

    /**
     * [side] grown to the full cap and clamped into the safe area, covering part of the anchor:
     * used when no side has comfortable room. An ABOVE card keeps its bottom edge when it can.
     */
    fun overlapping(side: CardWindowLayout): CardWindowLayout {
        val heightPx = heightIn(size.heightCapPx)
        val wantedY = if (side.position == AssistantCardPosition.ABOVE) side.yPx + side.heightPx - heightPx else side.yPx
        return side.copy(yPx = clampedY(wantedY, heightPx), maxHeightPx = size.heightCapPx, heightPx = heightPx)
    }

    /** Side placements align with the anchor top and slide up as far as the card height needs. */
    private fun sideAt(x: Int, anchorTop: Int, position: AssistantCardPosition): CardWindowLayout? {
        val maxHeightPx = availableHeight(area.bottom - area.top) ?: return null
        val heightPx = heightIn(maxHeightPx)
        val y = clampedY(anchorTop, heightPx)
        return layoutAt(CardWindowLayout(x, y, widthPx, maxHeightPx, position, heightPx))
    }

    private fun clampedY(y: Int, heightPx: Int): Int = y.coerceIn(area.top, maxOf(area.top, area.bottom - heightPx))

    /** Height the card occupies under a [maxHeightPx] bound: its content, or the bound while unmeasured. */
    private fun heightIn(maxHeightPx: Int): Int = minOf(size.contentHeightPx ?: maxHeightPx, maxHeightPx)

    /** Upper height bound of a side with [availablePx] of room, or null when under [minAvailablePx]. */
    private fun availableHeight(availablePx: Int): Int? {
        if (availablePx < minAvailablePx) return null
        val heightPx = minOf(size.heightCapPx, availablePx)
        return heightPx.takeIf { it > 0 }
    }

    /** Checks the candidate rectangle against the safe horizontal and vertical bounds. */
    private fun layoutAt(layout: CardWindowLayout): CardWindowLayout? {
        if (!fitsHorizontally) return null
        if (layout.xPx < area.left || layout.xPx + widthPx > area.right) return null
        if (layout.yPx < area.top || layout.yPx + layout.heightPx > area.bottom) return null
        // Candidates sit a gap outside the anchor union, so measured rects cannot overlap one;
        // kept as a defensive invariant in case an anchor ever publishes rects outside its union.
        return layout.takeUnless { overlapsAnchor(it, geometry) }
    }
}

/** True when [layout] intersects a measured pill or dialog rectangle of [geometry]. */
private fun overlapsAnchor(layout: CardWindowLayout, geometry: OverlayGeometry): Boolean {
    val rect = OverlayRect(layout.xPx, layout.yPx, layout.widthPx, layout.heightPx)
    return geometry.pillRect.overlaps(rect) || geometry.dialogRect.overlaps(rect)
}
