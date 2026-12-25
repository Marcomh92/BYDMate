package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolResult

/**
 * Keys of the per-turn [ToolContext] attachments the card tools read (Section 4.6).
 *
 * The TurnRunner attaches the conversation's card stager under [CARDS] when it builds the turn's
 * context. The entity store comes either from the direct [ENTITIES] attachment or from the turn's
 * capability scope, which the harness attaches for the capability tools; [entityStore] resolves
 * both.
 */
object CardAttachments {
    /** Optional direct attachment of the conversation's [EntityStore] under `"entities"`. */
    const val ENTITIES: String = "entities"

    /** Attachment of the conversation's [CardStager] under `"cards"`. */
    const val CARDS: String = "cards"
}

/**
 * The conversation's entity store for this turn: the [CardAttachments.ENTITIES] attachment when
 * the TurnRunner attaches it directly, otherwise the store of the turn's capability scope
 * ([capabilityScope]). Null when neither is attached.
 */
fun ToolContext.entityStore(): EntityStore? =
    attachment(CardAttachments.ENTITIES, EntityStore::class.java) ?: capabilityScope()?.entities

/** The card stager attached to this turn's context, or null when none is attached. */
fun ToolContext.cardStager(): CardStager? = attachment(CardAttachments.CARDS, CardStager::class.java)

/**
 * Whether cards are on (`assistant_cards`, Section 4.20); the card tools report unavailable when
 * cards are off (Section 4.7). The TurnRunner also passes the same setting as `cardsEnabled` on the
 * turn's [ToolContext] and its `ToolSelection`, which hide [com.bydmate.app.assistant.tools.ToolRisk.UI]
 * tools at the registry and executor.
 */
fun interface CardAvailability {
    /** True when cards are on and the card tools may be offered. */
    fun isEnabled(): Boolean

    companion object {
        /** Cards always on; the default when no settings provider is wired. */
        val AlwaysOn: CardAvailability = CardAvailability { true }
    }
}

/**
 * Per-conversation card state shared by the card tools, [DefaultCardPolicy] and the TurnRunner
 * (Section 4.11).
 *
 * Allocates harness card ids `k<n>` monotonically (card ids are not entity refs; Section 4.8) and
 * records what the card tools did during the current turn: whether the agent called a card tool,
 * the cards it staged, whether `close_card` asked to close the visible card, and whether the
 * automatic default card is suppressed. The TurnRunner creates one instance per conversation,
 * attaches it to each turn's [ToolContext] under [CardAttachments.CARDS], calls [startTurn] when a
 * turn begins, and after the turn reads [stagedCards], [isCloseRequested] and
 * [isDefaultCardSuppressed].
 */
@Suppress("TooManyFunctions") // one small record or read per card fact of the turn
class CardStager private constructor(private var nextCardNumber: Int) {
    constructor() : this(nextCardNumber = 1)

    private var staged: MutableList<CardSpec> = ArrayList()
    private var cardToolCalled = false
    private var closeRequested = false
    private var defaultSuppressed = false

    /** Resets the per-turn records at the start of a turn; the card id sequence keeps advancing. */
    @Synchronized
    fun startTurn() {
        staged = ArrayList()
        cardToolCalled = false
        closeRequested = false
        defaultSuppressed = false
    }

    /** The stager of the next conversation: its card ids go on from here, as an old card may still show. */
    @Synchronized
    fun successor(): CardStager = CardStager(nextCardNumber)

    /** Allocates the next card id `k<n>`; ids are never reused, not even by a later conversation. */
    @Synchronized
    fun nextCardId(): String = "k${nextCardNumber++}"

    /** Records that the agent called a card tool this turn, even when the call then failed. */
    @Synchronized
    fun recordCardToolCall() {
        cardToolCalled = true
    }

    /** Records a validated card staged by a card tool this turn, in staging order. */
    @Synchronized
    fun stage(card: CardSpec) {
        cardToolCalled = true
        staged.add(card)
    }

    /**
     * Records `close_card`: the default-card policy skips this turn's automatic card, and a close
     * is requested at the turn's reply unless the card was [appliedNow] closed and no card staged
     * earlier in this turn is still waiting to show.
     */
    @Synchronized
    fun closeVisibleCard(appliedNow: Boolean = false) {
        cardToolCalled = true
        defaultSuppressed = true
        if (!appliedNow || staged.isNotEmpty()) closeRequested = true
    }

    /** Skips this turn's automatic card; cards the agent stages itself are unaffected. */
    @Synchronized
    fun suppressDefaultCard() {
        defaultSuppressed = true
    }

    /** Cards staged by card tools in this turn, in staging order. */
    @Synchronized
    fun stagedCards(): List<CardSpec> = staged.toList()

    /** True when the agent called any card tool this turn. */
    @Synchronized
    fun isCardToolCalled(): Boolean = cardToolCalled

    /** True when a `close_card` of this turn still has to be applied at the reply. */
    @Synchronized
    fun isCloseRequested(): Boolean = closeRequested

    /** True when `close_card` or an action that closed the card suppressed this turn's default card. */
    @Synchronized
    fun isDefaultCardSuppressed(): Boolean = defaultSuppressed
}

/**
 * Validates [card], stages it on [stager] and builds the `staged` tool result
 * (`{"ok":true,"status":"staged","card":"k<n>","warnings":[...],"hint"?}`; `warnings` is present
 * only when text was shortened, `hint` only when [hint] is non-blank). An invalid card fails with
 * `invalid_args` and [CardValidation.Invalid.hint]; [hint] is not attached to that failure.
 * [extraWarnings] (emitted when a tool restored text that the argument validator cut) come first,
 * then the validator's warnings, with duplicates removed.
 */
internal fun stageCard(
    card: CardSpec,
    stager: CardStager,
    status: Enum<*>,
    extraWarnings: List<String> = emptyList(),
    hint: String? = null,
): ToolResult = when (val validation = CardValidator.validate(card)) {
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

/**
 * Restores an ellipsis on a value that the tool argument validator shortened to its schema limit
 * (the framework cuts without adding one). When [wasCut] is true, records [warning] and replaces
 * the last character of [text] with an ellipsis, which matches [CardValidator.ellipsize] on the
 * original text; when the cut split a surrogate pair, both halves are dropped instead, so the
 * result is one character shorter.
 */
internal fun restoreTruncated(
    text: String,
    wasCut: Boolean,
    warnings: MutableCollection<String>,
    warning: String,
): String {
    if (!wasCut) return text
    warnings += warning
    return CardValidator.markTruncated(text)
}
