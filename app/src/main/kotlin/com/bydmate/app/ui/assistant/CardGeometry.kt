package com.bydmate.app.ui.assistant

import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.ui.overlay.OverlayGeometry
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

/** Window rectangle of one shown card in pixels; the height is the upper bound of the content. */
internal data class CardWindowLayout(
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val maxHeightPx: Int,
)

/** Minimum card width in dp (Section 4.11). */
internal const val CARD_MIN_WIDTH_DP = 480f

/** Maximum card width in dp (Section 4.11). */
internal const val CARD_MAX_WIDTH_DP = 640f

private const val CARD_WIDTH_FRACTION = 0.40f
private const val CARD_SIDE_MARGIN_DP = 16
private const val CARD_BOTTOM_MARGIN_DP = 16
private const val CARD_GAP_DP = 8
private const val CARD_MIN_AVAILABLE_DP = 120
private const val ENTITY_INFO_MAX_HEIGHT_FRACTION = 0.45f
private const val LIST_CONFIRM_MAX_HEIGHT_FRACTION = 0.60f
private const val ROOMY_MIN_HEIGHT_DP = 1000f

/**
 * Computes the window rectangle of a card shown below the assistant pill/dialog (Section 4.11).
 *
 * The width is 40 % of the display clamped to [CARD_MIN_WIDTH_DP]..[CARD_MAX_WIDTH_DP]; the card
 * shares the pill's left edge ([OverlayGeometry.x]) kept inside 16 dp side margins, sits 8 dp below
 * the lower of the dialog and pill, and is capped at 45 % of the display height for entity/info
 * cards and 60 % for lists and confirmations. Returns null when less than 120 dp remain below the
 * anchor, which tells the window to dismiss.
 */
internal fun computeAssistantCardLayout(
    geometry: OverlayGeometry,
    profile: CardDisplayProfile,
    kind: VisibleCardKind,
): CardWindowLayout? {
    val density = profile.density
    val sideMarginPx = (CARD_SIDE_MARGIN_DP * density).roundToInt()
    val widthDp = (profile.widthDp * CARD_WIDTH_FRACTION)
        .coerceIn(CARD_MIN_WIDTH_DP, CARD_MAX_WIDTH_DP)
        .coerceAtMost((profile.widthDp - 2 * CARD_SIDE_MARGIN_DP).coerceAtLeast(CARD_MIN_WIDTH_DP))
    val widthPx = (widthDp * density).roundToInt()
    val maxX = (profile.widthPx - widthPx - sideMarginPx).coerceAtLeast(sideMarginPx)
    val xPx = geometry.x.coerceIn(sideMarginPx, maxX)
    val yPx = maxOf(geometry.dialogBottomY, geometry.pillBottomY) + (CARD_GAP_DP * density).roundToInt()
    val availablePx = geometry.screenHeightPx - yPx - (CARD_BOTTOM_MARGIN_DP * density).roundToInt()
    if (availablePx < (CARD_MIN_AVAILABLE_DP * density).roundToInt()) return null
    val fraction = when (kind) {
        VisibleCardKind.ENTITY, VisibleCardKind.INFO -> ENTITY_INFO_MAX_HEIGHT_FRACTION
        VisibleCardKind.LIST, VisibleCardKind.CONFIRMATION -> LIST_CONFIRM_MAX_HEIGHT_FRACTION
    }
    val capPx = (profile.heightPx * fraction).roundToInt()
    return CardWindowLayout(
        xPx = xPx,
        yPx = yPx,
        widthPx = widthPx,
        maxHeightPx = minOf(capPx, availablePx),
    )
}
