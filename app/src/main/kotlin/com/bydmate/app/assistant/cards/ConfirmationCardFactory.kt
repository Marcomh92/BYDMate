package com.bydmate.app.assistant.cards

import android.telephony.PhoneNumberUtils
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import java.util.Locale

/**
 * Builds the system confirmation card of a gate [Proposal] (Section 4.9).
 *
 * The confirmation card is a system template the agent cannot compose: its title, target line
 * and button labels come from the resource-backed [CardTextProvider], never from model text.
 * A `call` proposal renders the contact or place name in the title and the dialed string of the
 * stored number(s) — [dialString] formatted for display only, never a rewritten number — on the
 * card:
 * - a contact with several numbers becomes a choose-number card: one 1-based number button per
 *   number (at most [CardValidator.MAX_CONFIRM_BUTTONS]) plus Cancel; a number without a label
 *   falls back to its ordinal so the buttons stay distinct;
 * - every other call and every non-call action gets one confirm button plus Cancel; a place
 *   without a dialable phone falls back to the generic confirmation.
 * A dangerous vehicle command titles the card with the command subject (`sentry off`) and a
 * run button; `forget{all}` titles it "Erase all memory?" with an erase button; any other
 * non-call target uses the generic confirm template with the target name.
 *
 * The raw card is validated with [CardValidator] before it is returned, so the result always
 * fits the glance budget; an unknown entity or an invalid template yields null.
 */
@Suppress("TooManyFunctions") // card builders and their small formatting helpers
class ConfirmationCardFactory(private val text: CardTextProvider = EnglishCardText) {

    /**
     * The driver-facing subject name of [proposal]: the entity's name when the target is an
     * entity in [entities], otherwise the target description (`sentry off`, `doors unlock`,
     * `all memory`). Used on the card and in the confirmation event line.
     */
    fun nameFor(proposal: Proposal, entities: EntityStore): String {
        val ref = (proposal.target as? ActionTarget.Entity)?.ref
        val entity = ref?.let(entities::get)
        return if (entity != null) entityName(entity) else targetSubject(proposal.target, proposal.action)
    }

    /**
     * The action words of the model-facing event line (`confirmation for <action> <name>
     * cancelled|expired`): `call`, `vehicle command`, `forget`, `calendar write` or
     * `message write`. Never repeats the target name.
     */
    fun actionLabel(proposal: Proposal): String = when (proposal.action) {
        SensitiveActionKind.CALL -> "call"
        SensitiveActionKind.VEHICLE_COMMAND -> "vehicle command"
        SensitiveActionKind.FORGET_ALL -> "forget"
        SensitiveActionKind.CALENDAR_WRITE -> "calendar write"
        SensitiveActionKind.MESSAGE_WRITE -> "message write"
    }

    /**
     * Builds and validates the confirmation card [id] for [proposal] over [entities], or null
     * when the target entity is unknown or the template fails [CardValidator].
     */
    fun card(id: String, proposal: Proposal, entities: EntityStore): ConfirmationCard? {
        val raw = rawCard(id, proposal, entities) ?: return null
        return when (val validated = CardValidator.validate(raw)) {
            is CardValidation.Valid -> validated.card as ConfirmationCard
            is CardValidation.Invalid -> null
        }
    }

    private fun rawCard(id: String, proposal: Proposal, entities: EntityStore): ConfirmationCard? {
        val target = proposal.target
        if (proposal.action == SensitiveActionKind.CALL) {
            if (target !is ActionTarget.Entity) return null
            val entity = entities.get(target.ref) ?: return null
            return when (entity) {
                is Entity.Contact -> contactCallCard(id, proposal, entity)
                is Entity.Place -> placeCallCard(id, proposal, entity)
                else -> genericCard(id, proposal, entityName(entity))
            }
        }
        return when (target) {
            is ActionTarget.Entity -> entities.get(target.ref)?.let { entity ->
                genericCard(id, proposal, entityName(entity))
            }
            is ActionTarget.VehicleCommand -> commandCard(id, proposal, target)
            ActionTarget.ForgetAll -> forgetCard(id, proposal)
            is ActionTarget.CalendarWrite, is ActionTarget.MessageWrite ->
                genericCard(id, proposal, targetSubject(target, proposal.action))
        }
    }

    private fun contactCallCard(id: String, proposal: Proposal, contact: Entity.Contact): ConfirmationCard {
        val name = contact.name
        val cancel = cancelButton()
        val title = text.confirmationCallTitle(name)
        if (contact.numbers.size <= 1) {
            val number = contact.numbers.firstOrNull()
            val targetLine = number?.let { text.confirmationTarget(name, it.label, formatNumber(it.number)) } ?: name
            val confirm = ConfirmationCardButton(confirmLabel(number?.label), ConfirmationAction.Confirm())
            return ConfirmationCard(id, title, targetLine, listOf(confirm, cancel), proposal.action, proposal.target)
        }
        val shown = contact.numbers.take(CardValidator.MAX_CONFIRM_BUTTONS)
        val buttons = shown.mapIndexed { index, number ->
            ConfirmationCardButton(
                confirmLabel(number.label, fallbackOrdinal = index + 1),
                ConfirmationAction.Confirm(numberIndex = index + 1),
            )
        } + cancel
        return ConfirmationCard(
            id = id,
            title = title,
            targetLine = chooseNumberLine(shown),
            buttons = buttons,
            action = proposal.action,
            target = proposal.target,
        )
    }

