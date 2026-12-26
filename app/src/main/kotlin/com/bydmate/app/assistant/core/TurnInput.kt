package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.TappedCardAction
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.voice.SpeakerSeat

/** Where a turn comes from (Section 4.3). */
enum class TurnOrigin {
    /** The driver's spoken utterance. */
    VOICE,

    /** A typed utterance (debug chat, settings connection test). */
    TYPED,

    /** A tap on a list row or a composed-card button. */
    CARD_TAP,

    /** An entity-card button the harness ran that failed or carries a warning. */
    CARD_ACTION,

    /** A detached automation prompt; no history, restricted tools, no surfaces. */
    AUTOMATION,

    /** Reserved for future proactive triggers (enum value only). */
    SYSTEM,
}

/** Maps a turn origin to the tool framework's origin for the turn's `ToolContext`. */
fun TurnOrigin.toToolOrigin(): ToolOrigin = when (this) {
    TurnOrigin.VOICE -> ToolOrigin.VOICE
    TurnOrigin.TYPED -> ToolOrigin.TYPED
    TurnOrigin.CARD_TAP -> ToolOrigin.CARD_TAP
    TurnOrigin.CARD_ACTION -> ToolOrigin.CARD_ACTION
    TurnOrigin.AUTOMATION -> ToolOrigin.AUTOMATION
    TurnOrigin.SYSTEM -> ToolOrigin.SYSTEM
}

/** Maps a turn origin to the sensitive-action gate's origin for the turn's `CapabilityScope`. */
fun TurnOrigin.toActionOrigin(): ActionOrigin = when (this) {
    TurnOrigin.VOICE -> ActionOrigin.VOICE
    TurnOrigin.TYPED -> ActionOrigin.TYPED
    TurnOrigin.CARD_TAP -> ActionOrigin.CARD_TAP
    TurnOrigin.CARD_ACTION -> ActionOrigin.CARD_ACTION
    TurnOrigin.AUTOMATION -> ActionOrigin.AUTOMATION
    TurnOrigin.SYSTEM -> ActionOrigin.SYSTEM
}

/**
 * One turn request handed to the assistant (Section 4.3): the driver's words, a card tap, or the
 * result of a harness card action.
 *
 * [Automation] prompts run detached through `AssistantEngine.runDetached`, never through the live
 * turn path; a [SystemTrigger] is reserved for future proactive triggers.
 */
sealed interface TurnInput {
    /** The turn origin used for tool selection, the gate and the turn trace. */
    val origin: TurnOrigin

    /** The driver block of the turn's user message (Appendix B). */
    fun driverInput(): TurnDriverInput

    /** The driver's utterance or pick label stored as a memory write's source (AV-09). */
    fun driverSource(): String

    /**
     * The harness card action a [Action] turn belongs to, when known, so the gate may treat the
     * tap as the driver's confirmation (Section 4.9).
     */
    fun tappedCard(): TappedCardAction? = null

    /** The front seat this turn was spoken from; null when unknown or not spoken. */
    val speaker: SpeakerSeat? get() = null

    /**
     * A spoken (`VOICE`) or typed (`TYPED`) utterance. [startedAtElapsedMs] is when the spoken
     * utterance started on the voice layer's monotonic clock (D-5: the answer window is judged
     * against when the driver's answer started); null when unknown or typed. [speaker] is the
     * front seat it was spoken from.
     */
    data class Utterance(
        override val origin: TurnOrigin,
        val text: String,
        val startedAtElapsedMs: Long? = null,
        override val speaker: SpeakerSeat? = null,
    ) : TurnInput {
        init {
            require(origin == TurnOrigin.VOICE || origin == TurnOrigin.TYPED) {
                "An utterance turn is VOICE or TYPED, not $origin."
            }
        }

        override fun driverInput(): TurnDriverInput = TurnDriverInput.Utterance(text)

        override fun driverSource(): String = text
    }

    /** A tap on a list row or a composed-card button (`CARD_TAP`); [ref] is null for an option row. */
    data class Pick(
        val cardId: String,
        val option: Int,
        val label: String,
        val ref: EntityRef? = null,
    ) : TurnInput {
        override val origin: TurnOrigin get() = TurnOrigin.CARD_TAP

        override fun driverInput(): TurnDriverInput = TurnDriverInput.Pick(cardId, option, label, ref)

        override fun driverSource(): String = label
    }

    /** A tap on a composed-card `say` button (`CARD_TAP`). */
    data class Button(val cardId: String, val text: String) : TurnInput {
        override val origin: TurnOrigin get() = TurnOrigin.CARD_TAP

