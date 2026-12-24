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
 * Window rectangle of one shown card in pixels; the height is the upper bound of the content.
 * [position] is the side of the pill/dialog block the card was placed on, defaulting to
 * [AssistantCardPosition.BELOW] for layouts built without placement information.
 */
internal data class CardWindowLayout(
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val maxHeightPx: Int,
    val position: AssistantCardPosition = AssistantCardPosition.BELOW,
)

/** Minimum card width in dp (Section 4.11). */
internal const val CARD_MIN_WIDTH_DP = 480f

/** Maximum card width in dp (Section 4.11). */
internal const val CARD_MAX_WIDTH_DP = 640f

private const val CARD_WIDTH_FRACTION = 0.40f
private const val CARD_MIN_AVAILABLE_DP = 120f
private const val ENTITY_INFO_MAX_HEIGHT_FRACTION = 0.45f
private const val LIST_CONFIRM_MAX_HEIGHT_FRACTION = 0.60f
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
 * the [kind] of card being shown and the user's [preferred] side relative to the pill/dialog.
 */
internal data class CardPlacementRequest(
    val geometry: OverlayGeometry,
    val profile: CardDisplayProfile,
    val kind: VisibleCardKind,
    val preferred: AssistantCardPosition,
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
 * never wider than the screen minus the side margins; the height is capped at 45 % of the screen
 * height for entity/info cards and 60 % for lists and confirmations. The card sits [CARD_GAP_DP]
 * dp away from the anchor block inside [CARD_MARGIN_DP] dp margins and the system-bar insets:
 * below/above take the anchor's left edge, left/right align with the anchor's top edge. A
 * candidate fits when at least [CARD_MIN_AVAILABLE_DP] dp remain on its growth axis, its rectangle
 * stays inside the safe area and it overlaps neither the measured pill nor the dialog rectangle.
 *
 * The preferred position wins when it fits; otherwise the feasible candidate with the largest
 * free area wins, ties broken in [FALLBACK_ORDER] (BELOW, ABOVE, LEFT, RIGHT). Returns null when no
 * candidate fits, which tells the window to dismiss the card. A legacy geometry without measured
 * [OverlayGeometry.pillRect]/[OverlayGeometry.dialogRect] only offers BELOW, because the top and
 * side edges of an unmeasured anchor are unknown.
 */
internal fun computeAssistantCardLayout(request: CardPlacementRequest): CardWindowLayout? {
    val frame = frameOf(request)
    if (!frame.fitsHorizontally) return null
    frame.candidate(request.preferred)?.let { return it }
    var best: CardWindowLayout? = null
    var bestArea = -1L
    for (position in FALLBACK_ORDER) {
        val candidate = frame.candidate(position) ?: continue
        val area = candidate.widthPx.toLong() * candidate.maxHeightPx
        if (area > bestArea) {
            best = candidate
            bestArea = area
        }
    }
    return best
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
        heightPx = base.maxHeightPx,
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
    return CardFrame(
        geometry = geometry,
        size = cardSizeOf(screenWidthPx, screenHeightPx, request.kind, density),
        area = area,
        gapPx = px(CARD_GAP_DP, density),
        minAvailablePx = px(CARD_MIN_AVAILABLE_DP, density),
        anchor = anchorRectOf(geometry),
    )
}

private fun cardSizeOf(
    screenWidthPx: Int,
    screenHeightPx: Int,
    kind: VisibleCardKind,
    density: Float,
): CardSizePx {
    val screenWidthDp = screenWidthPx / density
    val availableWidthDp = (screenWidthDp - 2 * CARD_MARGIN_DP).coerceAtLeast(1f)
    val widthDp = (screenWidthDp * CARD_WIDTH_FRACTION)
        .coerceIn(CARD_MIN_WIDTH_DP, CARD_MAX_WIDTH_DP)
        .coerceAtMost(availableWidthDp)
    val fraction = when (kind) {
        VisibleCardKind.ENTITY, VisibleCardKind.INFO -> ENTITY_INFO_MAX_HEIGHT_FRACTION
        VisibleCardKind.LIST, VisibleCardKind.CONFIRMATION -> LIST_CONFIRM_MAX_HEIGHT_FRACTION
    }
    return CardSizePx(
        widthPx = px(widthDp, density).coerceAtLeast(1),
        heightCapPx = (screenHeightPx * fraction).roundToInt().coerceAtLeast(0),
    )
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

/** Card width and height cap in pixels, derived from the screen size and card kind. */
private data class CardSizePx(val widthPx: Int, val heightCapPx: Int)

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

    /** True when the card width fits between the safe left and right edges. */
    val fitsHorizontally: Boolean get() = widthPx <= area.right - area.left

    private val maxX: Int get() = (area.right - widthPx).coerceAtLeast(area.left)

    /** Rectangle of the candidate on [position], or null when that side cannot hold the card. */
    fun candidate(position: AssistantCardPosition): CardWindowLayout? = when (position) {
        AssistantCardPosition.BELOW -> below()
        AssistantCardPosition.ABOVE -> above()
        AssistantCardPosition.LEFT -> leftSide()
        AssistantCardPosition.RIGHT -> rightSide()
    }

    private fun below(): CardWindowLayout? {
        val anchorBottom = anchor?.bottom ?: maxOf(geometry.dialogBottomY, geometry.pillBottomY)
        val x = (anchor?.x ?: geometry.x).coerceIn(area.left, maxX)
        val y = anchorBottom + gapPx
        val heightPx = availableHeight(area.bottom - y) ?: return null
        return layoutAt(x, y, heightPx, AssistantCardPosition.BELOW)
    }

    private fun above(): CardWindowLayout? {
        val anchorTop = anchor?.y ?: 0
        val heightPx = availableHeight(anchorTop - gapPx - area.top) ?: return null
        val y = anchorTop - gapPx - heightPx
        val x = (anchor?.x ?: geometry.x).coerceIn(area.left, maxX)
        return layoutAt(x, y, heightPx, AssistantCardPosition.ABOVE)
    }

    private fun leftSide(): CardWindowLayout? {
        val rect = anchor ?: return null
        return sideAt(rect.x - gapPx - widthPx, rect.y, AssistantCardPosition.LEFT)
    }

    private fun rightSide(): CardWindowLayout? {
        val rect = anchor ?: return null
        return sideAt(rect.right + gapPx, rect.y, AssistantCardPosition.RIGHT)
    }

    /**
     * Side placements align with the anchor top, clamped into the safe vertical range so at
     * least [minAvailablePx] remain above the bottom margin when the screen has that much room.
     */
    private fun sideAt(x: Int, anchorTop: Int, position: AssistantCardPosition): CardWindowLayout? {
        val maxY = maxOf(area.top, area.bottom - minAvailablePx)
        val y = anchorTop.coerceIn(area.top, maxY)
        val heightPx = availableHeight(area.bottom - y) ?: return null
        return layoutAt(x, y, heightPx, position)
    }

    /** Height of a candidate growing into [availablePx], or null when under [minAvailablePx]. */
    private fun availableHeight(availablePx: Int): Int? {
        if (availablePx < minAvailablePx) return null
        val heightPx = minOf(size.heightCapPx, availablePx)
        return heightPx.takeIf { it > 0 }
    }

    /** Checks the candidate rectangle against the safe horizontal and vertical bounds. */
    private fun layoutAt(x: Int, y: Int, heightPx: Int, position: AssistantCardPosition): CardWindowLayout? {
        if (!fitsHorizontally || heightPx <= 0) return null
        if (x < area.left || x + widthPx > area.right) return null
        if (y < area.top || y + heightPx > area.bottom) return null
        val layout = CardWindowLayout(
            xPx = x,
            yPx = y,
            widthPx = widthPx,
            maxHeightPx = heightPx,
            position = position,
        )
        // Candidates sit a gap outside the anchor union, so measured rects cannot overlap one;
        // kept as a defensive invariant in case an anchor ever publishes rects outside its union.
        return layout.takeUnless { overlapsAnchor(it, geometry) }
    }
}

/** True when [layout] intersects a measured pill or dialog rectangle of [geometry]. */
private fun overlapsAnchor(layout: CardWindowLayout, geometry: OverlayGeometry): Boolean {
    val rect = OverlayRect(layout.xPx, layout.yPx, layout.widthPx, layout.maxHeightPx)
    return geometry.pillRect.overlaps(rect) || geometry.dialogRect.overlaps(rect)
}
