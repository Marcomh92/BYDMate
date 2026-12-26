package com.bydmate.app.ui.assistant

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.MessageCardContent
import com.bydmate.app.ui.theme.BydTheme
import java.util.Date

/**
 * The card of the message being read aloud: sender as title, then group, app and time, the
 * picture when there is one and every message text in full; the card body scrolls (AV-12).
 */
@Composable
internal fun MessageCardView(
    card: MessageCard,
    ringProgress: () -> Float,
    strings: CardStrings,
    titleMaxLines: Int,
    onClose: () -> Unit,
    imageState: State<CardImageState?>? = null,
    imageSlotHeight: Dp,
    hooks: CardFrameHooks = CardFrameHooks(),
) {
    val colors = BydTheme.colors
    val content = card.content
    val context = LocalContext.current
    val origin = remember(content.app, content.sentAtMs) {
        originLine(content) { DateFormat.getTimeFormat(context).format(Date(it)) }
    }
    CardFrame(
        title = content.sender,
        titleMaxLines = titleMaxLines,
        ringProgress = ringProgress,
        strings = strings,
        onClose = onClose,
        hooks = hooks,
    ) {
        Spacer(Modifier.height(CardDimens.TitleBodyGap))
        content.group?.let { Text(text = it, style = CardType.Secondary, color = colors.textSecondary) }
        Text(text = origin, style = CardType.Secondary, color = colors.textSecondary)
        // Above the texts, so the picture is in view before the driver scrolls.
        if (content.image != null && imageState?.value != CardImageState.Unavailable) {
            Spacer(Modifier.height(CardDimens.SectionGap))
            CardImageSlot(
                imageState = imageState,
                slotHeight = imageSlotHeight,
                title = content.sender,
                onOpen = hooks.onOpenImage,
            )
        }
        content.lines.forEach { line ->
            Spacer(Modifier.height(CardDimens.RowGap))
            line.sender?.let { Text(text = it, style = CardType.Secondary, color = colors.textSecondary) }
            Text(text = line.text, style = CardType.Primary, color = colors.textPrimary)
        }
    }
}

/** `app · time`, or the app alone when the message carries no time. */
private fun originLine(content: MessageCardContent, formatTime: (Long) -> String): String {
    val time = content.sentAtMs.takeIf { it > 0L }?.let(formatTime)
    return listOfNotNull(content.app, time).joinToString(" · ")
}
