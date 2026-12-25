package com.bydmate.app.ui.assistant.strip

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.ui.assistant.CardButton
import com.bydmate.app.ui.assistant.CardButtonStyle
import com.bydmate.app.ui.assistant.CardDimens
import com.bydmate.app.ui.assistant.CardScale
import com.bydmate.app.ui.assistant.CardType
import com.bydmate.app.ui.assistant.cardOutline
import com.bydmate.app.ui.overlay.CardCloseRing
import com.bydmate.app.ui.theme.BydTheme

/**
 * Cap of the strip's combined text scale (card text size × app font scale): 22 sp text with a
 * 28 sp line height stays at most 37.8 dp per line and two lines (75.6 dp) fit the 76 dp content
 * box of the 88 dp strip. Worst uncapped case would be Large (1.15) × 1.3 font scale.
 */
private const val STRIP_MAX_TEXT_SCALE = 1.35f

/** Width at or below which the strip switches to its compact layout. */
private val STRIP_COMPACT_WIDTH = 560.dp

/**
 * Everything one strip window render needs, captured at show time (Section 4.12).
 *
 * @property cardTextSize The card text-size setting; Large scales the strip's 22 sp text by
 *   `AssistantSettings.CARD_TEXT_LARGE_SCALE` through [CardScale].
 */
@Immutable
internal data class StripPresentation(
    val view: StripView,
    val labels: StripLabels,
    val cardTextSize: CardTextSize,
)

/**
 * The content of one notification strip (Section 4.12): a 16 dp rounded surface in the overlay
 * theme palette (day/night through [BydTheme] and `BYDMateOverlayTheme`), the optional 32 dp app
 * icon, the sender line and the count/time line at 22 sp (the card text-size setting, floor 22
 * sp), one action button ([CardButtonStyle.PRIMARY]: Play or Call back) and the close target
 * reusing [CardCloseRing] with the countdown ring.
 *
 * Sender priority: [StripLabels.sender] is the first, non-weighted Row text, so it is measured
 * with the whole remaining width before the trailing app name or headline gets whatever space is
 * left; the app name disappears before the sender is ellipsized. Below [STRIP_COMPACT_WIDTH] the
 * strip drops the app icon and narrows the gaps, paddings and action button so the sender keeps
 * its width; neither control ever shrinks below the car's 76 dp touch target
 * ([StripDimens.MinTarget]). The layout only renders the sanitized labels; it carries no phone
 * content or personal data of its own.
 *
 * The window fixes the size (at most 640 dp wide, 88 dp high); the content fills it and truncates
 * long texts with an ellipsis. The combined text scale is capped at [STRIP_MAX_TEXT_SCALE] so two
 * lines never clip at Large card text with a large font scale. Purely presentational: [progress]
 * is read in the draw phase, so the ring ticker never recomposes the strip, and taps call
 * [onAction] or [onClose].
 */
