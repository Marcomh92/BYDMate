package com.bydmate.app.ui.assistant.strip

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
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
 * sp), one 76 dp action button ([CardButtonStyle.PRIMARY]: Play or Call back) and the 76 dp close
 * target reusing [CardCloseRing] with the countdown ring.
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(StripDimens.RowGap),
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.cardSurface, shape)
                    .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape)
                    .padding(
                        start = CardDimens.CardPaddingHorizontal,
                        top = StripDimens.PaddingVertical,
                        end = StripDimens.PaddingEnd,
                        bottom = StripDimens.PaddingVertical,
                    ),
            ) {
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
                Column(
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = presentation.labels.title,
                        style = CardType.Button,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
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
                    CardButton(
                        label = label,
                        style = CardButtonStyle.PRIMARY,
                        enabled = presentation.view.actionEnabled,
                        onClick = onAction,
                    )
                }
                CardCloseRing(
                    progress = progress,
                    contentDescription = presentation.labels.closeDescription,
                    onClick = onClose,
                    modifier = Modifier.size(StripDimens.CloseTarget),
                )
            }
        }
    }
}

/**
 * Strip-only spacing in dp: 12 dp row gap, 6 dp vertical padding (76 dp targets plus 12 dp
 * equals the 88 dp strip height), a 32 dp app icon and a 76 dp close target that enlarges the
 * ring's own 64 dp box to 76 dp (the visual ring inside is 48 dp).
 */
private object StripDimens {
    val RowGap = 12.dp
    val PaddingVertical = 6.dp
    val PaddingEnd = 8.dp
    val CloseTarget = 76.dp
    val IconSize = 32.dp
    val IconRadius = 8.dp
}
