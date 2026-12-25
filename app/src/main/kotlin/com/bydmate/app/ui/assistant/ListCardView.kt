package com.bydmate.app.ui.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.ui.theme.BydTheme

/**
 * List card template: the question title and 2–4 numbered rows (Section 4.11). Ref rows show the
 * app-written name (up to two lines) and optional detail (up to three); option rows show their
 * text on up to four lines. The whole row is the touch target (at least 76 dp high) and reports
 * the tapped row. The rows scroll when they exceed the card's height.
 */
@Composable
internal fun ListCardView(
    card: ListCard,
    ringProgress: () -> Float,
    strings: CardStrings,
    titleMaxLines: Int,
    onRowTap: (ListCardRow) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    hooks: CardFrameHooks = CardFrameHooks(),
) {
    CardFrame(
        title = card.title,
        titleMaxLines = titleMaxLines,
        ringProgress = ringProgress,
        strings = strings,
        onClose = onClose,
        modifier = modifier,
        hooks = hooks,
    ) {
        Spacer(Modifier.height(CardDimens.TitleBodyGap))
        Column(verticalArrangement = Arrangement.spacedBy(CardDimens.RowGap)) {
            card.rows.forEach { row ->
                ListCardRowView(row = row, onClick = { onRowTap(row) })
            }
        }
    }
}

@Composable
private fun ListCardRowView(row: ListCardRow, onClick: () -> Unit) {
    val colors = BydTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    val fill = if (pressed) colors.accentGreenBg else colors.cardSurfaceElevated
    val outlineWidth = if (focused) CardDimens.FocusStroke else CardDimens.BorderWidth
    val outlineColor = when {
        focused -> colors.accentGreen
        pressed -> colors.accentGreenBorder
        else -> colors.cardBorder
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CardDimens.RowContentGap),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CardDimens.MinTargetHeight)
            .background(fill, shape)
            .cardOutline(outlineWidth, outlineColor, shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(
                horizontal = CardDimens.ControlPaddingHorizontal,
                vertical = CardDimens.RowPaddingVertical,
            ),
    ) {
        OrdinalBadge(row.ordinal)
        Column(modifier = Modifier.weight(1f)) {
            when (row) {
                is ListCardRow.Ref -> {
                    Text(
                        text = row.name,
                        style = CardType.Primary,
                        color = colors.textPrimary,
                        maxLines = LIST_NAME_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                    row.secondary?.takeIf { it.isNotBlank() }?.let { secondary ->
                        Text(
                            text = secondary,
                            style = CardType.Secondary,
                            color = colors.textSecondary,
                            maxLines = LIST_SECONDARY_MAX_LINES,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                is ListCardRow.Option -> {
                    Text(
                        text = row.text,
                        style = CardType.Primary,
                        color = colors.textPrimary,
                        maxLines = LIST_OPTION_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private const val LIST_NAME_MAX_LINES = 2
private const val LIST_SECONDARY_MAX_LINES = 3
private const val LIST_OPTION_MAX_LINES = 4