        override fun driverInput(): TurnDriverInput = TurnDriverInput.Button(cardId, text)

        override fun driverSource(): String = text
    }

    /**
     * A harness entity-card button that failed or carries a warning (`CARD_ACTION`). [tapped] is
     * the action and target the tapped card carried when the card is still known.
     */
    data class Action(
        val cardId: String,
        val button: String,
        val result: String,
        val tapped: TappedCardAction? = null,
    ) : TurnInput {
        override val origin: TurnOrigin get() = TurnOrigin.CARD_ACTION

        override fun driverInput(): TurnDriverInput = TurnDriverInput.Action(cardId, button, result)

        override fun driverSource(): String = button

        override fun tappedCard(): TappedCardAction? = tapped
    }

    /** A detached automation prompt (`AUTOMATION`); run through `AssistantEngine.runDetached`. */
    data class Automation(val prompt: String) : TurnInput {
        override val origin: TurnOrigin get() = TurnOrigin.AUTOMATION

        override fun driverInput(): TurnDriverInput = TurnDriverInput.Utterance(prompt)

        override fun driverSource(): String = prompt
    }

    /**
     * A proactive trigger (`SYSTEM`, Section 4.8.5). [kind] and [attributes] become the Appendix B
     * `<system_trigger>` attributes (for example `kind="leave_time" event="e1"`), [spokenTemplate]
     * is the phrase recorded without a model call or the fallback of a composed round, and
     * [composed] selects one LLM round without tools over that template.
     */
    data class SystemTrigger(
        val text: String,
        val kind: String? = null,
        val attributes: Map<String, String> = emptyMap(),
        val spokenTemplate: String? = null,
        val composed: Boolean = false,
        /** True when the phrase asks the driver something and opens the post-audio QUESTION window. */
        val asksQuestion: Boolean = false,
        /** Untrusted data blocks rendered as escaped `<untrusted>…</untrusted>` blocks after the body. */
        val untrustedBlocks: List<String> = emptyList(),
        /**
         * Provenance of the trigger's content (D-9): phone calendar/message/call reminders and
         * proactive items carry [ContentOrigin.PHONE]; third-party text carries
         * [ContentOrigin.THIRD_PARTY] and is rendered in untrusted blocks only.
         */
        val contentOrigin: ContentOrigin = ContentOrigin.CAR,
    ) : TurnInput {
        override val origin: TurnOrigin get() = TurnOrigin.SYSTEM

        override fun driverInput(): TurnDriverInput =
            TurnDriverInput.SystemTrigger(text, kind, attributes, untrustedBlocks)

        override fun driverSource(): String = text
    }

    companion object {
        /**
         * A spoken utterance; [startedAtElapsedMs] is when the speech started on the voice
         * layer's monotonic clock, or null when unknown (D-5); [speaker] is the front seat it was
         * spoken from, or null when unknown.
         */
        fun voice(text: String, startedAtElapsedMs: Long? = null, speaker: SpeakerSeat? = null): TurnInput =
            Utterance(TurnOrigin.VOICE, text, startedAtElapsedMs, speaker)

        /** A typed utterance. */
        fun typed(text: String): TurnInput = Utterance(TurnOrigin.TYPED, text)

        /** A tap on a list row or a composed-card button. */
        fun pick(cardId: String, option: Int, label: String, ref: EntityRef? = null): TurnInput =
            Pick(cardId, option, label, ref)

        /** A tap on a composed-card `say` button. */
        fun button(cardId: String, text: String): TurnInput = Button(cardId, text)

        /** A failed or warning harness card action. */
        fun action(cardId: String, button: String, result: String, tapped: TappedCardAction? = null): TurnInput =
            Action(cardId, button, result, tapped)

        /** A detached automation prompt. */
        fun automation(prompt: String): TurnInput = Automation(prompt)

        /** A proactive trigger; see [SystemTrigger]. */
        @Suppress("LongParameterList") // mirrors the Appendix B trigger fields on SystemTrigger
        fun system(
            text: String,
            kind: String? = null,
            attributes: Map<String, String> = emptyMap(),
            spokenTemplate: String? = null,
            composed: Boolean = false,
            asksQuestion: Boolean = false,
            untrustedBlocks: List<String> = emptyList(),
            contentOrigin: ContentOrigin = ContentOrigin.CAR,
        ): TurnInput = SystemTrigger(
            text = text,
            kind = kind,
            attributes = attributes,
            spokenTemplate = spokenTemplate,
            composed = composed,
            asksQuestion = asksQuestion,
            untrustedBlocks = untrustedBlocks,
            contentOrigin = contentOrigin,
        )
    }
}