@Composable
internal fun StripViews(
    presentation: StripPresentation,
    progress: () -> Float,
    onAction: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(CardDimens.CardRadius)
    CardScale(presentation.cardTextSize) {
        val density = LocalDensity.current
        val capped = if (density.fontScale > STRIP_MAX_TEXT_SCALE) {
            Density(density.density, STRIP_MAX_TEXT_SCALE)
        } else {
            density
        }
        CompositionLocalProvider(LocalDensity provides capped) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.cardSurface, shape)
                    .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape),
            ) {
                val compact = maxWidth < STRIP_COMPACT_WIDTH
                val startPadding = if (compact) StripDimens.CompactPaddingStart else CardDimens.CardPaddingHorizontal
                val endPadding = if (compact) StripDimens.CompactPaddingEnd else StripDimens.PaddingEnd
                val gap = if (compact) StripDimens.CompactRowGap else StripDimens.RowGap
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(gap),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = startPadding,
                            top = StripDimens.PaddingVertical,
                            end = endPadding,
                            bottom = StripDimens.PaddingVertical,
                        ),
                ) {
                    if (!compact) {
                        presentation.view.icon?.let { icon ->
                            Image(
                                bitmap = icon,
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .size(StripDimens.IconSize)
                                    .clip(RoundedCornerShape(StripDimens.IconRadius)),
                            )
                        }
                    }
                    Column(
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.weight(1f),
                    ) {
                        StripTitleLine(labels = presentation.labels)
                        presentation.labels.detail?.let { detail ->
                            Text(
                                text = detail,
                                style = CardType.Secondary,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    presentation.labels.action?.let { label ->
                        if (compact) {
                            StripCompactActionButton(
                                label = label,
                                enabled = presentation.view.actionEnabled,
                                onClick = onAction,
                            )
                        } else {
                            CardButton(
                                label = label,
                                style = CardButtonStyle.PRIMARY,
                                enabled = presentation.view.actionEnabled,
                                onClick = onAction,
                            )
                        }
                    }
                    CardCloseRing(
                        progress = progress,
                        contentDescription = presentation.labels.closeDescription,
                        onClick = onClose,
                        modifier = Modifier.size(StripDimens.MinTarget),
                    )
                }
            }
        }
    }
}

/**
 * Sender-first title row: the unweighted [StripLabels.sender] is measured first with the whole
 * width, then [StripLabels.secondary] (the app name or earlier-messages headline) receives only
 * the remaining width and is dropped when none is left.
 */
@Composable
private fun StripTitleLine(labels: StripLabels) {
    val colors = BydTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = labels.sender,
            style = CardType.Button,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        labels.secondary?.takeIf { it.isNotEmpty() }?.let { secondary ->
            Text(
                text = STRIP_PART_SEPARATOR + secondary,
                style = CardType.Button,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

/**
 * Compact strip action button: the primary palette and outline rules of [CardButton] with a
 * 76 dp minimum width and height, a capped width and a single-line label, so the narrow layout
 * keeps Play/Call back at the car's touch target while leaving width for the sender.
 */
@Composable
private fun StripCompactActionButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    val fill = when {
        !enabled -> colors.cardSurface
        pressed -> colors.accentGreenBg
        else -> colors.accentGreen
    }
    val ink = if (enabled) colors.onAccent else colors.textSecondary
    val outlineWidth = when {
        focused -> CardDimens.FocusStroke
        !enabled -> CardDimens.BorderWidth
        else -> 0.dp
    }
    val outlineColor = when {
        focused -> colors.accentGreen
        !enabled -> colors.cardBorder
        else -> colors.accentGreenBorder
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = StripDimens.MinTarget)
            .widthIn(min = StripDimens.MinTarget, max = StripDimens.CompactActionMaxWidth)
            .background(fill, shape)
            .cardOutline(outlineWidth, outlineColor, shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(
                horizontal = StripDimens.CompactActionPaddingHorizontal,
                vertical = StripDimens.CompactActionPaddingVertical,
            ),
    ) {
        Text(
            text = label,
            style = CardType.Button,
            color = ink,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Strip-only spacing in dp: 12 dp row gap, 6 dp vertical padding (76 dp targets plus 12 dp
 * equals the 88 dp strip height), a 32 dp app icon and the 76 dp touch target of both layouts,
 * which enlarges the close ring's own 64 dp box (the visual ring inside is 48 dp).
 */
private object StripDimens {
    val RowGap = 12.dp
    val PaddingVertical = 6.dp
    val PaddingEnd = 8.dp
    val MinTarget = 76.dp
    val IconSize = 32.dp
    val IconRadius = 8.dp
    val CompactRowGap = 8.dp
    val CompactPaddingStart = 12.dp
    val CompactPaddingEnd = 4.dp
    val CompactActionMaxWidth = 160.dp
    val CompactActionPaddingHorizontal = 8.dp
    val CompactActionPaddingVertical = 4.dp
}
