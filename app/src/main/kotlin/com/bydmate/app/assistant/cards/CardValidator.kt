package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.isRoutedPair
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.assistant.tools.ToolResult
import java.util.Locale

/** Outcome of [CardValidator.validate]: a normalized card with its warnings, or a structural hint. */
sealed interface CardValidation {
    /** The normalized card and the warnings of over-length text that was shortened. */
    data class Valid(val card: CardSpec, val warnings: List<String>) : CardValidation

    /** A structural error; [hint] names the problem for the model. */
    data class Invalid(val hint: String) : CardValidation
}

/**
 * Enforces the Section 4.11 glance budget and text limits on every [CardSpec] (AV-12).
 *
 * Over-length text is ellipsized to its limit and reported in [CardValidation.Valid.warnings]; the
 * non-list text budget (`title` + body, excluding buttons) is at most [MAX_NON_LIST_TEXT_CHARS]
 * characters: entity cards drop trailing secondary lines first and then shorten the primary line,
 * and confirmation cards shorten the target line. Blank primary and secondary lines of an entity
 * card are dropped first. Structural problems fail with a precise hint: a ref that does not match
 * the entity-card subject, too few or too many items, both metrics and
 * rows, blank titles or labels, or a broken confirmation button template. Entity existence ("refs
 * must exist") is checked by the caller against `EntityStore`. An optional `imageRef` on an
 * [EntityCard] or [InfoCard] must resolve in the [ImageRefStore] passed to [validate]; unknown
 * or URL-shaped values fail with `image ref not found`, and with no store passed every non-blank
 * ref fails closed the same way. Given the same store contents, validation is deterministic and
 * idempotent: validating a card that already passed changes nothing and reports no warnings (a
 * ref whose entry was evicted or cleared fails on the next validation).
 */
@Suppress("TooManyFunctions") // shared limits/warnings and the four card validators
object CardValidator {
    /** Hint returned when a card's `imageRef` is unknown, malformed or URL-shaped. */
    const val INVALID_IMAGE_REF_HINT: String = "image ref not found"

    /** Maximum title length of every card. */
    const val MAX_TITLE_CHARS: Int = 28

    /** Maximum text length of a non-list card: title plus body lines/fields, excluding buttons. */
    const val MAX_NON_LIST_TEXT_CHARS: Int = 120

    /**
     * Maximum length of the structured target line of a v3 write confirmation card (Section 4.12):
     * a title token, a newline-delimited recipient/app/text or primary/detail lines. The view
     * shows the message text in at most three lines, so the line may run past the usual budget.
     */
    const val MAX_V3_TARGET_LINE_CHARS: Int = 360

    /** Maximum secondary lines of an entity card (one primary line is allowed in addition). */
    const val MAX_SECONDARY_LINES: Int = 2

    /** Minimum and maximum rows of a list card. */
    const val MIN_LIST_ROWS: Int = 2

    /** Maximum rows of a list card. */
    const val MAX_LIST_ROWS: Int = 4

    /** Maximum length of one list-card option text. */
    const val MAX_LIST_OPTION_CHARS: Int = 28

    /** Maximum metric tiles of an info card. */
    const val MAX_METRICS: Int = 3

    /** Limits of an info metric tile. */
    const val MAX_METRIC_LABEL_CHARS: Int = 14

    /** Limits of an info metric tile. */
    const val MAX_METRIC_VALUE_CHARS: Int = 8

    /** Limits of an info metric tile. */
    const val MAX_METRIC_UNIT_CHARS: Int = 5

    /** Maximum label/value rows of an info card. */
    const val MAX_INFO_ROWS: Int = 2

    /** Limits of an info label/value row. */
    const val MAX_ROW_LABEL_CHARS: Int = 14

    /** Limits of an info label/value row. */
    const val MAX_ROW_VALUE_CHARS: Int = 24

    /** Maximum say-buttons of an info card. */
    const val MAX_INFO_BUTTONS: Int = 3

    /** Maximum label length of any card button. */
    const val MAX_BUTTON_LABEL_CHARS: Int = 16

    /** Maximum length of an info-button `say` text. */
    const val MAX_BUTTON_SAY_CHARS: Int = 80

    /** Maximum buttons of an entity card (three contact calls plus Navigate). */
    const val MAX_ENTITY_BUTTONS: Int = 4

