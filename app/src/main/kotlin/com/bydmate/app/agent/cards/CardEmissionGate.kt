package com.bydmate.app.agent.cards

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Outcome of a tool's attempt to show a side-channel card.
 *
 * [wire] is the additive model-facing `surface` value: `shown` means the card is on screen,
 * `deferred` means the card is held until the turn's speech starts (or the turn ends without
 * audio) and is not on screen yet, `queued` means it is waiting behind a higher-priority
 * foreground surface and is not on screen yet, `unavailable` means no screen/permission could show
 * it, and `failed` means an attempted presentation did not reach the screen. Tool result
 * keys/statuses remain unchanged.
 */
enum class CardDisposition(val wire: String) {
    SHOWN("shown"),
    DEFERRED("deferred"),
    QUEUED("queued"),
    UNAVAILABLE("unavailable"),
    FAILED("failed");

    /** True only when the card is actually visible in the foreground. */
    val isOnScreen: Boolean get() = this == SHOWN
}

/** Shared English model-facing hints for card surface dispositions. */
internal object CardSurfaceHints {
    const val DEFERRED =
        "The card is not on screen yet; it is held and appears when the assistant starts " +
            "speaking this reply (or when the turn ends without audio). Do not say it is on " +
            "screen yet."
    const val QUEUED =
        "The card is queued and will appear after the driver answers the current list; " +
            "do not say it is on screen and do not ask a second question now."
    const val FAILED = "The card could not be shown; do not say it is on screen."
    const val UNAVAILABLE = "Screen unavailable: no card is on screen."
}

/**
 * Per-turn switch deciding whether tools may show information cards, and the single place that
 * enforces the closed [CardEligibility] allow-list.
 *
 * A live voice turn has a driver in front of the screen; an automation-origin turn
 * (`allowAutomationTools = false`) runs with nobody watching, so its tool results must not leave
 * orphan cards behind. Callers bracket every turn with [beginTurn]/[endTurn] in a `try/finally`
 * so cancellation can never leave cards suppressed.
 *
 * Voice turns also install a [SpeechHold] around the turn: while it accepts cards, [publish]
 * returns [CardDisposition.DEFERRED] and the arbiter holds the card until the next speech-unit
 * audio start after acceptance (or the turn's successful completion). Cancellation leaves a
 * rejecting tombstone until the hold is finished so a late tool cannot flash a card.
 */
