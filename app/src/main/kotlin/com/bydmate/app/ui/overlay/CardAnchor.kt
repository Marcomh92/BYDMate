@file:Suppress("MatchingDeclarationName") // OverlayGeometry paired with the ListeningOverlay anchor seam

package com.bydmate.app.ui.overlay

/**
 * Current screen geometry of the assistant pill/dialog in absolute pixels, published by
 * [ListeningOverlay] so the card window can sit directly beneath the dialog.
 *
 * [x] is the shared left edge, [pillBottomY] the pill's bottom edge, [dialogBottomY] the bottom of
 * the dialog window (equal to the dialog's top when its content is empty), and [screenHeightPx]
 * bounds how tall the card may grow.
 */
internal data class OverlayGeometry(
    val x: Int,
    val pillBottomY: Int,
    val dialogBottomY: Int,
    val screenHeightPx: Int,
)