    /** Maximum number buttons of a confirmation card (Cancel comes in addition). */
    const val MAX_CONFIRM_BUTTONS: Int = 3

    /** Warning added when a title was shortened. */
    const val WARNING_TITLE: String = "title shortened"

    /** Warning added when body text was shortened to fit the non-list budget. */
    const val WARNING_TEXT: String = "text shortened"

    /** Warning added when a list option text was shortened. */
    const val WARNING_OPTION: String = "option shortened"

    /** Warning added when a metric tile's text was shortened. */
    const val WARNING_METRIC: String = "metric shortened"

    /** Warning added when a label/value row's text was shortened. */
    const val WARNING_ROW: String = "row shortened"

    /** Warning added when a button label was shortened. */
    const val WARNING_BUTTON_LABEL: String = "button label shortened"

    /** Warning added when a button `say` text was shortened. */
    const val WARNING_BUTTON_SAY: String = "button say shortened"

    /**
     * Returns [text] unchanged when it is at most [maxChars] long; otherwise returns at most
     * [maxChars] characters ending in an ellipsis (`…`). A surrogate pair is never split: when
     * the cut would leave a lone high surrogate, that half is dropped too, so the result is one
     * character shorter.
     */
    fun ellipsize(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return ELLIPSIS.take(maxChars.coerceAtLeast(0))
        val head = text.take(maxChars - 1)
        return (if (head.last().isHighSurrogate()) head.dropLast(1) else head) + ELLIPSIS
    }

    /**
     * Turns a value that the tool argument validator cut at its schema limit into the ellipsized
     * form [ellipsize] would have produced on the original text: the last character of [text] is
     * replaced with an ellipsis. When the cut kept a surrogate pair and the last character is a
     * low surrogate, both halves are dropped instead, so the result is one character shorter than
     * the limit. Returns [text] unchanged when it is empty.
     */
    fun markTruncated(text: String): String = when {
        text.isEmpty() -> text
        text.last().isLowSurrogate() && text.length >= 2 && text[text.length - 2].isHighSurrogate() ->
            text.dropLast(2) + ELLIPSIS
        else -> text.dropLast(1) + ELLIPSIS
    }

    /**
     * Validates and normalizes [card], returning the normalized card with warnings or a hint.
     *
     * [imageRefs] resolves an optional `imageRef` carried by an [EntityCard] or [InfoCard]; an
     * unknown or URL-shaped ref fails with [INVALID_IMAGE_REF_HINT], and a blank ref normalizes
     * to null. Without [imageRefs] any non-blank ref fails closed with the same hint.
     */
    fun validate(card: CardSpec, imageRefs: ImageRefStore? = null): CardValidation = when (card) {
        is EntityCard -> validateEntity(card, imageRefs)
        is ListCard -> validateList(card)
        is InfoCard -> validateInfo(card, imageRefs)
        is ConfirmationCard -> validateConfirmation(card)
        // App-composed, and message text is shown in full: no glance budget applies.
        is MessageCard -> CardValidation.Valid(card, emptyList())
    }

    /**
     * Returns [INVALID_IMAGE_REF_HINT] when [raw] is a non-blank value that is not a ref
     * registered in [imageRefs] (URL-shaped values and unknown refs fail, as does any non-blank
     * ref with no store), or null when [raw] is blank or valid. Tools use it to fail fast before
     * building or upgrading the rest of a card.
     */
    fun imageRefError(raw: String?, imageRefs: ImageRefStore?): String? =
        when (checkImageRef(raw, imageRefs)) {
            ImageRefCheck.Rejected -> INVALID_IMAGE_REF_HINT
            is ImageRefCheck.Accepted -> null
        }

    private fun validateEntity(card: EntityCard, imageRefs: ImageRefStore?): CardValidation {
        val imageRef = when (val check = checkImageRef(card.imageRef, imageRefs)) {
            ImageRefCheck.Rejected -> return CardValidation.Invalid(INVALID_IMAGE_REF_HINT)
            is ImageRefCheck.Accepted -> check.ref
        }
        val cleaned = card.copy(
            primaryLine = card.primaryLine?.takeIf { it.isNotBlank() },
            secondaryLines = card.secondaryLines.filter { it.isNotBlank() },
            imageRef = imageRef,
        )
        val structural = entityStructureError(cleaned)
        if (structural != null) return CardValidation.Invalid(structural)
        val warnings = linkedSetOf<String>()
        val title = fit(cleaned.title, MAX_TITLE_CHARS, warnings, WARNING_TITLE)
        val buttons = cleaned.buttons.map { button ->
            button.copy(label = fit(button.label, MAX_BUTTON_LABEL_CHARS, warnings, WARNING_BUTTON_LABEL))
        }
        val lines = fitEntityLines(title, cleaned.primaryLine, cleaned.secondaryLines, warnings)
        val normalized = cleaned.copy(
            title = title,
            primaryLine = lines.primary,
            secondaryLines = lines.secondary,
            buttons = buttons,
        )
        return CardValidation.Valid(normalized, warnings.toList())
    }

