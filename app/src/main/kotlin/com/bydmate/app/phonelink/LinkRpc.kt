@file:Suppress("TooManyFunctions") // the RPC class plus the shared error-mapping table

package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.ErrorCodeKind
import com.bydmate.app.phonelink.protocol.FailedReason
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkEnvelope
import com.bydmate.app.phonelink.protocol.NotAllowedReason
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionStatus
import kotlinx.coroutines.delay

/**
 * Sends link operations on the active session under the car-side rules of plan section 4.3.4.
 *
 * - Only operations of capabilities in state `ready` are sent (LP.7); anything else is answered
 *   at once, without a request: `phone_unavailable` when there is no session,
 *   `permission_missing` (with the missing names and a hint) when the phone needs a permission.
 * - Writes are refused with `clock_mismatch` while the clock differs by more than five minutes.
 * - The wait is the operation deadline plus 2 s (handled by the protocol client, LP.9); a timed-out
 *   write becomes `outcome_unknown`, a timed-out read `failed`. A connection closed after a write
 *   was sent also becomes `outcome_unknown`.
 * - A `busy` error is retried once after `retry_after_ms` (LP.6).
 * - A write response carrying `replayed: true` (the phone returned the recorded result of an
 *   earlier attempt with the same `op_key`) comes back with that flag set; [LinkResult.status]
 *   reports it as [LinkStatus.ALREADY_DONE].
 * - Every other error goes through [LinkErrorMapper] (the table of plan section 4.3.4).
 */
class LinkRpc internal constructor(
    private val client: LinkClient,
    private val clockSync: LinkClockSync,
    private val suspendFor: suspend (Long) -> Unit = { delay(it) },
) : LinkBackend {

    override suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
        if (write && clockSync.isClockMismatch()) return BackendOutcome.Err(LinkErrorMapper.clockMismatch())
        val status = client.currentStatus() ?: return BackendOutcome.Err(noSessionFailure())
        if (capability != null) {
            gateFor(status, capability)?.let { return BackendOutcome.Err(it) }
        }
        return callWithBusyRetry(op, body, write)
    }

    override fun capabilityVersion(capability: String): Int? =
        client.currentStatus()?.capabilities?.get(capability)?.version

    /** Sends one request and retries a `busy` error once after `retry_after_ms` (LP.6). */
    private suspend fun callWithBusyRetry(op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
        var retriedBusy = false
        while (true) {
            when (val reply = client.request(op, body)) {
                is SessionReply.Response -> return BackendOutcome.Ok(reply.body, write && LinkEnvelope.isReplayed(reply.body))
                is SessionReply.Error -> {
                    if (reply.error.kind != ErrorCodeKind.BUSY || retriedBusy) {
                        return BackendOutcome.Err(LinkErrorMapper.map(reply.error))
                    }
                    retriedBusy = true
                    suspendFor(busyDelayMs(reply.error.retryAfterMs))
                }
                SessionReply.TimedOut -> return BackendOutcome.Err(timedOutFailure(write))
                SessionReply.Closed -> return BackendOutcome.Err(closedFailure(write))
                SessionReply.NoSession -> return BackendOutcome.Err(noSessionFailure())
            }
        }
    }

    private fun noSessionFailure(): LinkFailure =
        LinkFailure(
            LinkStatus.PHONE_UNAVAILABLE,
            hint = LinkErrorMapper.problemHint(LinkErrorMapper.REASON_NO_SESSION),
            detailReason = LinkErrorMapper.REASON_NO_SESSION,
        )

    private fun gateFor(status: SessionStatus, capability: String): LinkFailure? {
        val info = status.capabilities[capability]
        if (info == null || info.version < 1) return capabilityOffFailure(ContractNames.STATE_UNSUPPORTED)
        return when (info.state) {
            CapabilityStatus.READY -> null
            CapabilityStatus.NEEDS_PERMISSION -> LinkFailure(
                status = LinkStatus.PERMISSION_MISSING,
                missingPermissions = info.missing,
                hint = LinkErrorMapper.permissionHint(info.missing),
            )
            else -> capabilityOffFailure(info.state.wire ?: ContractNames.STATE_DISABLED)
        }
    }

    private fun capabilityOffFailure(state: String): LinkFailure =
        LinkFailure(LinkStatus.PHONE_UNAVAILABLE, hint = LinkErrorMapper.problemHint(state), detailReason = state)

    private fun timedOutFailure(write: Boolean): LinkFailure = if (write) {
        LinkFailure(LinkStatus.OUTCOME_UNKNOWN, detailReason = REASON_TIMEOUT)
    } else {
        LinkFailure(LinkStatus.FAILED, detailReason = REASON_TIMEOUT)
    }

    private fun closedFailure(write: Boolean): LinkFailure = if (write) {
        LinkFailure(LinkStatus.OUTCOME_UNKNOWN, detailReason = REASON_CONNECTION_CLOSED)
    } else {
        LinkFailure(LinkStatus.PHONE_UNAVAILABLE, detailReason = REASON_CONNECTION_CLOSED)
    }

    private fun busyDelayMs(retryAfterMs: Long?): Long = (retryAfterMs ?: DEFAULT_BUSY_RETRY_MS).coerceIn(0L, MAX_BUSY_RETRY_MS)

    companion object {
        private const val REASON_TIMEOUT = "timeout"
        private const val REASON_CONNECTION_CLOSED = "connection_closed"
        private const val DEFAULT_BUSY_RETRY_MS = 500L
        private const val MAX_BUSY_RETRY_MS = 30_000L
    }
}

