package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.core.VisibleCardKind

/** Why the Stage dropped a staged card that never became visible (Section 4.10). */
enum class SurfaceDropReason(val wire: String) {
    /** A newer card requested at the same anchor took its place. */
    SUPERSEDED("superseded"),

    /** An interruption or session end dropped the turn's staged surfaces; the visible card stays. */
    INTERRUPTED("interrupted"),

    /** Cards are off: the card is not presented (a list's options are spoken instead). */
    CARDS_OFF("cards_off"),

    /** A newer turn started before the surface became due. */
    TURN_STARTED("turn_started"),

    /**
     * The card never became visible: the card surface refused it synchronously (no known anchor,
     * no room below the anchor, the overlay permission is missing, or an inline main-thread
     * attach failed), reported the accepted show as failed to attach ([CardSurfaceEvent.AttachFailed]),
     * or the Stage dropped the pending card before it attached (its countdown expired, a newer
     * card superseded it, it was closed or the session ended).
     */
    NOT_SHOWN("not_shown"),
}

/**
 * One card transition of the Stage (Sections 4.10, 4.11).
 *
 * Every transition updates the Stage's `ScreenState` view; the model-facing event lines
 * (Appendix B) are queued separately and returned by `ScreenState.drainEvents()`. `shown` and
 * `replaced` reach the conversation only through `TurnTrace` (Section 4.11).
 *
 * P2-U4 observes these events through `Stage(onSurfaceEvent = ...)` to record presentations in
 * `PresentationLog`, to mark confirmation proposals shown when their card becomes visible and to
 * settle the gate when a confirmation card closes or expires. The observer is called from the
 * Stage's thread while the Stage holds its lock: it must not block and must not call back into the
 * Stage.
 */
sealed interface SurfaceEvent {
    /** Card id `k<n>` the transition concerns. */
    val cardId: String

    /** Wall-clock time of the transition in milliseconds since the epoch. */
    val atMs: Long

    /**
     * [card] became visible in [turnId], replacing [replaces] when not null; [isDefault] marks the
     * end-of-turn default card the app chose when the agent showed nothing.
     */
    data class Shown(
        val card: CardSpec,
        val visible: VisibleCard,
        val turnId: Long?,
        val replaces: String? = null,
        override val atMs: Long,
        val isDefault: Boolean = false,
    ) : SurfaceEvent {
        override val cardId: String get() = card.id
    }

    /** The visible [card] was hidden for [reason]. */
    data class Hidden(
        val card: CardSpec,
        val visible: VisibleCard,
        val reason: CardHideReason,
        override val atMs: Long,
    ) : SurfaceEvent {
        override val cardId: String get() = card.id
    }

    /** A staged [card] was dropped before it ever became visible. */
    data class Dropped(
        val card: CardSpec,
        val reason: SurfaceDropReason,
        override val atMs: Long,
    ) : SurfaceEvent {
        override val cardId: String get() = card.id
    }
}

/** Model-facing event lines the Stage produces that have no factory in `ConversationEvents` (Appendix B). */
internal object StageEvents {
    /** `card kN (<kind>) closed for the action`: a tool started a route or claimed a call. */
    fun cardClosedForAction(cardId: String, kind: VisibleCardKind): String =
        "card $cardId (${kind.wire}) closed for the action"

    /** `call to <name> failed: <reason>`: the dial after the announcement failed. */
    fun callFailed(request: DialRequest, reason: String): String =
        "call to ${oneLine(request.name)} failed: ${oneLine(reason)}"

    /** `call announcement for <name> failed: <reason>`: the announcement could not be spoken or never started. */
    fun callAnnouncementFailed(name: String, reason: String): String =
        "call announcement for ${oneLine(name)} failed: ${oneLine(reason)}"

    private fun oneLine(text: String): String = text.replace(WHITESPACE, " ").replace('"', '\'').trim()

    private val WHITESPACE = Regex("\\s+")
}