    private fun validateList(card: ListCard): CardValidation {
        val structural = listStructureError(card)
        if (structural != null) return CardValidation.Invalid(structural)
        val warnings = linkedSetOf<String>()
        val title = fit(card.title, MAX_TITLE_CHARS, warnings, WARNING_TITLE)
        val rows = card.rows.map { row ->
            when (row) {
                is ListCardRow.Ref -> row
                is ListCardRow.Option ->
                    row.copy(text = fit(row.text, MAX_LIST_OPTION_CHARS, warnings, WARNING_OPTION))
            }
        }
        return CardValidation.Valid(card.copy(title = title, rows = rows), warnings.toList())
    }

    private fun validateInfo(card: InfoCard, imageRefs: ImageRefStore?): CardValidation {
        val imageRef = when (val check = checkImageRef(card.imageRef, imageRefs)) {
            ImageRefCheck.Rejected -> return CardValidation.Invalid(INVALID_IMAGE_REF_HINT)
            is ImageRefCheck.Accepted -> check.ref
        }
        val structural = infoStructureError(card)
        if (structural != null) return CardValidation.Invalid(structural)
        val warnings = linkedSetOf<String>()
        val title = fit(card.title, MAX_TITLE_CHARS, warnings, WARNING_TITLE)
        val metrics = card.metrics.map { metric ->
            InfoMetric(
                label = fit(metric.label, MAX_METRIC_LABEL_CHARS, warnings, WARNING_METRIC),
                value = fit(metric.value, MAX_METRIC_VALUE_CHARS, warnings, WARNING_METRIC),
                unit = metric.unit?.let { fit(it, MAX_METRIC_UNIT_CHARS, warnings, WARNING_METRIC) },
                tone = metric.tone,
            )
        }
        val rows = card.rows.map { row ->
            InfoRow(
                label = fit(row.label, MAX_ROW_LABEL_CHARS, warnings, WARNING_ROW),
                value = fit(row.value, MAX_ROW_VALUE_CHARS, warnings, WARNING_ROW),
            )
        }
        val buttons = card.buttons.map { button ->
            InfoCardButton(
                label = fit(button.label, MAX_BUTTON_LABEL_CHARS, warnings, WARNING_BUTTON_LABEL),
                say = fit(button.say, MAX_BUTTON_SAY_CHARS, warnings, WARNING_BUTTON_SAY),
            )
        }
        val normalized = card.copy(
            title = title,
            metrics = metrics,
            rows = rows,
            buttons = buttons,
            imageRef = imageRef,
        )
        return CardValidation.Valid(normalized, warnings.toList())
    }

    private fun validateConfirmation(card: ConfirmationCard): CardValidation {
        val structural = confirmationStructureError(card)
        if (structural != null) return CardValidation.Invalid(structural)
        val warnings = linkedSetOf<String>()
        val title = fit(card.title, MAX_TITLE_CHARS, warnings, WARNING_TITLE)
        val buttons = card.buttons.map { button ->
            button.copy(label = fit(button.label, MAX_BUTTON_LABEL_CHARS, warnings, WARNING_BUTTON_LABEL))
        }
        val targetLine = card.targetLine?.let { line ->
            // A v3 write card's target line is structured (newline-delimited protocol lines for the
            // Section 4.12 templates) and has its own budget; a v2 line fits title + target in one
            // non-list text budget.
            val budget = if (card.action.isV3Write) MAX_V3_TARGET_LINE_CHARS else MAX_NON_LIST_TEXT_CHARS - title.length
            if (line.length <= budget) {
                line
            } else {
                warnings += WARNING_TEXT
                ellipsize(line, budget)
            }
        }
        return CardValidation.Valid(card.copy(title = title, targetLine = targetLine, buttons = buttons), warnings.toList())
    }