/**
 * Maps contract errors to the tool-result vocabulary of plan section 4.3.4.
 *
 * The mapping is the shared table every capability unit uses:
 * no session or `unavailable` → `phone_unavailable`; `permission_missing` → `permission_missing`
 * with a hint; `not_allowed` with `has_attendees` / `not_organizer` / `read_only_calendar` → the
 * status of the same name; `not_found` → `not_found`; `outcome_unknown` → `outcome_unknown`;
 * `failed` with `link_rejected` → `failed` with `offerSms`; `not_allowed` with `rate_limited` →
 * `failed` with a wait hint; `busy` → `failed` (LinkRpc retries once before mapping); anything
 * else → `failed`. A tool never returns `not_allowed`.
 *
 * [LinkFailure.detailReason] carries the phone's `detail.reason` as received: a known LP.9 wire
 * value, or an unknown one kept intact so a caller can still branch on it (plan CAL-17); a known
 * reason comes with a hint naming the way out (plan CAL-17, IOP-04).
 */
object LinkErrorMapper {

    /** Maps one contract error to a [LinkFailure]. */
    fun map(error: ContractError): LinkFailure = when (error.kind) {
        ErrorCodeKind.PERMISSION_MISSING -> LinkFailure(
            status = LinkStatus.PERMISSION_MISSING,
            missingPermissions = error.missing,
            hint = permissionHint(error.missing),
        )
        ErrorCodeKind.UNAVAILABLE -> {
            // Keep detail.reason exactly as received, even when it is not a known wire value
            // (CAL-17); problemHint only names a hint for the known phone-side problems.
            val reason = error.reason
            LinkFailure(
                status = LinkStatus.PHONE_UNAVAILABLE,
                hint = problemHint(reason),
                retryAfterMs = error.retryAfterMs,
                detailReason = reason,
            )
        }
        ErrorCodeKind.NOT_FOUND -> LinkFailure(LinkStatus.NOT_FOUND)
        ErrorCodeKind.OUTCOME_UNKNOWN -> LinkFailure(LinkStatus.OUTCOME_UNKNOWN)
        ErrorCodeKind.NOT_ALLOWED -> mapNotAllowed(error)
        ErrorCodeKind.FAILED, ErrorCodeKind.INTERNAL -> mapFailed(error)
        ErrorCodeKind.BUSY -> LinkFailure(LinkStatus.FAILED, retryAfterMs = error.retryAfterMs, detailReason = REASON_BUSY)
        ErrorCodeKind.BAD_REQUEST, ErrorCodeKind.UNKNOWN_OP -> LinkFailure(LinkStatus.FAILED, detailReason = error.kind.wire)
    }

