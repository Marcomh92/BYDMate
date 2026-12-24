package com.bydmate.app.phonelink

/**
 * The outcome status of a link operation, in the vocabulary the assistant tools report
 * (plan section 4.3.4).
 */
enum class LinkStatus(val wire: String) {
    /** The operation succeeded and was not a replay; the success status the tools report. */
    DONE("done"),

    /** No session exists, or the phone answered `unavailable` / the capability can't be used. */
    PHONE_UNAVAILABLE("phone_unavailable"),

    /** The phone needs a permission; [LinkFailure.missingPermissions] names it. */
    PERMISSION_MISSING("permission_missing"),

    /** The referenced thread, event, calendar, contact or call does not exist (any more). */
    NOT_FOUND("not_found"),

    /** A write may or may not have happened; the driver has to check the phone. */
    OUTCOME_UNKNOWN("outcome_unknown"),

    /** The phone returned the recorded result of an earlier attempt with the same `op_key`. */
    ALREADY_DONE("already_done"),

    /** The event has attendees other than the driver. */
    HAS_ATTENDEES("has_attendees"),

    /** The driver is not the organizer of the event. */
    NOT_ORGANIZER("not_organizer"),

    /** The calendar is read-only. */
    READ_ONLY_CALENDAR("read_only_calendar"),

    /** The car's and the phone's clocks differ by more than five minutes; writes are refused. */
    CLOCK_MISMATCH("clock_mismatch"),

    /** Any other failure. */
    FAILED("failed"),
}

/**
 * A failed link operation.
 *
 * [status] is what the tool layer reports; a tool never returns `not_allowed` (plan section
 * 4.3.4). [detailReason] keeps the phone's `detail.reason` when it is a wire value defined by the
 * contract (or the canonical error kind), never arbitrary peer text (LP.12), so a capability unit
 * can branch on a reason that has no status of its own.
 */
data class LinkFailure(
    val status: LinkStatus,
    val missingPermissions: List<String> = emptyList(),
    val hint: String? = null,
    val retryAfterMs: Long? = null,
    val offerSms: Boolean = false,
    val detailReason: String? = null,
)

/** Result of a link operation: a domain value, or a [LinkFailure]. */
sealed interface LinkResult<out T> {
    /**
     * Success; [replayed] is true when a write returned the recorded result of an earlier attempt
     * with the same `op_key` (LP.6).
     */
    data class Ok<T>(val value: T, val replayed: Boolean = false) : LinkResult<T>

    /** Failure; see [LinkFailure.status]. */
    data class Err(val failure: LinkFailure) : LinkResult<Nothing>
}

/**
 * The outcome status of this result in the vocabulary the assistant tools report (plan section
 * 4.3.4).
 *
 * A replayed write success is [LinkStatus.ALREADY_DONE] (S74: a retry with the same `op_key`
 * returned the recorded result of the first attempt); any other success is [LinkStatus.DONE]; a
 * failure carries [LinkFailure.status]. A read tool reports its own success status and uses
 * [LinkStatus] only for failures.
 */
val LinkResult<*>.status: LinkStatus
    get() = when (this) {
        is LinkResult.Ok -> if (replayed) LinkStatus.ALREADY_DONE else LinkStatus.DONE
        is LinkResult.Err -> failure.status
    }

/** The value of an [LinkResult.Ok], or null for a failure. */
fun <T> LinkResult<T>.valueOrNull(): T? = (this as? LinkResult.Ok<T>)?.value

/** The failure of an [LinkResult.Err], or null for a success. */
fun LinkResult<*>.failureOrNull(): LinkFailure? = (this as? LinkResult.Err)?.failure

/** Transforms a successful value, keeping a failure as it is. */
inline fun <T, R> LinkResult<T>.mapOk(transform: (T) -> R): LinkResult<R> = when (this) {
    is LinkResult.Ok -> LinkResult.Ok(transform(value), replayed)
    is LinkResult.Err -> this
}
