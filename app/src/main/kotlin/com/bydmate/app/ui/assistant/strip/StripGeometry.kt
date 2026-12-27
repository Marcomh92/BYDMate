package com.bydmate.app.ui.assistant.strip

import com.bydmate.app.ui.assistant.CardDisplayProfile
import com.bydmate.app.ui.assistant.overlaps
import com.bydmate.app.ui.overlay.OverlayClamp
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayPosition
import com.bydmate.app.ui.overlay.OverlayRect
import kotlin.math.roundToInt

/** Maximum notification strip width in dp (Section 4.12). */
internal const val STRIP_MAX_WIDTH_DP = 640f

/** Maximum width of a strip with the mute control, which would otherwise leave the sender too little. */
internal const val STRIP_MUTE_MAX_WIDTH_DP = 800f

/**
 * Height of the strip's header row in dp: 88 dp, the 76 dp touch targets plus 6 dp padding above
 * and below (Section 4.12). Message text and the mute panel add to it.
 */
internal const val STRIP_HEIGHT_DP = 88f

private const val FALLBACK_DENSITY = 1f

// Extreme anchors handed to OverlayClamp so its own clamp returns the safe-area edges; the
// strip never uses these values as real positions (the clamp bounds them first).
private const val FAR_MIN = Int.MIN_VALUE / 2
private const val FAR_MAX = Int.MAX_VALUE / 2

/** Pixel size of the notification strip window for one display profile. */
internal data class StripSizePx(val widthPx: Int, val heightPx: Int)

/**
 * Size of the notification strip window (Section 4.12): at most [maxWidthDp] dp wide, never wider
 * than the safe area inside the side margins, and at least 1 px. The height is the bare header
 * row's ([STRIP_HEIGHT_DP] dp), which stands in until the window measured its content.
 */
internal fun computeStripSize(
    geometry: OverlayGeometry,
    profile: CardDisplayProfile,
    maxWidthDp: Float = STRIP_MAX_WIDTH_DP,
): StripSizePx {
    val constrained = clampGeometryOf(geometry, profile)
    val density = constrained.density
    val bounds = stripBoundsOf(constrained)
    val availableWidthPx = (bounds.right - bounds.left).coerceAtLeast(1)
    return StripSizePx(
        widthPx = minOf(stripPx(maxWidthDp, density), availableWidthPx).coerceAtLeast(1),
        heightPx = stripPx(STRIP_HEIGHT_DP, density).coerceAtLeast(1),
    )
}

