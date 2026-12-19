package com.bydmate.app.ui.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.ui.theme.BydTheme

/**
 * System confirmation template (gate only, Section 4.9): the title, an optional target panel that
 * shows the exact subject of the action on up to three lines, and the gate's confirm buttons plus
 * a Cancel. Confirm buttons use the accent fill; Cancel uses the raised surface.
 *
 * With a single confirm the confirm and Cancel share one row; with two or three confirms they
 * share one row and Cancel takes a full-width row below. Taps report the button; the window's
 * close ring reports `onClose` so Stage cancels the proposal.
 */
@Composable
internal fun ConfirmCardView(
    card: ConfirmationCard,
    ringProgress: () -> Float,
    strings: CardStrings,
    titleMaxLines: Int,
    onButtonTap: (ConfirmationCardButton) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    val targetLine = card.targetLine?.takeIf { it.isNotBlank() }
    CardFrame(
        title = card.title,
        titleMaxLines = titleMaxLines,
        ringProgress = ringProgress,
        strings = strings,
        onClose = onClose,
        modifier = modifier,
    ) {
        if (targetLine != null) {
            Spacer(Modifier.height(CardDimens.TitleBodyGap))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.cardSurfaceElevated, shape)
                    .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape)
                    .padding(
                        horizontal = CardDimens.PanelPaddingHorizontal,
                        vertical = CardDimens.PanelPaddingVertical,
                    ),
            ) {
                Text(
                    text = targetLine,
                    style = CardType.Primary,
                    color = colors.textPrimary,
                    maxLines = CONFIRM_TARGET_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (card.buttons.isNotEmpty()) {
            Spacer(Modifier.height(if (targetLine != null) CardDimens.SectionGap else CardDimens.TitleBodyGap))
            ConfirmationButtons(buttons = card.buttons, onButtonTap = onButtonTap)
        }
    }
}

@Composable
private fun ConfirmationButtons(
    buttons: List<ConfirmationCardButton>,
    onButtonTap: (ConfirmationCardButton) -> Unit,
) {
    val items = buttons.map { button ->
        CardButtonItem(
            label = button.label,
            primary = button.action !is ConfirmationAction.Cancel,
            onClick = { onButtonTap(button) },
        )
    }
    val confirms = items.filter { it.primary }
    val cancels = items.filterNot { it.primary }
    if (confirms.size <= 1) {
        // [Confirm, Cancel]: one row with two equal columns (or a single full-width button).
        CardButtonRow(items)
        return
    }
    Column {
        CardButtonRow(confirms)
        if (cancels.isNotEmpty()) {
            Spacer(Modifier.height(CardDimens.ButtonGap))
            CardButtonRow(cancels)
        }
    }
}

private const val CONFIRM_TARGET_MAX_LINES = 3
