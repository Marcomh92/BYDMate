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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.Dp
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

/** Width below which the strip switches to its compact layout. */
private val STRIP_COMPACT_WIDTH = 560.dp

/** The compact threshold of a strip that also carries the split mute button. */
private val STRIP_COMPACT_WIDTH_WITH_MUTE = 720.dp

/** Width below which the mute button shows its icon without the word. */
private val STRIP_MUTE_WORD_WIDTH = 600.dp

private const val STRIP_TEXT_MAX_LINES = 4

/**
 * Everything one strip window render needs, captured at show time (Section 4.12).
 *
 * @property cardTextSize The card text-size setting; Large scales the strip's 22 sp text by
 *   `AssistantSettings.CARD_TEXT_LARGE_SCALE` through [CardScale].
 * @property isPanelAbove True while the window sits in a bottom slot: the mute panel then opens
 *   above the header row, so the header stays where the driver tapped it.
 */
@Immutable
internal data class StripPresentation(
    val view: StripView,
    val labels: StripLabels,
    val cardTextSize: CardTextSize,
    val isPanelAbove: Boolean = false,
)

/** Width-dependent choices of the header row. */
private data class StripLayout(val isCompact: Boolean, val isMuteWordShown: Boolean) {
    val startPadding: Dp get() = if (isCompact) StripDimens.CompactPaddingStart else CardDimens.CardPaddingHorizontal
    val endPadding: Dp get() = if (isCompact) StripDimens.CompactPaddingEnd else StripDimens.PaddingEnd
    val gap: Dp get() = if (isCompact) StripDimens.CompactRowGap else StripDimens.RowGap
}

private fun stripLayoutOf(width: Dp, hasMute: Boolean): StripLayout {
    val compactBelow = if (hasMute) STRIP_COMPACT_WIDTH_WITH_MUTE else STRIP_COMPACT_WIDTH
    return StripLayout(isCompact = width < compactBelow, isMuteWordShown = width >= STRIP_MUTE_WORD_WIDTH)
}

/**
 * The content of one notification strip (Section 4.12): a 16 dp rounded surface in the overlay
 * theme palette (day/night through [BydTheme] and `BYDMateOverlayTheme`) with
 * - the 88 dp header row: the optional 32 dp app icon, the sender line and the count/time line at
 *   22 sp (the card text-size setting, floor 22 sp), one action button
 *   ([CardButtonStyle.PRIMARY]: Play or Call back), the split mute button on message strips and
 *   the close target reusing [CardCloseRing] with the countdown ring;
 * - below it, the message text when the view carries one, at most [STRIP_TEXT_MAX_LINES] rows;
 * - the mute panel while it is open, below the rest, or above it in a bottom slot.
 *
 * Sender priority: [StripLabels.sender] is the first, non-weighted Row text, so it is measured
 * with the whole remaining width before the trailing app name or headline gets whatever space is
 * left; the app name disappears before the sender is ellipsized. A narrow strip drops the app icon
 * and narrows the gaps, paddings and action button, and a narrower one the word on the mute
 * button, so the sender keeps its width; no control ever shrinks below the car's 76 dp touch
 * target ([StripDimens.MinTarget]).
 *
 * The window fixes the width and wraps the height; long texts are truncated with an ellipsis. The
 * combined text scale is capped at [STRIP_MAX_TEXT_SCALE] so the header's two lines never clip at
 * Large card text with a large font scale. Purely presentational: [progress] is read in the draw
 * phase, so the ring ticker never recomposes the strip, and taps call [onAction], [onClose] or
 * [muteActions]. [modifier] applies to the surface, whose height is the window's.
 */
@Composable
internal fun StripViews(
    presentation: StripPresentation,
    progress: () -> Float,
    onAction: () -> Unit,
    onClose: () -> Unit,
    muteActions: StripMuteActions,
    modifier: Modifier = Modifier,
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
                modifier = modifier
                    .fillMaxWidth()
                    .background(colors.cardSurface, shape)
                    .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape),
            ) {
                val layout = stripLayoutOf(maxWidth, presentation.view.hasMute)
                val panel: @Composable () -> Unit = {
                    val scope = presentation.view.mutePanel
                    val labels = presentation.labels.mute
                    if (scope != null && labels != null) {
                        StripMutePanel(
                            labels = labels,
                            chatName = presentation.labels.sender,
                            scope = scope,
                            isAboveStrip = presentation.isPanelAbove,
                            actions = muteActions,
                        )
                    }
                }
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (presentation.isPanelAbove) panel()
                    StripHeader(presentation, layout, progress, onAction, onClose, muteActions)
                    presentation.view.text?.let { text -> StripMessageText(text, layout) }
                    if (!presentation.isPanelAbove) panel()
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList") // the header draws every control of the strip
private fun StripHeader(
    presentation: StripPresentation,
    layout: StripLayout,
    progress: () -> Float,
    onAction: () -> Unit,
    onClose: () -> Unit,
    muteActions: StripMuteActions,
) {
    val colors = BydTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(layout.gap),
        modifier = Modifier
            .fillMaxWidth()
            .height(STRIP_HEIGHT_DP.dp)
            .padding(
                start = layout.startPadding,
                top = StripDimens.PaddingVertical,
                end = layout.endPadding,
                bottom = StripDimens.PaddingVertical,
            ),
    ) {
        if (!layout.isCompact) {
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
            if (layout.isCompact) {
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
        presentation.labels.mute?.let { labels ->
            val isPanelOpen = presentation.view.mutePanel != null
            StripMuteButton(
                labels = labels,
                isWordShown = layout.isMuteWordShown,
                isPanelOpen = isPanelOpen,
                isArrowUp = isPanelOpen != presentation.isPanelAbove,
                actions = muteActions,
            )
        }
        CardCloseRing(
            progress = progress,
            contentDescription = presentation.labels.closeDescription,
            onClick = onClose,
            modifier = Modifier.size(StripDimens.MinTarget),
        )
    }
}

/**
 * The message text under the header row, one message per line of [text], oldest first. Each older
 * message takes one row and the newest gets the rest of [STRIP_TEXT_MAX_LINES], so older messages
 * never cut off the newest.
 */
@Composable
private fun StripMessageText(text: StripText, layout: StripLayout) {
    val messages = text.value.split('\n')
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = layout.startPadding, end = layout.startPadding, bottom = CardDimens.SectionGap),
    ) {
        messages.dropLast(1).forEach { older -> StripMessageLine(older, maxLines = 1) }
        StripMessageLine(messages.last(), maxLines = (STRIP_TEXT_MAX_LINES - messages.size + 1).coerceAtLeast(1))
    }
}

@Composable
private fun StripMessageLine(message: String, maxLines: Int) {
    Text(
        text = message,
        style = CardType.Secondary,
        color = BydTheme.colors.textPrimary,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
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
 * equals the 88 dp header row), a 32 dp app icon and the 76 dp touch target of both layouts,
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