/** Slot the notification strip took (Section 4.12): fallback order top center, bottom center, then the corners. */
internal enum class StripSlot { TOP_CENTER, BOTTOM_CENTER, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

/** Placed notification strip rectangle in pixels and the [slot] it took. */
internal data class StripPlacement(
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val heightPx: Int,
    val slot: StripSlot,
)

/**
 * Inputs of one strip placement: the live overlay [geometry] (measured pill and dialog rectangles
 * plus the screen bounds), the measured display [profile], the [size] of the strip window, the
 * live card window rectangle ([cardRect], null when no card is visible) and the slot to stay in
 * while it is clear ([preferredSlot]), so an open mute panel does not move under the finger.
 */
internal data class StripPlacementRequest(
    val geometry: OverlayGeometry,
    val profile: CardDisplayProfile,
    val size: StripSizePx,
    val cardRect: OverlayRect? = null,
    val preferredSlot: StripSlot? = null,
)

/**
 * Places the strip where it overlaps neither the measured pill/dialog rectangles of the live
 * geometry nor [StripPlacementRequest.cardRect] (Section 4.12). Slots are tried in order, after
 * [StripPlacementRequest.preferredSlot] when one is given:
 * [StripSlot.TOP_CENTER], [StripSlot.BOTTOM_CENTER] when top center is blocked, then the free top
 * corner ([StripSlot.TOP_LEFT], [StripSlot.TOP_RIGHT]), then the bottom corners; when every slot
 * is blocked the strip falls back to the first slot tried (top center without a preference) so it
 * stays visible.
 *
 * Every candidate position comes from [OverlayClamp.clampCardPosition] itself, so the overlap
 * test and the safe-area margin/inset clamp share one computation (no duplicated bounds math).
 * A geometry without a usable screen size yields the unclamped origin, like the clamp.
 *
 * The result is computed from live rectangles only, so a dragged pill, a card on any of the four
 * sides or a moved card is avoided on the next pass, independent of the pill/dialog overlap of
 * BUG-040 (both rectangles are obstacles in their own right).
 */
internal fun computeStripPlacement(request: StripPlacementRequest): StripPlacement {
    val geometry = clampGeometryOf(request.geometry, request.profile)
    if (geometry.screenWidthPx <= 0 || geometry.screenHeightPx <= 0) {
        return StripPlacement(0, 0, request.size.widthPx, request.size.heightPx, StripSlot.TOP_CENTER)
    }
    val bounds = stripBoundsOf(geometry)
    val availableWidthPx = (bounds.right - bounds.left).coerceAtLeast(1)
    val widthPx = request.size.widthPx.coerceIn(1, availableWidthPx)
    val heightPx = request.size.heightPx
    val centerX = (bounds.left + bounds.right - widthPx) / 2
    val obstacles = obstacleRects(request)
    val anchors = listOf(
        StripSlot.TOP_CENTER to OverlayPosition(centerX, FAR_MIN),
        StripSlot.BOTTOM_CENTER to OverlayPosition(centerX, FAR_MAX),
        StripSlot.TOP_LEFT to OverlayPosition(FAR_MIN, FAR_MIN),
        StripSlot.TOP_RIGHT to OverlayPosition(FAR_MAX, FAR_MIN),
        StripSlot.BOTTOM_LEFT to OverlayPosition(FAR_MIN, FAR_MAX),
        StripSlot.BOTTOM_RIGHT to OverlayPosition(FAR_MAX, FAR_MAX),
    )
    val preferredFirst = anchors.sortedByDescending { (slot, _) -> slot == request.preferredSlot }
    val candidates = preferredFirst.map { (slot, anchor) ->
        slot to OverlayClamp.clampCardPosition(anchor.x, anchor.y, widthPx, heightPx, geometry)
    }
    val chosen = candidates.firstOrNull { (_, position) -> isClear(position, widthPx, heightPx, obstacles) }
        ?: candidates.first()
    return StripPlacement(chosen.second.x, chosen.second.y, widthPx, heightPx, chosen.first)
}

/** Safe-area bounds of an overlay window as [OverlayClamp] sees them. */
private data class StripBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * Reads the safe-area bounds from [OverlayClamp] with zero-size probes at extreme anchors, so
 * the strip's candidate positions follow the clamp's margin and inset rules without repeating
 * them here.
 */
private fun stripBoundsOf(geometry: OverlayGeometry): StripBounds {
    val left = OverlayClamp.clampCardPosition(FAR_MIN, 0, 0, 0, geometry).x
    val right = OverlayClamp.clampCardPosition(FAR_MAX, 0, 0, 0, geometry).x
    val top = OverlayClamp.clampCardPosition(0, FAR_MIN, 0, 0, geometry).y
    val bottom = OverlayClamp.clampCardPosition(0, FAR_MAX, 0, 0, geometry).y
    return StripBounds(left, top, right, bottom)
}

/** True when a strip at [position] with the given size overlaps none of [obstacles]. */
private fun isClear(position: OverlayPosition, widthPx: Int, heightPx: Int, obstacles: List<OverlayRect>): Boolean {
    val rect = OverlayRect(position.x, position.y, widthPx, heightPx)
    return obstacles.none { obstacle -> obstacle.overlaps(rect) }
}

/** Measured rectangles the strip must not overlap: the pill, the dialog and the live card window. */
private fun obstacleRects(request: StripPlacementRequest): List<OverlayRect> = buildList {
    val geometry = request.geometry
    if (geometry.pillRect.width > 0 && geometry.pillRect.height > 0) add(geometry.pillRect)
    if (geometry.dialogRect.width > 0 && geometry.dialogRect.height > 0) add(geometry.dialogRect)
    val card = request.cardRect
    if (card != null && card.width > 0 && card.height > 0) add(card)
}

/**
 * Density for the dp rules: a published geometry carries the display density together with its
 * measured screen width; a legacy geometry without [OverlayGeometry.screenWidthPx] falls back to
 * the measured profile density, then to [FALLBACK_DENSITY].
 */
private fun stripDensityOf(geometry: OverlayGeometry, profile: CardDisplayProfile): Float {
    val geometryDensity = geometry.density
    if (geometry.screenWidthPx > 0 && geometryDensity > 0f && geometryDensity.isFinite()) return geometryDensity
    val profileDensity = profile.density
    return if (profileDensity > 0f && profileDensity.isFinite()) profileDensity else FALLBACK_DENSITY
}

private fun stripPx(dp: Float, density: Float): Int = (dp * density).roundToInt()

/** Completes a legacy geometry without a screen size from [profile], like the card placement's clamp geometry. */
private fun clampGeometryOf(geometry: OverlayGeometry, profile: CardDisplayProfile): OverlayGeometry =
    geometry.copy(
        screenWidthPx = geometry.screenWidthPx.takeIf { it > 0 } ?: profile.widthPx,
        screenHeightPx = geometry.screenHeightPx.takeIf { it > 0 } ?: profile.heightPx,
        density = stripDensityOf(geometry, profile),
    )