    /**
     * Checks a card's optional `imageRef`: blank normalizes to null, while a non-blank value
     * must be an opaque ref registered in [imageRefs]. URL-shaped values and unknown refs (or
     * any non-blank ref without a store) are rejected.
     */
    private fun checkImageRef(raw: String?, imageRefs: ImageRefStore?): ImageRefCheck {
        val ref = raw?.trim().orEmpty()
        if (ref.isEmpty()) return ImageRefCheck.Accepted(null)
        if (ref.contains("://") || ref.startsWith("data:", ignoreCase = true)) return ImageRefCheck.Rejected
        val entry = imageRefs?.resolve(ref) ?: return ImageRefCheck.Rejected
        return ImageRefCheck.Accepted(entry.ref)
    }
}

private sealed interface ImageRefCheck {
    data class Accepted(val ref: String?) : ImageRefCheck

    data object Rejected : ImageRefCheck
}

/**
 * Validates [card] against [imageRefs], stages the normalized card on [stager] and builds the
 * `staged` tool result (`{"ok":true,"status":"staged","card":"k<n>","warnings":[...],"hint"?}`),
 * exactly like [stageCard] but resolving the card's optional `imageRef` through [imageRefs].
 * An invalid card fails with `invalid_args` and the validator's hint; [extraWarnings] (emitted
 * when a tool restored text the argument validator cut) come first, then the validator's
 * warnings, duplicates removed; [hint] is attached only to a success result.
 */
@Suppress("LongParameterList") // mirrors stageCard plus the image store the ref resolves against
internal fun stageCardWithImageRefs(
    card: CardSpec,
    stager: CardStager,
    status: Enum<*>,
    imageRefs: ImageRefStore,
    extraWarnings: List<String> = emptyList(),
    hint: String? = null,
): ToolResult = when (val validation = CardValidator.validate(card, imageRefs)) {
    is CardValidation.Invalid -> ToolResult.invalidArgs(validation.hint)
    is CardValidation.Valid -> {
        stager.stage(validation.card)
        val warnings = (extraWarnings + validation.warnings).distinct()
        ToolResult.ok(
            status,
            "card" to validation.card.id,
            "warnings" to warnings.takeIf { it.isNotEmpty() },
            hint = hint,
        )
    }
}

private const val ELLIPSIS = "…"

private data class EntityLines(val primary: String?, val secondary: List<String>)

private fun fit(text: String, maxChars: Int, warnings: MutableSet<String>, warning: String): String {
    if (text.length <= maxChars) return text
    warnings += warning
    return CardValidator.ellipsize(text, maxChars)
}

private fun refMatchesSubject(subject: EntityCardSubject, ref: EntityRef): Boolean = when (subject) {
    EntityCardSubject.PLACE, EntityCardSubject.CHARGER -> ref.kind == EntityKind.PLACE
    EntityCardSubject.CONTACT -> ref.kind == EntityKind.CONTACT
    EntityCardSubject.WEATHER -> ref.kind == EntityKind.WEATHER
    EntityCardSubject.ROUTE -> ref.isRoute
    EntityCardSubject.EVENT -> ref.kind == EntityKind.EVENT
    EntityCardSubject.REMINDER -> ref.kind == EntityKind.REMINDER
}

private fun entityStructureError(card: EntityCard): String? {
    if (!refMatchesSubject(card.subject, card.ref)) {
        return "An entity card for ${card.subject.name.lowercase(Locale.ROOT)} cannot use ref ${card.ref.value}."
    }
    if (card.title.isBlank()) return "An entity card needs a non-blank title."
    if (card.secondaryLines.size > CardValidator.MAX_SECONDARY_LINES) {
        return "An entity card allows at most ${CardValidator.MAX_SECONDARY_LINES} secondary lines."
    }
    if (card.buttons.size > CardValidator.MAX_ENTITY_BUTTONS) {
        return "An entity card allows at most ${CardValidator.MAX_ENTITY_BUTTONS} buttons."
    }
    if (card.buttons.any { it.label.isBlank() }) return "Button labels must not be blank."
    return null
}

