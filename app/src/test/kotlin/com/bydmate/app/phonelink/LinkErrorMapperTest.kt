package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plan section 4.3.4 error-mapping table through [LinkErrorMapper].
 *
 * Logic verified: unavailable and permission_missing (with hint words), the three
 * not_allowed reasons that keep their name as a status, not_found, outcome_unknown,
 * failed+link_rejected offering SMS, rate_limited hint carrying the wait, busy, unknown
 * codes and reasons collapsing to failed, and no mapping ever producing a not_allowed
 * status. Bugs documented: none.
 */
class LinkErrorMapperTest {

    private fun error(code: String, reason: String? = null, retryAfterMs: Long? = null, missing: List<String> = emptyList()): ContractError =
        ContractError(
            code = code,
            retryAfterMs = retryAfterMs,
            detail = JsonValue.Obj(
                buildMap {
                    if (reason != null) put(ContractNames.F_REASON, JsonValue.Str(reason))
                    if (missing.isNotEmpty()) put(ContractNames.F_MISSING, JsonValue.Arr(missing.map { JsonValue.Str(it) }))
                },
            ),
        )

    @Test
    fun `unavailable maps to phone_unavailable keeping the wire reason`() {
        val failure = LinkErrorMapper.map(error(ContractNames.ERROR_UNAVAILABLE, ContractNames.REASON_NO_SIM))
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failure.status)
        assertEquals(ContractNames.REASON_NO_SIM, failure.detailReason)
    }

    @Test
    fun `permission_missing maps with the missing names and a hint naming what to allow`() {
        val failure = LinkErrorMapper.map(
            error(ContractNames.ERROR_PERMISSION_MISSING, missing = listOf(ContractNames.PERM_CALL_LOG, ContractNames.PERM_ANSWER_CALLS)),
        )
        assertEquals(LinkStatus.PERMISSION_MISSING, failure.status)
        assertEquals(listOf("call_log", "answer_calls"), failure.missingPermissions)
        assertTrue(failure.hint!!.contains("call log"))
        assertTrue(failure.hint!!.contains("answering calls"))
        assertTrue(failure.hint!!.contains("BYDMate Link on your phone"))
    }

    @Test
    fun `permission hint falls back to a generic sentence when nothing is named`() {
        val failure = LinkErrorMapper.map(error(ContractNames.ERROR_PERMISSION_MISSING))
        assertEquals(LinkStatus.PERMISSION_MISSING, failure.status)
        assertTrue(failure.hint!!.contains("BYDMate Link on your phone"))
    }

    @Test
    fun `not_allowed reasons with their own status keep that status`() {
        assertEquals(
            LinkStatus.HAS_ATTENDEES,
            LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, ContractNames.REASON_HAS_ATTENDEES)).status,
        )
        assertEquals(
            LinkStatus.NOT_ORGANIZER,
            LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, ContractNames.REASON_NOT_ORGANIZER)).status,
        )
        assertEquals(
            LinkStatus.READ_ONLY_CALENDAR,
            LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, ContractNames.REASON_READ_ONLY_CALENDAR)).status,
        )
    }

    @Test
    fun `not_found and outcome_unknown keep their status`() {
        assertEquals(LinkStatus.NOT_FOUND, LinkErrorMapper.map(error(ContractNames.ERROR_NOT_FOUND)).status)
        assertEquals(LinkStatus.OUTCOME_UNKNOWN, LinkErrorMapper.map(error(ContractNames.ERROR_OUTCOME_UNKNOWN)).status)
    }

    @Test
    fun `failed with link_rejected offers SMS`() {
        val failure = LinkErrorMapper.map(error(ContractNames.ERROR_FAILED, ContractNames.REASON_LINK_REJECTED))
        assertEquals(LinkStatus.FAILED, failure.status)
        assertTrue(failure.offerSms)
        assertTrue(failure.hint!!.contains("SMS"))
    }

    @Test
    fun `failed with other reasons does not offer SMS and keeps the wire reason`() {
        val failure = LinkErrorMapper.map(error(ContractNames.ERROR_FAILED, ContractNames.REASON_RADIO_ERROR))
        assertEquals(LinkStatus.FAILED, failure.status)
        assertFalse(failure.offerSms)
        assertEquals(ContractNames.REASON_RADIO_ERROR, failure.detailReason)
    }

    @Test
    fun `rate_limited maps to failed with a hint giving the wait from retry_after_ms`() {
        val failure = LinkErrorMapper.map(
            error(ContractNames.ERROR_NOT_ALLOWED, ContractNames.REASON_RATE_LIMITED, retryAfterMs = 41_500),
        )
        assertEquals(LinkStatus.FAILED, failure.status)
        assertEquals(41_500L, failure.retryAfterMs)
        // 41.5 s rounds up to a 42 s wait in the hint.
        assertTrue(failure.hint!!.contains("42 s"))
        val noWait = LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, ContractNames.REASON_RATE_LIMITED))
        assertEquals(LinkStatus.FAILED, noWait.status)
        assertNull(noWait.retryAfterMs)
        assertTrue(noWait.hint!!.contains("Wait"))
    }

    @Test
    fun `busy maps to failed carrying retry_after_ms`() {
        val failure = LinkErrorMapper.map(error(ContractNames.ERROR_BUSY, retryAfterMs = 2_000))
        assertEquals(LinkStatus.FAILED, failure.status)
        assertEquals(2_000L, failure.retryAfterMs)
        assertEquals(ContractNames.ERROR_BUSY, failure.detailReason)
    }

    @Test
    fun `everything else maps to failed`() {
        assertEquals(LinkStatus.FAILED, LinkErrorMapper.map(error(ContractNames.ERROR_INTERNAL)).status)
        assertEquals(LinkStatus.FAILED, LinkErrorMapper.map(error(ContractNames.ERROR_BAD_REQUEST)).status)
        assertEquals(
            LinkStatus.FAILED,
            LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, ContractNames.REASON_NO_REPLY_ACTION)).status,
        )
        assertEquals(
            LinkStatus.FAILED,
            LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, "some_future_reason")).status,
        )
    }

    @Test
    fun `a refusal for a missing notification action keeps its reason`() {
        for (reason in listOf(ContractNames.REASON_NO_REPLY_ACTION, ContractNames.REASON_NO_MARK_READ_ACTION)) {
            val failure = LinkErrorMapper.map(error(ContractNames.ERROR_NOT_ALLOWED, reason))
            assertEquals(LinkStatus.FAILED, failure.status)
            assertEquals(reason, failure.detailReason)
        }
    }

    @Test
    fun `an unknown error code is treated as failed`() {
        val failure = LinkErrorMapper.map(error("totally_new_code"))
        assertEquals(LinkStatus.FAILED, failure.status)
    }

    @Test
    fun `no contract error ever maps to a not_allowed status`() {
        val codes = listOf(
            ContractNames.ERROR_BAD_REQUEST, ContractNames.ERROR_UNKNOWN_OP, ContractNames.ERROR_UNAVAILABLE,
            ContractNames.ERROR_PERMISSION_MISSING, ContractNames.ERROR_NOT_FOUND, ContractNames.ERROR_NOT_ALLOWED,
            ContractNames.ERROR_BUSY, ContractNames.ERROR_FAILED, ContractNames.ERROR_OUTCOME_UNKNOWN,
            ContractNames.ERROR_INTERNAL, "unknown_code",
        )
        val reasons = listOf(
            ContractNames.REASON_NO_REPLY_ACTION, ContractNames.REASON_LINK_REJECTED, ContractNames.REASON_RATE_LIMITED,
            ContractNames.REASON_NO_MARK_READ_ACTION, ContractNames.REASON_READ_ONLY_CALENDAR,
            ContractNames.REASON_NOT_ORGANIZER, ContractNames.REASON_HAS_ATTENDEES, ContractNames.REASON_NO_SIM,
            ContractNames.REASON_RADIO_OFF, ContractNames.REASON_RADIO_ERROR, ContractNames.REASON_TIMEOUT,
            "future_reason",
        )
        for (code in codes) {
            for (reason in reasons) {
                val failure = LinkErrorMapper.map(error(code, reason, retryAfterMs = 100))
                assertFalse("code=$code reason=$reason must not yield not_allowed", failure.status.wire == "not_allowed")
                // CAL-17: detailReason is a canonical wire value, except that a failure keeps
                // the phone's unknown detail.reason verbatim so callers can branch on it.
                val detail = failure.detailReason
                if (detail != null) {
                    assertTrue(
                        "detailReason '$detail' for code=$code reason=$reason is neither canonical nor the kept input",
                        detail in WIRE_VALUES ||
                            ((failure.status == LinkStatus.FAILED || failure.status == LinkStatus.PHONE_UNAVAILABLE) &&
                                detail == reason),
                    )
                }
            }
        }
    }

    @Test
    fun `unavailable keeps an unknown phone reason verbatim and names the notification hint`() {
        // CAL-17/IOP-04: unavailable no longer drops a reason outside the LP.9 pair. A known
        // phone-side problem still gets its way-out hint; an unknown one gets none invented.
        val lost = LinkErrorMapper.map(error(ContractNames.ERROR_UNAVAILABLE, "notification_access_lost"))
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, lost.status)
        assertEquals("notification_access_lost", lost.detailReason)
        assertTrue(lost.hint.orEmpty().contains("Notification access"))

        val future = LinkErrorMapper.map(error(ContractNames.ERROR_UNAVAILABLE, "future_reason"))
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, future.status)
        assertEquals("future_reason", future.detailReason)
        assertNull(future.hint)
    }

    @Test
    fun `clock mismatch failure carries the fix-the-clock hint`() {
        val failure = LinkErrorMapper.clockMismatch()
        assertEquals(LinkStatus.CLOCK_MISMATCH, failure.status)
        assertTrue(failure.hint!!.contains("clock"))
    }

    @Test
    fun `phone unavailable helper names the missing session`() {
        val failure = LinkErrorMapper.phoneUnavailable()
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failure.status)
        assertEquals("no_session", failure.detailReason)
    }

    private companion object {
        val WIRE_VALUES: Set<String> = setOf(
            "bad_request", "unknown_op", "unavailable", "permission_missing", "not_found", "not_allowed",
            "busy", "failed", "outcome_unknown", "internal",
            "no_reply_action", "link_rejected", "rate_limited", "no_mark_read_action", "read_only_calendar",
            "not_organizer", "has_attendees", "no_sim", "radio_off", "radio_error", "timeout", "no_session",
            "series_not_synced", "series_has_exceptions", "series_has_rdate", "calendar_not_synced",
        )
    }
}
