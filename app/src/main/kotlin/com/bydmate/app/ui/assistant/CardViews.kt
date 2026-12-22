package com.bydmate.app.ui.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.ui.overlay.CardCloseRing
import com.bydmate.app.ui.theme.BydTheme

/** Visual weight of a card button: [PRIMARY] uses the accent fill, [SECONDARY] the raised surface. */
internal enum class CardButtonStyle { PRIMARY, SECONDARY }

/** One button of a card button grid; [primary] selects [CardButtonStyle.PRIMARY]. */
internal class CardButtonItem(
    val label: String,
    val primary: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * Shared chrome of every card template (Section 4.11): a `cardSurface` column with a 1 dp border,
 * the title beside the 64 dp close ring, and the template body below.
 *
 * [titleMaxLines] is 2 on a roomy display and 1 on a compact one; [ringProgress] supplies the
 * visual countdown 0..1 and is only invoked in the draw phase, so a draining ring never
 * recomposes the card. The body never scrolls: each template bounds its own lines.
 */
@Composable
internal fun CardFrame(
    title: String,
    titleMaxLines: Int,
    ringProgress: () -> Float,
    strings: CardStrings,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(CardDimens.CardRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.cardSurface, shape)
            .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape),
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = CardDimens.CardPaddingHorizontal,
                    end = CardDimens.HeaderEndPadding,
                    top = CardDimens.CardPaddingTop,
                ),
        ) {
            Text(
                text = title,
                style = CardType.Title,
                color = colors.textPrimary,
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(top = CardDimens.TitleTopPadding),
            )
            CardCloseRing(
                progress = ringProgress,
                contentDescription = strings.closeDescription,
                onClick = onClose,
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = CardDimens.CardPaddingHorizontal, end = CardDimens.CardPaddingHorizontal, bottom = CardDimens.CardPaddingBottom),
            content = content,
        )
    }
}

/**
 * A card button: at least 76 dp high and 76 dp wide, label 22 sp on two lines at most. Primary
 * buttons use the accent fill; secondary buttons the raised surface. Every non-primary and
 * disabled button carries a 1 dp outline (a disabled primary takes the card-border outline because
 * its fill matches the card) with `textSecondary` ink. Pressed and disabled styles are palette
 * swaps only (no ripple, no scale).
 */
@Composable
internal fun CardButton(
    label: String,
    style: CardButtonStyle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = BydTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    val isPrimary = style == CardButtonStyle.PRIMARY
    val fill = when {
        !enabled && isPrimary -> colors.cardSurface
        !enabled -> colors.cardSurfaceElevated
        isPrimary -> colors.accentGreen
        pressed -> colors.accentGreenBg
        else -> colors.cardSurfaceElevated
    }
    val ink = when {
        !enabled -> colors.textSecondary
        isPrimary -> colors.onAccent
        else -> colors.textPrimary
    }
    val outlineWidth: Dp = when {
        focused -> CardDimens.FocusStroke
        isPrimary && enabled -> if (pressed) CardDimens.FocusStroke else 0.dp
        else -> CardDimens.BorderWidth
    }
    val outlineColor: Color = when {
        focused -> colors.accentGreen
        isPrimary && enabled -> colors.accentGreenBorder
        !enabled -> colors.cardBorder
        pressed -> colors.accentGreenBorder
        else -> colors.cardBorder
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = CardDimens.MinTargetHeight)
            .widthIn(min = CardDimens.MinButtonWidth)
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
                horizontal = CardDimens.ButtonPaddingHorizontal,
                vertical = CardDimens.ButtonPaddingVertical,
            ),
    ) {
        Text(
            text = label,
            style = CardType.Button,
            color = ink,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * One row of equal-width card buttons with 24 dp gaps; all buttons share the row's height so a
 * wrapped label in one button does not leave its neighbour short.
 */
@Composable
internal fun CardButtonRow(buttons: List<CardButtonItem>, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CardDimens.ButtonGap),
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        buttons.forEach { item ->
            CardButton(
                label = item.label,
                style = if (item.primary) CardButtonStyle.PRIMARY else CardButtonStyle.SECONDARY,
                enabled = item.enabled,
                onClick = item.onClick,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
        }
    }
}

/**
 * Number of grid rows [buttonCount] card buttons occupy in `CardButtonGrid`: up to three share
 * one row unless a leading primary third is alone on the first row, and four or more form rows
 * of two. Shared by the grid and the show-time image-slot height budget so the mirror cannot drift.
 */
internal fun cardButtonRowCount(buttonCount: Int, leadingPrimary: Boolean): Int = when {
    buttonCount <= 0 -> 0
    buttonCount == 3 && leadingPrimary -> 2
    buttonCount <= 3 -> 1
    else -> (buttonCount + 1) / 2
}

/** Splits [buttons] into rows: up to three share one row, a leading primary third leads its own row, four form a 2×2 grid. */
private fun buttonRowsOf(buttons: List<CardButtonItem>): List<List<CardButtonItem>> {
    val rows = cardButtonRowCount(buttons.size, buttons.firstOrNull()?.primary == true)
    return when {
        rows <= 1 -> listOf(buttons)
        buttons.size == 3 -> listOf(buttons.take(1), buttons.drop(1))
        else -> buttons.chunked(2)
    }
}

/**
 * Lays out a card's buttons in rows with 24 dp horizontal and vertical gaps: up to three buttons
 * share one row, a leading primary third takes its own row above the remaining two, and four
 * buttons form a 2×2 grid. Keeping three buttons on one row keeps the worst-case info card
 * inside the 45 % height cap at the largest text scale.
 */
@Composable
internal fun CardButtonGrid(buttons: List<CardButtonItem>, modifier: Modifier = Modifier) {
    if (buttons.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(CardDimens.ButtonGap),
    ) {
        buttonRowsOf(buttons).forEach { row -> CardButtonRow(row) }
    }
}

/** The 48 dp ordinal badge of a list row: a bold tabular number on the accent circle. */
@Composable
internal fun OrdinalBadge(ordinal: Int) {
    val colors = BydTheme.colors
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(CardDimens.BadgeSize)
            .background(colors.accentGreen, CircleShape),
    ) {
        Text(
            text = ordinal.toString(),
            style = CardType.Ordinal,
            color = colors.onAccent,
            maxLines = 1,
        )
    }
}

