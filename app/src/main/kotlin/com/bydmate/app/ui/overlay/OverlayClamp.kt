package com.bydmate.app.ui.overlay

import kotlin.math.roundToInt

/**
 * Pure, JVM-testable clamping of the floating assistant overlay windows inside the safe screen
 * area: [MARGIN_DP] from the left/right/bottom edges and below the top system inset.
 *
 * All inputs and results are absolute pixels; [OverlayGeometry.density] converts the dp constants.
 * A geometry without a usable screen size (width or height <= 0) is treated as "display unknown"
 * and the input position is returned unchanged, so a pre-layout geometry can never teleport the
 * overlay.
 */
internal object OverlayClamp {

    /** Minimum distance in dp between an overlay window and the safe screen edges. */
    const val MARGIN_DP = 16

    /** Gap in dp between a card window and the pill/dialog block. */
    const val GAP_DP = 8

    /** Offset in dp of the dialog window's top edge below the pill's top edge. */
    const val PILL_DIALOG_OFFSET_DP = 48

    private const val FALLBACK_DENSITY = 1f

    /**
     * Clamps the pill's top-left corner so the pill and the dialog stacked beneath it
     * ([PILL_DIALOG_OFFSET_DP] dp lower, sharing the pill's x) stay inside the safe bounds:
     * left/right/bottom [MARGIN_DP], top `max(MARGIN_DP, insetTopPx + MARGIN_DP)` and above
     * [OverlayGeometry.insetBottomPx].
     *
     * The horizontal extent is `max(pillWidthPx, dialogWidthPx)` and the vertical extent is
     * `max(pillHeightPx, dialogOffset + dialogHeightPx)`. When the block is larger than the safe
     * area the top/left bound wins, keeping the pill itself visible.
     */
    @Suppress("LongParameterList") // one coordinate/size per overlay window edge
    fun clampPillPosition(
        x: Int,
        y: Int,
        pillWidthPx: Int,
        pillHeightPx: Int,
        dialogWidthPx: Int,
        dialogHeightPx: Int,
        geometry: OverlayGeometry,
    ): OverlayPosition {
        if (geometry.screenWidthPx <= 0 || geometry.screenHeightPx <= 0) return OverlayPosition(x, y)
        val density = safeDensity(geometry.density)
        val marginPx = (MARGIN_DP * density).roundToInt()
        val bounds = safeBounds(geometry, marginPx)
        val blockWidth = maxOf(pillWidthPx.coerceAtLeast(0), dialogWidthPx.coerceAtLeast(0))
        val dialogOffsetPx = (PILL_DIALOG_OFFSET_DP * density).roundToInt()
        val blockHeight = maxOf(
            pillHeightPx.coerceAtLeast(0),
            dialogOffsetPx + dialogHeightPx.coerceAtLeast(0),
        )
        val maxX = maxOf(bounds.left, bounds.right - blockWidth)
        val maxY = maxOf(bounds.top, bounds.bottom - blockHeight)
        return OverlayPosition(
            x = x.coerceIn(bounds.left, maxX),
            y = y.coerceIn(bounds.top, maxY),
        )
    }

    /**
     * Clamps a card window rectangle's top-left corner inside the same safe bounds as
     * [clampPillPosition]: [MARGIN_DP] from the left/right/bottom edges, below the top inset and
     * above the bottom inset. A card larger than the safe area keeps its top-left bound.
     */
    fun clampCardPosition(
        x: Int,
        y: Int,
        widthPx: Int,
        heightPx: Int,
        geometry: OverlayGeometry,
    ): OverlayPosition {
        if (geometry.screenWidthPx <= 0 || geometry.screenHeightPx <= 0) return OverlayPosition(x, y)
        val density = safeDensity(geometry.density)
        val marginPx = (MARGIN_DP * density).roundToInt()
        val bounds = safeBounds(geometry, marginPx)
        val maxX = maxOf(bounds.left, bounds.right - widthPx.coerceAtLeast(0))
        val maxY = maxOf(bounds.top, bounds.bottom - heightPx.coerceAtLeast(0))
        return OverlayPosition(
            x = x.coerceIn(bounds.left, maxX),
            y = y.coerceIn(bounds.top, maxY),
        )
    }

    private data class SafeBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    private fun safeBounds(geometry: OverlayGeometry, marginPx: Int): SafeBounds {
        val insetTopPx = geometry.insetTopPx.coerceAtLeast(0)
        val insetBottomPx = geometry.insetBottomPx.coerceAtLeast(0)
        return SafeBounds(
            left = marginPx,
            top = marginPx + insetTopPx,
            right = geometry.screenWidthPx - marginPx,
            bottom = geometry.screenHeightPx - insetBottomPx - marginPx,
        )
    }

    private fun safeDensity(density: Float): Float =
        if (density > 0f && density.isFinite()) density else FALLBACK_DENSITY
}
