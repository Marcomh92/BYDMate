package com.bydmate.app.ui.assistant

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import com.bydmate.app.R
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext

/**
 * System confirmation template (gate only, Sections 4.9 and 4.12): the title, an optional target
 * panel that shows the exact subject of the action, and the gate's confirm buttons plus a Cancel.
 * Confirm buttons use the accent fill; Cancel uses the raised surface. When the card doesn't fit
 * its height cap the panel shrinks and scrolls, so the buttons stay visible; the caller must
 * therefore measure this view with a bounded height.
 *
 * With a single confirm the confirm and Cancel share one row; with two or three confirms they
 * share one row and Cancel takes a full-width row below. Taps report the button; the window's
 * close ring reports `onClose` so Stage cancels the proposal.
 *
 * For a v3 write proposal ([isV3Write]) the view renders the Section 4.12 templates:
 * - calendar add, move and cancel and save reminder: the first target line is the primary line
 *   (event title or reminder text) and up to two following lines are details (date and time,
 *   place and calendar or trigger and where), the primary line on up to three lines and each
 *   detail on up to six;
 * - send message: the first line is the recipient (`group:<title>` marks a group chat and is
 *   shown as the localized "group <title>"), the second is the app (`sms` marks the SMS route
 *   and is shown as the localized "SMS"), and the remaining lines are the outgoing text, shown
 *   in up to six lines.
 * The card factory passes a [ProposalCardTemplate] token as the card title for a v3 write card;
 * the view then resolves the localized template title and confirm-button label, so the strings
 * stay in the UI layer (RU in `values/`, EN in `values-en/`) and the card keeps the validator's
 * limits (title up to 28 characters, confirm label up to 16).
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
    val template = ProposalCardTemplate.fromTitle(card.title)
    val resources = LocalContext.current.appLocalizedContext().resources
    val title = template?.let { resources.getString(it.titleRes) } ?: card.title
    val buttons = proposalButtons(card.buttons, template, resources)
    val content = proposalCardContent(card)
    val targetLine = card.targetLine?.takeIf { it.isNotBlank() }
    CardFrame(
        title = title,
        titleMaxLines = titleMaxLines,
        ringProgress = ringProgress,
        strings = strings,
        onClose = onClose,
        modifier = modifier,
    ) {
        if (content != null) {
            Spacer(Modifier.height(CardDimens.TitleBodyGap))
            ProposalContentPanel(content = content, resources = resources, modifier = Modifier.weight(1f, fill = false))
        } else if (targetLine != null) {
            Spacer(Modifier.height(CardDimens.TitleBodyGap))
            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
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
        if (buttons.isNotEmpty()) {
            Spacer(
                Modifier.height(
                    if (content != null || targetLine != null) CardDimens.SectionGap else CardDimens.TitleBodyGap,
                ),
            )
            ConfirmationButtons(buttons = buttons, onButtonTap = onButtonTap)
        }
    }
}

/** Title and confirm-button token of one Section 4.12 confirmation template, passed in [ConfirmationCard.title]. */
internal enum class ProposalCardTemplate(
    val token: String,
    @StringRes val titleRes: Int,
    @StringRes val confirmRes: Int,
) {
    ADD_EVENT("@add_event", R.string.assistant_proposal_title_add_event, R.string.assistant_proposal_action_add),
    MOVE_EVENT("@move_event", R.string.assistant_proposal_title_move_event, R.string.assistant_proposal_action_move),
    CHANGE_EVENT(
        "@change_event",
        R.string.assistant_proposal_title_change_event,
        R.string.assistant_proposal_action_change,
    ),
    CANCEL_EVENT(
        "@cancel_event",
        R.string.assistant_proposal_title_cancel_event,
        R.string.assistant_proposal_action_cancel,
    ),
    SAVE_REMINDER(
        "@save_reminder",
        R.string.assistant_proposal_title_save_reminder,
        R.string.assistant_proposal_action_save,
    ),
    SEND_MESSAGE(
        "@send_message",
        R.string.assistant_proposal_title_send_message,
        R.string.assistant_proposal_action_send,
    ),
    ;

    companion object {
        /** The template whose token equals [title], or null for an ordinary card title. */
        fun fromTitle(title: String): ProposalCardTemplate? = entries.firstOrNull { it.token == title.trim() }
    }
}

/** Marker prefix of a send-message card's first target line for a group chat: `group:<title>` (S73). */
internal const val PROPOSAL_GROUP_PREFIX = "group:"

/** Marker of a send-message card's second target line for the SMS route. */
internal const val PROPOSAL_SMS_TOKEN = "sms"

/** Structured content of a v3 write confirmation card, decoded from its Section 4.12 target line. */
internal sealed interface ProposalCardContent {
    /** Calendar and reminder templates: the primary line plus up to two detail lines. */
    data class Details(val primary: String, val detailLines: List<String>) : ProposalCardContent