/**
 * Entity card template (place, charger, contact, weather, route): the title, an optional primary
 * line, up to two secondary lines, the optional image slot and the harness buttons the factory
 * attached. Blank lines are omitted; the slot renders only when the card carries an image ref
 * and [imageSlotHeight] is positive, after the lines and before the buttons, and [imageState]
 * is passed straight to the slot; the button block is omitted entirely when there are no
 * buttons.
 */
@Composable
internal fun EntityCardView(
    card: EntityCard,
    ringProgress: () -> Float,
    strings: CardStrings,
    titleMaxLines: Int,
    onButtonTap: (EntityCardButton) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    imageState: State<CardImageState?>? = null,
    imageSlotHeight: Dp = 0.dp,
) {
    val colors = BydTheme.colors
    val primaryLine = card.primaryLine?.takeIf { it.isNotBlank() }
    val secondaryLines = card.secondaryLines.filter { it.isNotBlank() }
    val hasLines = primaryLine != null || secondaryLines.isNotEmpty()
    val imageRef = card.imageRef
    val hasImage = imageRef != null && imageRef.isNotBlank() && imageSlotHeight > 0.dp
    CardFrame(
        title = card.title,
        titleMaxLines = titleMaxLines,
        ringProgress = ringProgress,
        strings = strings,
        onClose = onClose,
        modifier = modifier,
    ) {
        if (hasLines) {
            Spacer(Modifier.height(CardDimens.TitleBodyGap))
            Column(verticalArrangement = Arrangement.spacedBy(CardDimens.LineGap)) {
                primaryLine?.let { line ->
                    Text(
                        text = line,
                        style = CardType.Primary,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                secondaryLines.forEach { line ->
                    Text(
                        text = line,
                        style = CardType.Secondary,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (hasImage) {
            Spacer(Modifier.height(if (hasLines) CardDimens.SectionGap else CardDimens.TitleBodyGap))
            CardImageSlot(
                imageState = imageState,
                slotHeight = imageSlotHeight,
                title = card.title,
            )
        }
        if (card.buttons.isNotEmpty()) {
            Spacer(Modifier.height(if (hasLines || hasImage) CardDimens.SectionGap else CardDimens.TitleBodyGap))
            CardButtonGrid(
                buttons = card.buttons.map { button ->
                    CardButtonItem(
                        label = button.label,
                        primary = button.primary,
                        onClick = { onButtonTap(button) },
                    )
                },
            )
        }
    }
}

/**
 * Draws [card] with the template of its kind. Stateless: ring progress, resolved strings, the
 * title line budget and the hoisted image state/slot height come in, and taps leave through the
 * per-kind callbacks. Only entity and info cards forward the image slot parameters.
 */
@Composable
internal fun AssistantCardView(
    card: CardSpec,
    ringProgress: () -> Float,
    strings: CardStrings,
    titleMaxLines: Int,
    onEntityButton: (EntityCardButton) -> Unit,
    onInfoButton: (InfoCardButton) -> Unit,
    onListRow: (ListCardRow) -> Unit,
    onConfirmationButton: (ConfirmationCardButton) -> Unit,
    onClose: () -> Unit,
    imageState: State<CardImageState?>? = null,
    imageSlotHeight: Dp = 0.dp,
) {
    when (card) {
        is EntityCard -> EntityCardView(
            card = card,
            ringProgress = ringProgress,
            strings = strings,
            titleMaxLines = titleMaxLines,
            onButtonTap = onEntityButton,
            onClose = onClose,
            imageState = imageState,
            imageSlotHeight = imageSlotHeight,
        )
        is ListCard -> ListCardView(
            card = card,
            ringProgress = ringProgress,
            strings = strings,
            titleMaxLines = titleMaxLines,
            onRowTap = onListRow,
            onClose = onClose,
        )
        is InfoCard -> InfoCardView(
            card = card,
            ringProgress = ringProgress,
            strings = strings,
            titleMaxLines = titleMaxLines,
            onButtonTap = onInfoButton,
            onClose = onClose,
            imageState = imageState,
            imageSlotHeight = imageSlotHeight,
        )
        is ConfirmationCard -> ConfirmCardView(
            card = card,
            ringProgress = ringProgress,
            strings = strings,
            titleMaxLines = titleMaxLines,
            onButtonTap = onConfirmationButton,
            onClose = onClose,
        )
    }
}
