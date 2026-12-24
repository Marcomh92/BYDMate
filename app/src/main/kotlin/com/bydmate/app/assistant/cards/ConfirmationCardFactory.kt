package com.bydmate.app.assistant.cards

import android.telephony.PhoneNumberUtils
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.safety.isV3Write
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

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
 * A v3 write proposal ([SensitiveActionKind.isV3Write]: `calendar_change`, `reminders` and
 * `send_message`) renders the Section 4.12 system templates: the card title is the template
 * token (`@add_event`, `@move_event`, `@cancel_event`, `@save_reminder`, `@send_message`) and
 * the target line is newline-delimited content the view decodes
 * (`ui.assistant.ProposalCardTemplate`, `ui.assistant.proposalCardContent`):
 * - event templates: the event title, then the date and time and the place · calendar line;
 * - save reminder: the reminder text, then the trigger · where line;
 * - send message: the recipient (`group:<title>` for a group chat), the app (`sms` for SMS), then
 *   the outgoing text.
 * The content comes only from [Proposal.normalizedArguments] (JSON keys of [ProposalArguments])
 * — never model prose; the server-built [Proposal.summary] is the fallback when a field is
 * absent — and every field passes through [ProposalCardText] before the lines are joined:
 * single-line fields cannot carry newlines or control/format characters, so a crafted or
 * unusual name or model-supplied title cannot shift the protocol lines; names are capped at
 * [ContextSanitizer.MAX_NAME_CHARS] and titles at [ContextSanitizer.MAX_TITLE_CHARS]; the
 * send-message text keeps its intentional line breaks while each line is cleaned. A proposal
 * without a recipient, title or text has no card.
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
     * cancelled|expired`): `call`, `vehicle command`, `forget`, `calendar write`,
     * `message write` or `reminder write`. Never repeats the target name.
     */
    fun actionLabel(proposal: Proposal): String = when (proposal.action) {
        SensitiveActionKind.CALL -> "call"
        SensitiveActionKind.VEHICLE_COMMAND -> "vehicle command"
        SensitiveActionKind.FORGET_ALL -> "forget"
        SensitiveActionKind.CALENDAR_WRITE -> "calendar write"
        SensitiveActionKind.MESSAGE_WRITE -> "message write"
        SensitiveActionKind.REMINDER_WRITE -> "reminder write"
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
            is ActionTarget.CalendarWrite, is ActionTarget.MessageWrite, is ActionTarget.ReminderWrite ->
                v3Card(id, proposal)
        }
    }

    /**
     * Builds the Section 4.12 v3 write confirmation card for [proposal]: the template token as
     * the title and confirm-button label (the view resolves both from the token) over the
     * newline-delimited target line built from [Proposal.normalizedArguments]. Every single-line
     * field is sanitized by [ProposalCardText] before `joinToString("\n")`, so an embedded
     * newline or control/format character can never shift the protocol lines or inject a field.
     * Null when the action is not a v3 write or the normalized arguments lack the content the
     * template shows.
     */
    private fun v3Card(id: String, proposal: Proposal): ConfirmationCard? {
        if (!proposal.action.isV3Write) return null
        val args = parseArguments(proposal.normalizedArguments)
        val template = templateFor(proposal.action, args)
        val lines = if (proposal.action == SensitiveActionKind.MESSAGE_WRITE) {
            messageLines(args, proposal)
        } else {
            detailLines(proposal.action, args, proposal)
        }
        if (lines.isEmpty()) return null
        return ConfirmationCard(
            id = id,
            title = template,
            targetLine = lines.joinToString("\n"),
            buttons = listOf(
                ConfirmationCardButton(template, ConfirmationAction.Confirm()),
                cancelButton(),
            ),
            action = proposal.action,
            target = proposal.target,
        )
    }

    private fun templateFor(action: SensitiveActionKind, args: JSONObject): String = when (action) {
        SensitiveActionKind.MESSAGE_WRITE -> ProposalTokens.SEND_MESSAGE
        SensitiveActionKind.REMINDER_WRITE -> ProposalTokens.SAVE_REMINDER
        else -> when (args.optString(ProposalArguments.ACTION).trim().lowercase(Locale.ROOT)) {
            ProposalArguments.ACTION_UPDATE -> ProposalTokens.MOVE_EVENT
            ProposalArguments.ACTION_DELETE -> ProposalTokens.CANCEL_EVENT
            else -> ProposalTokens.ADD_EVENT
        }
    }

    /** Lines of the event and reminder templates: the primary text, then at most two detail lines. */
    private fun detailLines(action: SensitiveActionKind, args: JSONObject, proposal: Proposal): List<String> {
        val primary = primaryText(args, proposal) ?: return emptyList()
        val details = if (action == SensitiveActionKind.REMINDER_WRITE) {
            listOfNotNull(reminderLine(args))
        } else {
            listOfNotNull(eventWhenLine(args), joinParts(listOf(locationText(args), calendarText(args))))
        }
        return (listOf(primary) + details).take(MAX_V3_DETAIL_LINES)
    }

    private fun primaryText(args: JSONObject, proposal: Proposal): String? {
        val fromArgs = ProposalCardText.title(args.optString(ProposalArguments.TITLE))
            .ifEmpty { ProposalCardText.title(args.optString(ProposalArguments.TEXT)) }
        if (fromArgs.isNotEmpty()) return fromArgs
        return ProposalCardText.title(proposal.summary.orEmpty()).takeIf { it.isNotEmpty() }
    }

    private fun eventWhenLine(args: JSONObject): String? {
        val start = args.optLong(ProposalArguments.START_MS, Long.MIN_VALUE)
        if (start == Long.MIN_VALUE) return null
        val day = proposalDayFormat.format(Instant.ofEpochMilli(start))
        if (args.optBoolean(ProposalArguments.ALL_DAY, false)) return text.eventAllDayLine(day)
        val startTime = proposalTimeFormat.format(Instant.ofEpochMilli(start))
        val end = args.optLong(ProposalArguments.END_MS, Long.MIN_VALUE)
        if (end == Long.MIN_VALUE) return text.eventWhenLine(day, startTime)
        val endTime = proposalTimeFormat.format(Instant.ofEpochMilli(end))
        val sameDay = proposalDayFormat.format(Instant.ofEpochMilli(start)) ==
            proposalDayFormat.format(Instant.ofEpochMilli(end))
        val range = if (sameDay) "$startTime–$endTime" else "$startTime–${proposalDayFormat.format(Instant.ofEpochMilli(end))} $endTime"
        return text.eventWhenLine(day, range)
    }

    private fun locationText(args: JSONObject): String? =
        ProposalCardText.name(args.optString(ProposalArguments.LOCATION)).takeIf { it.isNotEmpty() }

    private fun calendarText(args: JSONObject): String? =
        ProposalCardText.name(args.optString(ProposalArguments.CALENDAR)).takeIf { it.isNotEmpty() }

    private fun reminderLine(args: JSONObject): String? {
        val trigger = ProposalCardText.name(args.optString(ProposalArguments.TRIGGER))
            .takeIf { it.isNotEmpty() }
            ?.replaceFirstChar { char -> char.titlecase(Locale.ROOT) }
        val where = ProposalCardText.name(args.optString(ProposalArguments.WHERE)).takeIf { it.isNotEmpty() }
        return joinParts(listOf(trigger, where))
    }

    /**
     * Lines of the send-message template: the sanitized recipient (or `group:<title>` for a
     * group), the sanitized app, then the text (empty when the recipient or text is missing).
     * The text keeps its intentional line breaks; control and format characters are stripped
     * from each line by [ProposalCardText].
     */
    private fun messageLines(args: JSONObject, proposal: Proposal): List<String> {
        val group = ProposalCardText.name(args.optString(ProposalArguments.GROUP))
        val recipient = if (group.isNotEmpty()) {
            PROPOSAL_GROUP_TOKEN_PREFIX + group
        } else {
            ProposalCardText.name(args.optString(ProposalArguments.RECIPIENT))
                .ifEmpty { ProposalCardText.name(proposal.summary.orEmpty()) }
        }
        if (recipient.isEmpty()) return emptyList()
        val app = ProposalCardText.name(args.optString(ProposalArguments.APP))
        val messageText = ProposalCardText.messageBody(args.optString(ProposalArguments.TEXT))
        if (messageText.isEmpty()) return emptyList()
        return listOf(recipient, app, messageText)
    }

    private fun parseArguments(raw: String?): JSONObject {
        if (raw.isNullOrBlank()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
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
        is ActionTarget.ReminderWrite -> target.key.trim().ifEmpty { actionName(action) }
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
        is Entity.Event -> entity.title
        is Entity.Reminder -> entity.text
        is Entity.Thread -> entity.sender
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

/** First line of the send-message target line that marks a group chat (`group:<title>`). */
private const val PROPOSAL_GROUP_TOKEN_PREFIX = "group:"

/** Maximum lines of an event or reminder confirmation target line: primary line plus two details. */
private const val MAX_V3_DETAIL_LINES = 3

private val proposalDayFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH).withZone(ZoneId.systemDefault())
private val proposalTimeFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).withZone(ZoneId.systemDefault())

/**
 * Template tokens of the v3 write confirmation cards, passed in [ConfirmationCard.title] and
 * resolved by `ui.assistant.ProposalCardTemplate` (`ProposalCardTemplate.token`). A string copy
 * keeps the cards package free of the UI dependency.
 */
private object ProposalTokens {
    const val ADD_EVENT = "@add_event"
    const val MOVE_EVENT = "@move_event"
    const val CANCEL_EVENT = "@cancel_event"
    const val SAVE_REMINDER = "@save_reminder"
    const val SEND_MESSAGE = "@send_message"
}

/**
 * Sanitizes and caps every v3 confirmation-card field before it is joined into the
 * newline-delimited target line that `ui.assistant.proposalCardContent` splits on `\n`
 * (Section 4.10 item 15). Single-line fields use [ContextSanitizer.name] (40) or
 * [ContextSanitizer.title] (60), so a newline, control or format character in a model-supplied
 * field or a phone-supplied name can never shift the protocol lines. The send-message body
 * keeps its intentional line breaks: each line is cleaned the same way and blank lines are
 * dropped.
 */
private object ProposalCardText {
    fun name(raw: String): String = ContextSanitizer.name(raw)

    fun title(raw: String): String = ContextSanitizer.title(raw)

    /** Cleans a multi-line message body into one sanitized line per non-empty source line. */
    fun messageBody(raw: String): String =
        raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { line -> ContextSanitizer.clean(line, CardValidator.MAX_V3_TARGET_LINE_CHARS) }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
}

private fun joinParts(parts: List<String?>): String? {
    val present = parts.filterNot { it.isNullOrBlank() }
    return present.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
