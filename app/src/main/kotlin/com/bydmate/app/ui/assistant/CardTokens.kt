package com.bydmate.app.ui.assistant

import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.assistant.cards.MetricTone
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.WithAppFontScale
import com.bydmate.app.ui.theme.tabularNumbers

/**
 * Type roles of the assistant v3 cards (Section 4.11): primary 28 sp, secondary 22 sp, metric 36 sp,
 * buttons 22 sp, ordinal 24 sp — nothing below 20 sp. Sizes are sp so the overlay theme's font
 * scale and the Large card size multiply them; line heights are sp for the same reason.
 */
internal object CardType {
    /** Card title, list question, info title, confirmation title. */
    val Title = TextStyle(fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp)

    /** Entity primary line, confirmation target line, list row main line, info row value. */
    val Primary = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 34.sp)

    /** Entity secondary lines, metric label, info row label, info button labels, secondary ink. */
    val Secondary = TextStyle(fontWeight = FontWeight.Normal, fontSize = 22.sp, lineHeight = 28.sp)

    /** Metric unit, on the value's baseline in secondary ink. */
    val Unit = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp)

    /** Metric value: bold, tabular digits so live values do not jitter. */
    val Metric = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 36.sp,
        lineHeight = 42.sp,
    ).tabularNumbers()

    /** Every button label. */
    val Button = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp)

    /** The 1-based ordinal inside a list row's 48 dp badge. */
    val Ordinal = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 28.sp,
    ).tabularNumbers()
}

/**
 * Sizes and spacing of the assistant v3 cards in dp. Spacing stays on the closed 4/8/12/16/20/24
 * scale; control sizes never scale with the font, so touch targets stay at least 76 dp. The card
 * image slot keeps fixed dp heights and icon size regardless of the card text scale.
 */
internal object CardDimens {
    val CardRadius = 16.dp
    val ControlRadius = 12.dp
    val CardPaddingHorizontal = 20.dp
    val CardPaddingTop = 12.dp
    val CardPaddingBottom = 14.dp
    val HeaderEndPadding = 8.dp
    val TitleTopPadding = 8.dp
    val TitleBodyGap = 4.dp
    val SectionGap = 12.dp
    val LineGap = 2.dp
    val RowGap = 8.dp
    val TileGap = 12.dp
    val ButtonGap = 24.dp
    val RowContentGap = 12.dp
    val RailGap = 8.dp
    val UnitGap = 4.dp
    val MinTargetHeight = 76.dp
    val MinButtonWidth = 76.dp
    val BadgeSize = 48.dp
    val RailWidth = 4.dp
    val RailRadius = 2.dp
    val TileMinHeight = 96.dp
    val ImageSlotHeight = 200.dp
    val ImageSlotCompactHeight = 120.dp
    val ImageSlotIconSize = 32.dp
    val ScrollFadeHeight = 32.dp
    val TilePadding = 12.dp
    val ButtonPaddingHorizontal = 12.dp
    val ButtonPaddingVertical = 10.dp
    val ControlPaddingHorizontal = 12.dp
    val RowPaddingVertical = 4.dp
    val PanelPaddingHorizontal = 12.dp
    val PanelPaddingVertical = 8.dp
    val BorderWidth = 1.dp
    val FocusStroke = 3.dp
}

/** Colours of one metric tone: the tile fill, its 4 dp start rail and an optional 1 dp outline. */
@Immutable
internal data class CardToneStyle(val background: Color, val rail: Color, val border: Color?)

/**
 * Maps a metric [tone] to its tile colours. Good, warn and bad tiles use the tinted surface and
 * the tone rail (tone colours are never used as text); neutral uses the raised surface with a
 * 1 dp border. Secondary ink stays `textSecondary`; `textMuted` is never used on a card.
 */
internal fun cardToneStyle(tone: MetricTone, colors: BydColors): CardToneStyle = when (tone) {
    MetricTone.GOOD -> CardToneStyle(colors.accentGreenBg, colors.accentGreen, null)
    MetricTone.WARN -> CardToneStyle(colors.socYellowBg, colors.socYellow, null)
    MetricTone.BAD -> CardToneStyle(colors.socRedBg, colors.socRed, null)
    MetricTone.NEUTRAL -> CardToneStyle(colors.cardSurfaceElevated, colors.textSecondary, colors.cardBorder)
}

/** Draws a [width] outline inside the bounds when it is positive; a zero width means no outline. */
internal fun Modifier.cardOutline(width: Dp, color: Color, shape: Shape): Modifier =
    if (width > 0.dp) border(width, color, shape) else this

/**
 * Applies the "Card text size" Large multiplier to card text only (sp), nested inside the overlay
 * theme's own font scale. The scale is never hand-multiplied into sp literals and dp sizes stay put.
 */
@Composable
internal fun CardScale(cardTextSize: CardTextSize, content: @Composable () -> Unit) {
    val scale = if (cardTextSize == CardTextSize.LARGE) AssistantSettings.CARD_TEXT_LARGE_SCALE else 1f
    WithAppFontScale(scale, content)
}

/** Resolved template strings of one shown card, read through the app language at show time. */
@Immutable
internal data class CardStrings(val closeDescription: String)