    /** The failure for `phone_unavailable` when there is no session. */
    fun phoneUnavailable(): LinkFailure = LinkFailure(
        LinkStatus.PHONE_UNAVAILABLE,
        hint = problemHint(REASON_NO_SESSION),
        detailReason = REASON_NO_SESSION,
    )

    /**
     * The hint for a `phone_unavailable` failure whose `detail.reason` names a phone-side
     * problem (plan IOP-04): no session, a capability that is off or unsupported on the phone, no
     * SIM, the radio off or notification access lost; null for any other reason.
     */
    fun problemHint(detailReason: String?): String? = when (detailReason) {
        REASON_NO_SESSION -> NO_SESSION_HINT
        ContractNames.STATE_DISABLED -> DISABLED_HINT
        ContractNames.STATE_UNSUPPORTED -> UNSUPPORTED_HINT
        ContractNames.REASON_NO_SIM -> NO_SIM_HINT
        ContractNames.REASON_RADIO_OFF -> RADIO_OFF_HINT
        REASON_NOTIFICATION_ACCESS, REASON_NOTIFICATION_ACCESS_LOST -> NOTIFICATION_ACCESS_HINT
        else -> null
    }

    /**
     * The hint for [failure] following its status and `detail.reason` (plan IOP-04), for callers
     * that map every `phone_unavailable` to one sentence: the failure's own hint when set, else
     * the hint of its missing permissions or phone-side problem; null when none applies.
     */
    fun problemHint(failure: LinkFailure): String? = failure.hint ?: when (failure.status) {
        LinkStatus.PHONE_UNAVAILABLE -> problemHint(failure.detailReason)
        LinkStatus.PERMISSION_MISSING -> permissionHint(failure.missingPermissions)
        else -> null
    }

    /** The failure for a refused write while the clocks differ by more than five minutes. */
    fun clockMismatch(): LinkFailure = LinkFailure(LinkStatus.CLOCK_MISMATCH, hint = CLOCK_MISMATCH_HINT)

    /**
     * The hint telling the driver what to allow in BYDMate Link on the phone for [missing];
     * notification access alone has its own sentence naming the way out (plan IOP-04).
     */
    fun permissionHint(missing: List<String>): String {
        if (missing.isEmpty()) return PERMISSION_HINT_GENERIC
        if (missing.singleOrNull() == ContractNames.PERM_NOTIFICATION_ACCESS) return NOTIFICATION_ACCESS_HINT
        val words = missing.map { permissionWord(it) }.joinToString(", ")
        return "Open BYDMate Link on your phone and allow $words."
    }

    private fun mapNotAllowed(error: ContractError): LinkFailure {
        val reason = NotAllowedReason.fromWire(error.reason)
            ?: return LinkFailure(LinkStatus.FAILED, detailReason = error.reason ?: error.kind.wire)
        return when (reason) {
            NotAllowedReason.HAS_ATTENDEES -> LinkFailure(LinkStatus.HAS_ATTENDEES, detailReason = reason.wire)
            NotAllowedReason.NOT_ORGANIZER -> LinkFailure(LinkStatus.NOT_ORGANIZER, detailReason = reason.wire)
            NotAllowedReason.READ_ONLY_CALENDAR -> LinkFailure(LinkStatus.READ_ONLY_CALENDAR, detailReason = reason.wire)
            NotAllowedReason.RATE_LIMITED -> LinkFailure(
                LinkStatus.FAILED,
                retryAfterMs = error.retryAfterMs,
                hint = rateLimitedHint(error.retryAfterMs),
                detailReason = reason.wire,
            )
            else -> LinkFailure(LinkStatus.FAILED, detailReason = reason.wire)
        }
    }

    /**
     * A `failed` or `internal` answer: the phone's `detail.reason` is kept as received, known or
     * unknown (plan CAL-17); each known reason carries a hint naming the way out, an unknown one
     * carries no hint of its own.
     */
    private fun mapFailed(error: ContractError): LinkFailure {
        val reason = FailedReason.fromWire(error.reason)
        return LinkFailure(
            status = LinkStatus.FAILED,
            hint = reason?.let(::failedReasonHint),
            offerSms = reason == FailedReason.LINK_REJECTED,
            detailReason = error.reason ?: reason?.wire,
        )
    }

