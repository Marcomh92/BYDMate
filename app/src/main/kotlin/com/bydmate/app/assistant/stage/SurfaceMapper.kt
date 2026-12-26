package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.core.VisibleOption
import com.bydmate.app.assistant.safety.ActionTarget

/**
 * Maps a [CardSpec] the Stage presents onto the [VisibleCard] `ScreenState` reports to
 * `<context screen>` (Sections 4.5, 4.10): the same shape the evaluation harness stand-in uses.
 */
internal object SurfaceMapper {
    /** The visible card for [card]: title and entity ref, list rows as options, confirmation number buttons as options. */
    fun visibleCard(card: CardSpec): VisibleCard = when (card) {
        is EntityCard -> VisibleCard(id = card.id, kind = VisibleCardKind.ENTITY, title = card.title, ref = card.ref)
        is ListCard -> VisibleCard(id = card.id, kind = VisibleCardKind.LIST, title = card.title, options = listOptions(card))
        is InfoCard -> VisibleCard(id = card.id, kind = VisibleCardKind.INFO, title = card.title)
        is ConfirmationCard -> VisibleCard(
            id = card.id,
            kind = VisibleCardKind.CONFIRMATION,
            title = card.title,
            options = confirmationOptions(card),
        )
        // The sender and the thread ref only: message text never reaches `<context screen>`.
        is MessageCard -> VisibleCard(
            id = card.id,
            kind = VisibleCardKind.MESSAGE,
            // A group's card can carry its title as the author: text others wrote stays out.
            title = card.content.ref?.value.takeIf { card.content.group != null }
                ?: ContextSanitizer.name(card.content.sender),
            ref = card.content.ref,
        )
    }

    private fun listOptions(card: ListCard): List<VisibleOption> = card.rows.map { row ->
        when (row) {
            is ListCardRow.Ref -> VisibleOption(row.ordinal, row.name, row.ref)
            is ListCardRow.Option -> VisibleOption(row.ordinal, row.text)
        }
    }

    private fun confirmationOptions(card: ConfirmationCard): List<VisibleOption> {
        val ref = (card.target as? ActionTarget.Entity)?.ref
        return card.buttons.mapNotNull { button ->
            val number = (button.action as? ConfirmationAction.Confirm)?.numberIndex ?: return@mapNotNull null
            VisibleOption(number, button.label, ref)
        }
    }
}
