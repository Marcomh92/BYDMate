package com.bydmate.app.agent.call

/**
 * Starts a phone call for an already-resolved number.
 *
 * Implementations never branch on the car model or firmware: [CallStarterResolver] picks one by
 * capability only. Every outcome is explicit — there is no silent no-op, and a dial screen without
 * a placed call is [CallOutcome.NeedsUserTap], never [CallOutcome.Started].
 */
interface CallStarter {

    /**
     * Starts a call to [normalizedNumber] (digit-canonical, e.g. `+375291234567`).
     *
     * @return what actually happened: the call was placed, only a dial screen opened, or why
     *   nothing happened.
     */
    suspend fun start(normalizedNumber: String): CallOutcome
}

/** What starting a call actually did. */
sealed interface CallOutcome {

    /** The call was placed (or handed to the head unit's dialer with a dial keypress). */
    data object Started : CallOutcome

    /**
     * Only a dial screen opened; the driver still has to press the green button.
     * [dialUri] is the `tel:` URI shown, for logs that must not carry the number itself.
     */
    data class NeedsUserTap(val dialUri: String) : CallOutcome

    /** Nothing happened. [reason] is a stable machine tag, never a user-facing sentence. */
    data class Failed(val reason: String) : CallOutcome
}