    /** Send-message template: the raw recipient (`group:<title>` for a group), the raw app (`sms` for SMS) and the text. */
    data class Message(val recipient: String, val app: String?, val text: String) : ProposalCardContent
}

/**
 * Decodes the newline-delimited target line of a v3 write confirmation card into its template
 * content; null for a v2 card or a card without a target line. The factory sends the raw tokens
 * (`group:<title>`, `sms`) and the view localizes them ([formatProposalRecipient],
 * [formatProposalApp]).
 */
internal fun proposalCardContent(card: ConfirmationCard): ProposalCardContent? {
    if (!card.action.isV3Write) return null
    val raw = card.targetLine?.split('\n')?.map { it.trim() }.orEmpty()
    if (card.action == SensitiveActionKind.MESSAGE_WRITE) {
        val recipient = raw.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: return null
        val app = raw.getOrNull(1)?.takeIf { it.isNotEmpty() }
        return ProposalCardContent.Message(recipient, app, raw.drop(2).joinToString("\n").trim())
    }
    val lines = raw.filter { it.isNotEmpty() }
    val primary = lines.getOrNull(0) ?: return null
    return ProposalCardContent.Details(primary, lines.drop(1).take(CONFIRM_DETAIL_COUNT_MAX))
}

/** Shows a `group:<title>` recipient as the localized group label; any other recipient stays as is. */
internal fun formatProposalRecipient(raw: String, groupLabel: String): String =
    if (raw.startsWith(PROPOSAL_GROUP_PREFIX)) {
        groupLabel.format(raw.removePrefix(PROPOSAL_GROUP_PREFIX).trim())
    } else {
        raw
    }

/** Shows the `sms` app token as the localized "SMS" label; any other app name stays as is. */
internal fun formatProposalApp(raw: String, smsLabel: String): String =
    if (raw.equals(PROPOSAL_SMS_TOKEN, ignoreCase = true)) smsLabel else raw

@Composable
private fun ProposalContentPanel(content: ProposalCardContent, resources: Resources, modifier: Modifier) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(CardDimens.ControlRadius)
    val scroll = rememberScrollState()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.cardSurfaceElevated, shape)
            .cardOutline(CardDimens.BorderWidth, colors.cardBorder, shape)
            // Disabled while everything fits, so a drag on the panel still moves the card.
            .verticalScroll(scroll, enabled = scroll.canScrollForward || scroll.canScrollBackward)
            .padding(
                horizontal = CardDimens.PanelPaddingHorizontal,
                vertical = CardDimens.PanelPaddingVertical,
            ),
    ) {
        when (content) {
            is ProposalCardContent.Details -> {
                Text(
                    text = content.primary,
                    style = CardType.Primary,
                    color = colors.textPrimary,
                    maxLines = CONFIRM_PRIMARY_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
                content.detailLines.forEach { line ->
                    Text(
                        text = line,
                        style = CardType.Secondary,
                        color = colors.textSecondary,
                        maxLines = CONFIRM_DETAIL_LINE_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            is ProposalCardContent.Message -> MessageContent(content, resources)
        }
    }
}

@Composable
private fun MessageContent(content: ProposalCardContent.Message, resources: Resources) {
    val colors = BydTheme.colors
    Text(
        text = formatProposalRecipient(content.recipient, resources.getString(R.string.assistant_proposal_group)),
        style = CardType.Primary,
        color = colors.textPrimary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    val app = content.app
        ?.let { formatProposalApp(it, resources.getString(R.string.assistant_proposal_app_sms)) }
        ?.takeIf { it.isNotEmpty() }
    if (app != null) {
        Text(
            text = app,
            style = CardType.Secondary,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (content.text.isNotEmpty()) {
        Text(
            text = content.text,
            style = CardType.Secondary,
            color = colors.textSecondary,
            maxLines = CONFIRM_MESSAGE_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Replaces the confirm buttons' placeholder label with the template's localized action label. */
private fun proposalButtons(
    buttons: List<ConfirmationCardButton>,
    template: ProposalCardTemplate?,
    resources: Resources,
): List<ConfirmationCardButton> {
    if (template == null) return buttons
    val confirmLabel = resources.getString(template.confirmRes)
    return buttons.map { button ->
        if (button.action is ConfirmationAction.Cancel) button else button.copy(label = confirmLabel)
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
private const val CONFIRM_PRIMARY_MAX_LINES = 3
private const val CONFIRM_DETAIL_LINE_MAX_LINES = 6
private const val CONFIRM_MESSAGE_MAX_LINES = 6
private const val CONFIRM_DETAIL_COUNT_MAX = 2