    private fun placeCallCard(id: String, proposal: Proposal, place: Entity.Place): ConfirmationCard? {
        val phone = place.phone?.trim().orEmpty()
        if (dialString(phone) == null) return genericCard(id, proposal, place.name)
        return ConfirmationCard(
            id = id,
            title = text.confirmationCallTitle(place.name),
            targetLine = text.confirmationTarget(place.name, null, formatNumber(phone)),
            buttons = listOf(ConfirmationCardButton(text.callButton(null), ConfirmationAction.Confirm()), cancelButton()),
            action = proposal.action,
            target = proposal.target,
        )
    }

    private fun commandCard(id: String, proposal: Proposal, target: ActionTarget.VehicleCommand): ConfirmationCard {
        val subject = text.confirmationVehicleSubject(target.command, target.value)
        return ConfirmationCard(
            id = id,
            title = text.confirmationVehicleTitle(subject),
            targetLine = null,
            buttons = listOf(
                ConfirmationCardButton(text.confirmationVehicleButton(), ConfirmationAction.Confirm()),
                cancelButton(),
            ),
            action = proposal.action,
            target = proposal.target,
        )
    }

    private fun forgetCard(id: String, proposal: Proposal): ConfirmationCard = ConfirmationCard(
        id = id,
        title = text.confirmationForgetTitle(),
        targetLine = null,
        buttons = listOf(
            ConfirmationCardButton(text.confirmationForgetButton(), ConfirmationAction.Confirm()),
            cancelButton(),
        ),
        action = proposal.action,
        target = proposal.target,
    )

    private fun genericCard(id: String, proposal: Proposal, name: String): ConfirmationCard = ConfirmationCard(
        id = id,
        title = text.confirmationGenericTitle(name),
        targetLine = null,
        buttons = listOf(
            ConfirmationCardButton(text.confirmationConfirm(), ConfirmationAction.Confirm()),
            cancelButton(),
        ),
        action = proposal.action,
        target = proposal.target,
    )

    private fun cancelButton(): ConfirmationCardButton =
        ConfirmationCardButton(text.confirmationCancel(), ConfirmationAction.Cancel)

    private fun confirmLabel(numberLabel: String?, fallbackOrdinal: Int = 0): String {
        val label = numberLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackOrdinal.takeIf { it > 0 }?.toString()
        return text.callButton(label)
    }

    private fun chooseNumberLine(numbers: List<Entity.ContactNumber>): String =
        numbers.joinToString(" · ") { number ->
            val label = number.label?.trim().orEmpty()
            val formatted = formatNumber(number.number)
            if (label.isEmpty()) formatted else "$label $formatted"
        }

    private fun targetSubject(target: ActionTarget, action: SensitiveActionKind): String = when (target) {
        is ActionTarget.Entity -> actionName(action)
        is ActionTarget.VehicleCommand -> subjectOf(target)
        ActionTarget.ForgetAll -> "all memory"
        is ActionTarget.CalendarWrite -> target.key.trim().ifEmpty { actionName(action) }
        is ActionTarget.MessageWrite -> target.key.trim().ifEmpty { actionName(action) }
    }

    private fun subjectOf(target: ActionTarget.VehicleCommand): String {
        val command = target.command.replace('_', ' ').trim()
        val value = target.value?.trim().orEmpty()
        return listOf(command, value).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun entityName(entity: Entity): String = when (entity) {
        is Entity.Contact -> entity.name
        is Entity.Place -> entity.name
        is Entity.Address -> entity.formatted
        is Entity.Weather -> entity.location
    }

    private fun actionName(action: SensitiveActionKind): String = action.wire.replace('_', ' ')
}

/**
 * Formats a raw stored phone number for the confirmation card from the exact string that will be
 * dialed ([dialString]), for display only, with the platform formatter
 * ([PhoneNumberUtils.formatNumber]) using the default country of [locale], so the number is
 * grouped the way the driver's language reads it (`+31612345678` -> `+31 6 12345678`). The
 * default [locale] is `Locale.getDefault()`, which the app sets to its active language, so
 * national numbers format with the app language's country.
 *
 * A dial code holding `*` or `#` is shown as the dialed string itself. When [raw] has no digits
 * the trimmed raw text is returned. On Android the platform formatter returns unparseable input
 * unchanged; it throws or returns blank only outside a real device (JVM unit-test stubs). In
 * that case the digits are grouped in threes keeping a leading `+`, so a number is never lost.
 */
internal fun formatNumber(raw: String, locale: Locale = Locale.getDefault()): String {
    val display = dialString(raw) ?: raw.trim()
    val digits = display.filter { it.isDigit() }
    if (digits.isEmpty()) return display
    if (display.any { it == '*' || it == '#' }) return display
    val platform = runCatching { PhoneNumberUtils.formatNumber(display, locale.country) }.getOrNull()
    if (!platform.isNullOrBlank()) return platform
    val prefix = if (display.startsWith("+")) "+" else ""
    return prefix + digits.chunked(NUMBER_GROUP_DIGITS).joinToString(" ")
}

/**
 * Card-package entry point for the dialable form of [raw]; delegates to the single shared rule
 * [com.bydmate.app.assistant.core.dialableNumber] so the `call` tool and the card builders cannot
 * drift apart.
 */
internal fun dialableNumber(raw: String?): String? = com.bydmate.app.assistant.core.dialableNumber(raw)

private const val NUMBER_GROUP_DIGITS = 3