    private fun failedReasonHint(reason: FailedReason): String? = when (reason) {
        FailedReason.LINK_REJECTED -> OFFER_SMS_HINT
        FailedReason.RADIO_ERROR -> RADIO_ERROR_HINT
        FailedReason.TIMEOUT -> TIMEOUT_HINT
        FailedReason.SERIES_NOT_SYNCED -> SERIES_NOT_SYNCED_HINT
        FailedReason.SERIES_HAS_EXCEPTIONS -> SERIES_HAS_EXCEPTIONS_HINT
        FailedReason.SERIES_HAS_RDATE -> SERIES_HAS_RDATE_HINT
        FailedReason.CALENDAR_NOT_SYNCED -> CALENDAR_NOT_SYNCED_HINT
    }

    private fun rateLimitedHint(retryAfterMs: Long?): String {
        if (retryAfterMs == null || retryAfterMs <= 0L) return RATE_LIMITED_HINT_GENERIC
        val seconds = (retryAfterMs + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND
        return "Too many requests were sent. Wait $seconds s before trying again."
    }

    private fun permissionWord(permission: String): String = when (permission) {
        ContractNames.PERM_NOTIFICATION_ACCESS -> "notification access"
        ContractNames.PERM_CALENDAR -> "calendar"
        ContractNames.PERM_CONTACTS -> "contacts"
        ContractNames.PERM_SMS -> "SMS"
        ContractNames.PERM_CALL_LOG -> "call log"
        ContractNames.PERM_PHONE_STATE -> "phone state"
        ContractNames.PERM_ANSWER_CALLS -> "answering calls"
        ContractNames.PERM_VOICE_NOTES -> "access to voice notes"
        else -> permission
    }

    /** `detail.reason` of a `phone_unavailable` failure when there is no session; also [LinkRpc]'s. */
    const val REASON_NO_SESSION = "no_session"

    private const val REASON_BUSY = "busy"
    private const val REASON_NOTIFICATION_ACCESS = "notification_access"
    private const val REASON_NOTIFICATION_ACCESS_LOST = "notification_access_lost"
    private const val MILLIS_PER_SECOND = 1_000L
    private const val PERMISSION_HINT_GENERIC =
        "The phone needs permission for this. Open BYDMate Link on your phone and allow the permission."
    private const val NOTIFICATION_ACCESS_HINT =
        "Notification access is off on the phone. Open BYDMate Link on your phone and turn notification access on again."
    private const val NO_SESSION_HINT = "The phone isn't connected. Try again when it reconnects."
    private const val DISABLED_HINT =
        "This is switched off on the phone. Open BYDMate Link on your phone and switch it on."
    private const val UNSUPPORTED_HINT = "The phone app can't do this yet. Update BYDMate Link on your phone."
    private const val NO_SIM_HINT ="The phone has no SIM card. Check the SIM in the phone and try again."
    private const val RADIO_OFF_HINT = "The phone's radio is off, for example in airplane mode. Turn it on and try again."
    private const val RATE_LIMITED_HINT_GENERIC = "Too many requests were sent. Wait a while before trying again."
    private const val OFFER_SMS_HINT = "The phone's app refused the saved reply link. Offer to send this as an SMS instead."
    private const val CLOCK_MISMATCH_HINT =
        "The car's clock and the phone's clock differ by more than 5 minutes. Fix the clock and try again."
    private const val RADIO_ERROR_HINT =
        "The phone's mobile network didn't accept it (radio error). Check the phone's signal and SIM, then try again."
    private const val TIMEOUT_HINT = "The phone didn't answer in time. Try again."
    private const val SERIES_NOT_SYNCED_HINT =
        "The phone hasn't synced this repeating event yet. Open the calendar on the phone to sync it, then try again."
    private const val SERIES_HAS_EXCEPTIONS_HINT =
        "This repeating event has changed occurrences on the phone. Edit it on the phone instead."
    private const val SERIES_HAS_RDATE_HINT =
        "This repeating event is extended on the phone. Edit it on the phone instead."
    private const val CALENDAR_NOT_SYNCED_HINT =
        "This calendar isn't synced on the phone. Sync the account on the phone and try again."
}