private fun listStructureError(card: ListCard): String? {
    if (card.title.isBlank()) return "A list card needs a non-blank title."
    if (card.rows.size < CardValidator.MIN_LIST_ROWS) {
        return "A list card needs at least ${CardValidator.MIN_LIST_ROWS} rows."
    }
    if (card.rows.size > CardValidator.MAX_LIST_ROWS) {
        return "A list card allows at most ${CardValidator.MAX_LIST_ROWS} rows."
    }
    for ((index, row) in card.rows.withIndex()) {
        if (row.ordinal != index + 1) {
            return "List rows must be numbered 1 to ${card.rows.size} in order."
        }
        val blank = when (row) {
            is ListCardRow.Ref -> row.name.isBlank()
            is ListCardRow.Option -> row.text.isBlank()
        }
        if (blank) return "List row ${row.ordinal} must not be blank."
    }
    return null
}

private fun infoStructureError(card: InfoCard): String? {
    if (card.title.isBlank()) return "An info card needs a non-blank title."
    if (card.metrics.isNotEmpty() && card.rows.isNotEmpty()) return "Provide metrics or rows, not both."
    if (card.metrics.size > CardValidator.MAX_METRICS) {
        return "An info card allows at most ${CardValidator.MAX_METRICS} metrics."
    }
    if (card.rows.size > CardValidator.MAX_INFO_ROWS) {
        return "An info card allows at most ${CardValidator.MAX_INFO_ROWS} rows."
    }
    if (card.buttons.size > CardValidator.MAX_INFO_BUTTONS) {
        return "An info card allows at most ${CardValidator.MAX_INFO_BUTTONS} buttons."
    }
    if (card.metrics.any { it.label.isBlank() || it.value.isBlank() }) {
        return "Metric labels and values must not be blank."
    }
    if (card.rows.any { it.label.isBlank() || it.value.isBlank() }) {
        return "Row labels and values must not be blank."
    }
    if (card.buttons.any { it.label.isBlank() || it.say.isBlank() }) {
        return "Button labels and say text must not be blank."
    }
    return null
}

private fun confirmationStructureError(card: ConfirmationCard): String? {
    if (card.title.isBlank()) return "A confirmation card needs a non-blank title."
    if (!isRoutedPair(card.action, card.target)) {
        return "A confirmation card needs a routed action and target pair."
    }
    if (card.buttons.isEmpty()) return "A confirmation card needs buttons."
    if (card.buttons.any { it.label.isBlank() }) return "Button labels must not be blank."
    val confirms = card.buttons.mapNotNull { it.action as? ConfirmationAction.Confirm }
    val cancels = card.buttons.count { it.action is ConfirmationAction.Cancel }
    if (confirms.isEmpty()) return "A confirmation card needs at least one confirm button."
    if (confirms.size > CardValidator.MAX_CONFIRM_BUTTONS) {
        return "A confirmation card allows at most ${CardValidator.MAX_CONFIRM_BUTTONS} number buttons."
    }
    if (cancels != 1) return "A confirmation card needs exactly one Cancel button."
    if (card.buttons.last().action !is ConfirmationAction.Cancel) {
        return "The Cancel button must be the last button."
    }
    if (confirms.any { it.numberIndex != null && it.numberIndex < 1 }) {
        return "Number buttons need a positive number index."
    }
    val indices = confirms.mapNotNull { it.numberIndex }
    if (indices.distinct().size != indices.size) {
        return "Number buttons must use distinct number indices."
    }
    return null
}

private fun fitEntityLines(
    title: String,
    primary: String?,
    secondary: List<String>,
    warnings: MutableSet<String>,
): EntityLines {
    val budget = CardValidator.MAX_NON_LIST_TEXT_CHARS - title.length
    val kept = secondary.toMutableList()
    var changed = false
    while (kept.isNotEmpty() && bodyLength(primary, kept) > budget) {
        kept.removeAt(kept.lastIndex)
        changed = true
    }
    var fittedPrimary = primary
    if (fittedPrimary != null && bodyLength(fittedPrimary, kept) > budget) {
        val room = budget - kept.sumOf { it.length }
        fittedPrimary = CardValidator.ellipsize(fittedPrimary, room.coerceAtLeast(1))
        changed = true
    }
    if (changed) warnings += CardValidator.WARNING_TEXT
    return EntityLines(fittedPrimary, kept.toList())
}

private fun bodyLength(primary: String?, secondary: List<String>): Int =
    primary.orEmpty().length + secondary.sumOf { it.length }
