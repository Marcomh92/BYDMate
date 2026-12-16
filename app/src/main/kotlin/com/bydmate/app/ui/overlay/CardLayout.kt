package com.bydmate.app.ui.overlay

/** Pixel layout chosen for the card window from the current assistant overlay geometry. */
internal data class CardLayout(
    val x: Int,
    val y: Int,
    val width: Int,
    val maxHeightPx: Int,
)

/** Maximum card width in dp, shared between the window layout and the content width cap. */
internal const val CARD_MAX_WIDTH_DP = 480

private const val CARD_GAP_DP = 8
private const val CARD_SIDE_MARGIN_DP = 8
private const val CARD_BOTTOM_MARGIN_DP = 16
private const val CARD_MIN_AVAILABLE_DP = 120
private const val CARD_MIN_WIDTH_DP = 240
private const val CARD_MAX_HEIGHT_FRACTION = 0.35f

/**
 * Computes the card window layout below the assistant dialog, or null when the remaining vertical
 * space is below the minimum. Pure function so the geometry contract is JVM-testable.
 */
internal fun computeCardLayout(
    geometry: OverlayGeometry,
    screenWidthPx: Int,
    density: Float,
): CardLayout? {
    val gap = (CARD_GAP_DP * density).toInt()
    val bottomMargin = (CARD_BOTTOM_MARGIN_DP * density).toInt()
    val sideMargin = (CARD_SIDE_MARGIN_DP * density).toInt()
    val y = maxOf(geometry.dialogBottomY, geometry.pillBottomY) + gap
    val available = geometry.screenHeightPx - y - bottomMargin
    if (available < (CARD_MIN_AVAILABLE_DP * density).toInt()) return null
    val minWidth = (CARD_MIN_WIDTH_DP * density).toInt()
        .coerceAtMost((screenWidthPx - 2 * sideMargin).coerceAtLeast(1))
    val maxWidth = (CARD_MAX_WIDTH_DP * density).toInt()
    var x = geometry.x.coerceAtLeast(0)
    val width = minOf(maxWidth, (screenWidthPx - x - sideMargin).coerceAtLeast(1))
        .coerceAtLeast(minWidth)
    if (x + width + sideMargin > screenWidthPx) {
        x = (screenWidthPx - width - sideMargin).coerceAtLeast(0)
    }
    val maxHeight = minOf(available, (geometry.screenHeightPx * CARD_MAX_HEIGHT_FRACTION).toInt())
        .coerceAtLeast(1)
    return CardLayout(x = x, y = y, width = width, maxHeightPx = maxHeight)
}
