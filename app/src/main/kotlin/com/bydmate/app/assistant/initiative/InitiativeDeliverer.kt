package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.core.TurnTrace

/** Delivery flags the engine passes to its [InitiativeDeliverer]. */
data class InitiativeDeliveryOptions(
    /**
     * False for a P1 item while "be quiet" is on and "Speak reminders while quiet" is off: a
     * reminder card shows silently, and an [Initiative.readOut] is handled silently (marked
     * played and recorded through its `onDelivered(true)` callback, without speech and without
     * asking "Reply?"), so being quiet never turns a read-out into a failed delivery.
     */
    val speak: Boolean = true,
    /** True for a P1 reminder delivered at the next start after the car was off: "Earlier reminder" wording. */
    val late: Boolean = false,
    /**
     * False on a retry after a failed attempt, so a P2 item's optional chime plays once per item
     * instead of before every bounded retry.
     */
    val firstAttempt: Boolean = true,
)

/** Result of one delivery attempt. */
data class InitiativeDeliveryResult(
    /** True when the Stage applied the output (or the card showed). False leaves the initiative pending. */
    val delivered: Boolean,
    /** True when the deliverer itself marked the delivery late. */
    val late: Boolean = false,
    /**
     * Non-null when the deliverer skipped the item without speech or follow-up (for example a
     * read-out whose AV-16 validity guard failed, or a read-out the Stage could not speak); the
     * engine removes it and records `dropped` with this reason instead of `delivered`.
     */
    val skippedReason: String? = null,
    /**
     * Non-null when a hold re-check right before speaking stopped the delivery (HAR-04): the
     * engine keeps the item pending, records a hold with this reason and does not count a
     * failed attempt.
     */
    val requeueReason: String? = null,
)

/**
 * Hands a due initiative to the STAGE/engine side (Section 4.8.5): a SYSTEM turn in the live
 * conversation (or a new one) recorded as `<system_trigger>` plus the spoken text. The
 * production implementation is `SystemTurnDeliverer`; tests fake this interface.
 */
fun interface InitiativeDeliverer {
    /**
     * Delivers [initiative], recording its trace events into [trace] where the delivery itself
     * is a traceable lifecycle point (template or composed SYSTEM turn, optional chime, card).
     * Call the two-argument overload to use default [InitiativeDeliveryOptions].
     */
    suspend fun deliver(
        initiative: Initiative,
        trace: TurnTrace,
        options: InitiativeDeliveryOptions,
    ): InitiativeDeliveryResult

    /** Delivers [initiative] with default [InitiativeDeliveryOptions]. */
    suspend fun deliver(
        initiative: Initiative,
        trace: TurnTrace,
    ): InitiativeDeliveryResult = deliver(initiative, trace, InitiativeDeliveryOptions())

    /**
     * Shows the initiative's card silently while a P1 reminder is held (Sections 4.5.6, 4.8.3:
     * the card is already visible while the hold lasts; speech follows when the hold ends).
     * Default no-op.
     */
    suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) {}

    /**
     * Registers the engine's hold check that the deliverer calls again right before speaking;
     * a non-null reason returns the item to the queue instead of speaking (HAR-04). Default
     * no-op for test fakes.
     */
    fun attachHoldCheck(check: (Initiative) -> String?) {}
}
