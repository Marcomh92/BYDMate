package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef

/** Kind of the single visible card; one card window serves all surfaces (Section 4.10). */
enum class VisibleCardKind(val wire: String) {
    /** An entity card for a place, charger, contact, weather report or the active route. */
    ENTITY("entity"),

    /** A list card with 2-4 numbered options; its title is the question the driver answers. */
    LIST("list"),

    /** A composed info card with metrics or rows and say-buttons. */
    INFO("info"),

    /** A system confirmation card staged by the sensitive-action gate. */
    CONFIRMATION("confirmation"),
}

/** One row of a visible list card, or one button of a confirmation card: its 1-based [ordinal], [label] and optional entity [ref]. */
data class VisibleOption(val ordinal: Int, val label: String, val ref: EntityRef? = null)

/**
 * The single card currently visible on screen (Sections 4.5, 4.10; AV-03).
 *
 * @property id Card id: harness cards use `k<n>`; system confirmation surfaces registered by
 *   [SystemConfirmationSurfaces] use their own reserved non-harness `confirm-overlay#<n>` id,
 *   never a `k<n>`, so they cannot collide with or be addressed as harness cards. Not an entity
 *   ref.
 * @property kind Which card template is shown.
 * @property title The card heading (for a list, the question the driver answers).
 * @property ref The entity shown on an entity card; null for list, info and confirmation cards.
 * @property options Numbered rows of a list card (entity refs or plain texts) or the number buttons of a confirmation card.
 */
data class VisibleCard(
    val id: String,
    val kind: VisibleCardKind,
    val title: String? = null,
    val ref: EntityRef? = null,
    val options: List<VisibleOption> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "card id must not be blank" }
        require(kind != VisibleCardKind.ENTITY || ref != null) { "an entity card requires a ref" }
    }

    /**
     * The card's kind tag used in event lines and `<context screen>`: `<kind> <ref>` for an
     * entity card (`place p2`, or `route` for the reserved route ref), else `list`, `info` or
     * `confirmation`.
     */
    fun tag(): String = when (kind) {
        VisibleCardKind.ENTITY -> {
            val entity = ref
            if (entity == null || entity.isRoute) "route" else "${entityKindWire(entity.kind)} ${entity.value}"
        }
        else -> kind.wire
    }

    /**
     * The `<context screen>` value (Appendix B), e.g. `k5 list 'Which one?' 1=p4 Damrak, 2=p5
     * Centraal, 3=p6 Rokin`, `k2 place p2 'Albert Heijn Damrak'` or `k4 confirmation 'Call Anna?'`.
     */
    fun toScreenText(): String = buildString {
        append(id).append(' ').append(tag())
        val heading = title?.let(::oneLine)?.takeIf { it.isNotEmpty() }
        if (heading != null) append(" '").append(heading).append('\'')
        if (options.isNotEmpty()) {
            append(' ').append(options.joinToString(", ") { option -> optionText(option) })
        }
    }

    /**
     * The visible list rows' 1-based ordinal -> entity ref map; empty for cards that are not a
     * list and for options without refs (Section 4.5). A confirmation card's number buttons can
     * carry refs but are not a list.
     */
    fun listOrdinals(): Map<Int, EntityRef> =
        if (kind != VisibleCardKind.LIST) {
            emptyMap()
        } else {
            options.mapNotNull { option -> option.ref?.let { option.ordinal to it } }.toMap()
        }

    private fun optionText(option: VisibleOption): String {
        val label = oneLine(option.label)
        val ref = option.ref
        return when {
            ref != null && label.isNotEmpty() -> "${option.ordinal}=${ref.value} $label"
            ref != null -> "${option.ordinal}=${ref.value}"
            else -> "${option.ordinal}=$label"
        }
    }
}

/**
 * Port to the screen the driver sees (Section 4.2, 4.5, 4.10); implemented by the Stage
 * (`assistant/stage`, P2-U2) and by `FakeScreen` in the test kit.
 */
interface ScreenState {
    /** The single card currently visible, or null when the screen is clear. */
    fun visibleCard(): VisibleCard?

    /**
     * Returns and clears the model-facing events produced by surface transitions since the last
     * drain (AV-03). [ConversationStore] moves them into the live conversation's event queue;
     * an implementation may return already formatted lines from `ConversationEvents`.
     */
    fun drainEvents(): List<ConversationEvent>

    /**
     * True while a visible list or confirmation card suspends conversation idle expiry
     * (Sections 4.3, 4.14). The default derives the answer from [visibleCard].
     */
    fun isIdleExpirySuspended(): Boolean =
        visibleCard()?.kind.let { it == VisibleCardKind.LIST || it == VisibleCardKind.CONFIRMATION }

    /** The visible list rows' 1-based ordinal -> entity ref map; empty unless a list card is visible. */
    fun visibleListOrdinals(): Map<Int, EntityRef> = visibleCard()?.listOrdinals().orEmpty()
}

/** Lower-case entity kind as used in model-facing screen and event text. */
internal fun entityKindWire(kind: EntityKind?): String = when (kind) {
    EntityKind.PLACE -> "place"
    EntityKind.CONTACT -> "contact"
    EntityKind.ADDRESS -> "address"
    EntityKind.WEATHER -> "weather"
    null -> "route"
}

private val WHITESPACE = Regex("\\s+")

private fun oneLine(text: String): String = text.replace(WHITESPACE, " ").trim()
