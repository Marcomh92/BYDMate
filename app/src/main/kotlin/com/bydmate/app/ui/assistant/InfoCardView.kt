package com.bydmate.app.ui.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.InfoMetric
import com.bydmate.app.assistant.cards.InfoRow
import com.bydmate.app.ui.theme.BydTheme

/**
 * Info card template: the title, then up to three metric tiles or up to two label/value panels,
 * then the optional image slot, then up to three secondary buttons (Section 4.11). A card with
 * neither metrics nor rows shows the title and its buttons only. The image slot renders only
 * when the card carries an image ref and [imageSlotHeight] is positive, after the metrics/rows;
 * [imageState] is passed straight to the slot, never loaded here. Metrics, rows and image
 * scroll; the buttons are pinned below them. Buttons report the tapped button; the view never
 * reads `say`.
 */
@Composable
internal fun InfoCardView(
    card: InfoCard,
    ringProgress: () -> Float,
    strings: CardStrings,
    titleMaxLines: Int,
    onButtonTap: (InfoCardButton) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    imageState: State<CardImageState?>? = null,
    imageSlotHeight: Dp = 0.dp,
    hooks: CardFrameHooks = CardFrameHooks(),
) {
    val hasMetrics = card.metrics.isNotEmpty()
    val hasRows = card.rows.isNotEmpty()
    val hasBody = hasMetrics || hasRows
    val imageRef = card.imageRef
    val hasImage = imageRef != null && imageRef.isNotBlank() && imageSlotHeight > 0.dp
    CardFrame(
        title = card.title,
        titleMaxLines = titleMaxLines,
        ringProgress = ringProgress,
        strings = strings,
        onClose = onClose,
        modifier = modifier,
        hooks = hooks,
        footer = {
            if (card.buttons.isNotEmpty()) {
                Spacer(Modifier.height(if (hasBody || hasImage) CardDimens.SectionGap else CardDimens.TitleBodyGap))
                CardButtonGrid(
                    buttons = card.buttons.map { button ->
                        CardButtonItem(label = button.label, primary = false, onClick = { onButtonTap(button) })
                    },
                )
            }
        },
    ) {
        if (hasMetrics) {
            Spacer(Modifier.height(CardDimens.TitleBodyGap))
            MetricRow(card.metrics)
        }
        if (hasRows) {
            if (hasMetrics) Spacer(Modifier.height(CardDimens.RowGap)) else Spacer(Modifier.height(CardDimens.TitleBodyGap))
            Column(verticalArrangement = Arrangement.spacedBy(CardDimens.RowGap)) {
                card.rows.forEach { row -> InfoRowPanel(row) }
            }
        }
        if (hasImage) {
            Spacer(Modifier.height(if (hasBody) CardDimens.SectionGap else CardDimens.TitleBodyGap))
            CardImageSlot(
                imageState = imageState,
                slotHeight = imageSlotHeight,
                title = card.title,
                onOpen = hooks.onOpenImage,
            )
        }
    }
}

@Composable
private fun MetricRow(metrics: List<InfoMetric>) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(CardDimens.TileGap),
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        metrics.forEach { metric ->
            MetricTile(metric = metric, modifier = Modifier.weight(1f).fillMaxHeight())
        }
    }
}

/**
 * One metric tile: a tinted surface with a 4 dp tone rail, the value on the text-primary ink with
 * its unit on the same baseline, and a label of up to two lines underneath. The tone is carried by the
 * tile fill and rail only — never by text colour.
 */
@Composable
private fun MetricTile(metric: InfoMetric, modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    val tone = cardToneStyle(metric.tone, colors)
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .heightIn(min = CardDimens.TileMinHeight)
            .background(tone.background, shape)
            .cardOutline(if (tone.border != null) CardDimens.BorderWidth else 0.dp, tone.border ?: colors.cardBorder, shape)
            .padding(CardDimens.TilePadding),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(CardDimens.RailWidth)
                    .fillMaxHeight()
                    .background(tone.rail, RoundedCornerShape(CardDimens.RailRadius)),
            )
            Spacer(Modifier.width(CardDimens.RailGap))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = metric.value,
                        style = CardType.Metric,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .alignByBaseline(),
                    )
                    metric.unit?.takeIf { it.isNotBlank() }?.let { unit ->
                        Text(
                            text = unit,
                            style = CardType.Unit,
                            color = colors.textSecondary,
                            maxLines = 1,
                            modifier = Modifier
                                .padding(start = CardDimens.UnitGap)
                                .alignByBaseline(),
                        )
                    }
                }
                Spacer(Modifier.height(CardDimens.LineGap))
                Text(
                    text = metric.label,
                    style = CardType.Secondary,
                    color = colors.textSecondary,
                    maxLines = INFO_LABEL_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** One label/value panel: the label in secondary ink above the value, each wrapping as needed. */
@Composable
private fun InfoRowPanel(row: InfoRow) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    Column(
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
            text = row.label,
            style = CardType.Secondary,
            color = colors.textSecondary,
            maxLines = INFO_LABEL_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(CardDimens.LineGap))
        Text(
            text = row.value,
            style = CardType.Primary,
            color = colors.textPrimary,
            maxLines = INFO_VALUE_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val INFO_LABEL_MAX_LINES = 2
private const val INFO_VALUE_MAX_LINES = 4
