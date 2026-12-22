@file:Suppress("MatchingDeclarationName") // OverlayGeometry paired with the ListeningOverlay anchor seam

package com.bydmate.app.ui.overlay

/**
 * Rectangle of one overlay window in absolute pixels; [right] and [bottom] are the exclusive
 * edges (`x + width`, `y + height`).
 */
internal data class OverlayRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    val right: Int get() = x + width
    val bottom: Int get() = y + height
}

/** Absolute-pixel position of an overlay window's top-left corner. */
internal data class OverlayPosition(val x: Int, val y: Int)

/**
 * Current screen geometry of the assistant pill/dialog in absolute pixels, published by
 * [ListeningOverlay] so the card window can sit directly beneath the dialog.
 *
 * [x] is the shared left edge, [pillBottomY] the pill's bottom edge, [dialogBottomY] the bottom of
 * the dialog window (equal to the dialog's top when its content is empty), and [screenHeightPx]
 * bounds how tall the card may grow. The appended fields carry the full display size, the display
 * density, the measured pill/dialog rectangles and the system-bar insets so the overlay and card
 * windows can clamp themselves inside the safe screen area; they default to zero/1f so anchor-only
 * construction stays source-compatible.
 */
internal data class OverlayGeometry(
    val x: Int,
    val pillBottomY: Int,
    val dialogBottomY: Int,
    val screenHeightPx: Int,
    val screenWidthPx: Int = 0,
    val density: Float = 1f,
    val pillRect: OverlayRect = OverlayRect(0, 0, 0, 0),
    val dialogRect: OverlayRect = OverlayRect(0, 0, 0, 0),
    val insetTopPx: Int = 0,
    val insetBottomPx: Int = 0,
)