@Singleton
class CardEmissionGate @Inject constructor(
    private val arbiter: CardSurfaceArbiter,
) {
    @Volatile private var userPresent: Boolean = true

    private val holdLock = Any()
    private var activeHold: SpeechHold? = null
    private var nextHoldId: Long = 1L

    /**
     * One voice turn's speech-delayed card hold.
     *
     * Acceptance epochs count speech starts within this hold: a card accepted before speech starts
     * (epoch 0) is released by the first audio write (epoch 1), while a card accepted after a
     * filler audio already started waits for the next speech unit. [dispatch] runs release work
     * off the TTS worker thread (the voice controller posts it on its scope); the arbiter itself
     * never invokes presenters under a lock. [cancel] discards held cards immediately and keeps
     * rejecting publishes until [finish] clears the tombstone.
     */
    inner class SpeechHold internal constructor(
        internal val id: Long,
        internal val dispatch: (() -> Unit) -> Unit,
    ) {
        internal var accepting: Boolean = true
        internal var cancelled: Boolean = false
        internal var finished: Boolean = false
        internal var speechEpoch: Long = 0L

        /** Stops accepting new cards once the turn's ask has finished; existing held cards stay. */
        fun sealAcceptance() = sealHold(this)

        /** Reports the first audible write of one speech unit (sentence/clause). Non-blocking. */
        fun onSpeechStarted() = handleSpeechStarted(this)

        /** Discards held cards immediately and rejects late publishes until [finish]. */
        fun cancel() = cancelHold(this)

        /**
         * Ends this hold. [flush] true publishes any cards still held (successful turn with no
         * audible start); false discards them (error, cancellation, supersession). A cancelled
         * hold always discards, even when called with true.
         */
        fun finish(flush: Boolean) = finishHold(this, flush)
    }

    /** Marks the start of a turn; false suppresses cards until [endTurn]. */
    fun beginTurn(userPresent: Boolean) {
        this.userPresent = userPresent
    }

    /** Restores the default (cards allowed) after a turn, whether it completed or not. */
    fun endTurn() {
        userPresent = true
    }

    /** True when a card may be shown in the current context. */
    fun allows(): Boolean = userPresent

    /**
     * Starts a speech-delayed card hold for the current voice turn, superseding and discarding
     * any previous hold, and returns its handle. [dispatch] receives release work that must run
     * off the TTS callback thread.
     */
    fun beginSpeechHold(dispatch: (() -> Unit) -> Unit): SpeechHold {
        var oldId: Long? = null
        val hold = synchronized(holdLock) {
            activeHold?.let { old ->
                if (!old.finished) {
                    old.accepting = false
                    old.cancelled = true
                    old.finished = true
                    oldId = old.id
                }
            }
            SpeechHold(nextHoldId++, dispatch).also { activeHold = it }
        }
        oldId?.let { arbiter.discardHeld(it) }
        return hold
    }

    /** True when the turn allows cards and [toolName] may emit this [card] kind. */
    private fun isEligible(toolName: String, card: AssistantCard): Boolean {
        if (!allows() || !CardEligibility.allows(toolName)) return false
        return when (CardEligibility.kindOf(toolName)) {
            CardEligibility.Kind.WEATHER -> card is AssistantCard.Weather
            CardEligibility.Kind.PLACE -> card is AssistantCard.Place
            CardEligibility.Kind.CONTACT -> card is AssistantCard.Contact
            null -> false
        }
    }

    /**
     * Attempts to publish [card] produced by [toolName] through [presenter] when the turn allows
     * cards and the tool is an eligible emitter for that card kind. Returns the honest
     * [CardDisposition]: deferred while a speech hold accepts cards, unavailable for
     * automation-suppressed, ineligible, cancelled/finished-hold or unavailable-presenter
     * requests, queued behind a higher-priority surface, shown when foreground presentation
     * succeeded, or failed when the presenter could not show it. A publish arriving after the
     * turn's hold has been sealed (its ask already ended) is not held; it publishes immediately
     * and may race ahead of cards still held for speech start. Never throws: a card/overlay
     * failure must leave the tool's LLM-visible result untouched.
     */
    @Suppress("TooGenericExceptionCaught") // boundary: a presenter must never break a tool result
    fun publish(toolName: String, presenter: CardPresenter?, card: AssistantCard?): CardDisposition {
        if (presenter == null || card == null) return CardDisposition.UNAVAILABLE
        if (!isEligible(toolName, card)) return CardDisposition.UNAVAILABLE
        return try {
            val held = synchronized(holdLock) {
                val hold = activeHold
                when {
                    hold == null || (!hold.cancelled && !hold.finished && !hold.accepting) -> null
                    hold.cancelled || hold.finished -> CardDisposition.UNAVAILABLE
                    else -> arbiter.holdCard(presenter, card, hold.id, hold.speechEpoch)
                }
            }
            held ?: arbiter.publishCard(presenter, card)
        } catch (e: Exception) {
            Log.w(TAG, "card publish failed: ${e.javaClass.simpleName}")
            CardDisposition.FAILED
        }
    }

    private fun sealHold(hold: SpeechHold) {
        synchronized(holdLock) {
            if (activeHold === hold) hold.accepting = false
        }
    }

    private fun cancelHold(hold: SpeechHold) {
        synchronized(holdLock) {
            if (hold.finished) return
            hold.cancelled = true
            hold.accepting = false
        }
        arbiter.discardHeld(hold.id)
    }

    private fun finishHold(hold: SpeechHold, flush: Boolean) {
        var effectiveFlush = false
        synchronized(holdLock) {
            if (hold.finished) return
            hold.finished = true
            hold.accepting = false
            if (activeHold === hold) activeHold = null
            effectiveFlush = flush && !hold.cancelled
        }
        if (effectiveFlush) {
            arbiter.releaseHeld(hold.id, Long.MAX_VALUE)
        } else {
            arbiter.discardHeld(hold.id)
        }
    }

    @Suppress("TooGenericExceptionCaught") // boundary: a listener/dispatch failure must not hit TTS
    private fun handleSpeechStarted(hold: SpeechHold) {
        var dispatch: ((() -> Unit) -> Unit)? = null
        var eventEpoch = 0L
        synchronized(holdLock) {
            if (activeHold !== hold || hold.finished || hold.cancelled) return
            hold.speechEpoch += 1
            eventEpoch = hold.speechEpoch
            dispatch = hold.dispatch
        }
        val target = dispatch ?: return
        try {
            target { arbiter.releaseHeld(hold.id, eventEpoch) }
        } catch (e: Exception) {
            Log.w(TAG, "speech-start release dispatch failed: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "CardEmissionGate"
    }
}
