package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CapabilityInfo
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesReplyResponse
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SendStatus
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.SetupFlags
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plan section 4.3.4 car-side request rules through [LinkRpc] over a mocked [LinkClient].
 *
 * Logic verified: capability gating without a request (no session, unsupported, permission
 * missing with hint), clock-mismatch write refusal, busy retried once after retry_after_ms,
 * write timeout/closed -> outcome_unknown with no automatic retry (the caller re-issues the
 * same op_key body), read timeout -> failed, replayed write -> already-done flag carried on
 * the Ok outcome, and error replies mapped by [LinkErrorMapper].
 * Bugs documented: none.
 */
class LinkRpcTest {

    private val client = mockk<LinkClient>()
    private var wallNow = 1_000_000L
    private val clockSync = LinkClockSync(wallClock = { wallNow }, logWarn = {})
    private val delays = mutableListOf<Long>()
    private val rpc = LinkRpc(client, clockSync, suspendFor = { delays += it })

    private val emptyBody = JsonValue.Obj(emptyMap())
    private val status = SessionStatus(
        phoneApp = "BYDMate Link",
        phoneVersion = "1.0.0",
        protoMinor = 0,
        androidSdk = 36,
        nowMs = 1_000_000L,
        tz = "Europe/Amsterdam",
        capabilities = mapOf(
            ContractNames.CAP_MESSAGES to CapabilityInfo(1, CapabilityStatus.READY),
            ContractNames.CAP_CALENDAR to CapabilityInfo(1, CapabilityStatus.NEEDS_PERMISSION, listOf("calendar")),
            ContractNames.CAP_CALLS to CapabilityInfo(1, CapabilityStatus.DISABLED),
        ),
        setup = SetupFlags(autoStart = true, notificationAccess = true),
    )

    private fun stubStatus(value: SessionStatus?) {
        every { client.currentStatus() } returns value
    }

    private fun failureOf(outcome: BackendOutcome): LinkFailure = (outcome as BackendOutcome.Err).failure

    @Test
    fun `no session answers phone_unavailable without sending a request`() = runTest {
        stubStatus(null)
        val outcome = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_ACTIVE, emptyBody, write = false)
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failureOf(outcome).status)
        coVerify(exactly = 0) { client.request(any(), any()) }
    }

    @Test
    fun `capability missing from the hello counts as unsupported and no request is sent`() = runTest {
        stubStatus(status)
        val outcome = rpc.call(ContractNames.CAP_SMS, Operation.SMS_SEND, emptyBody, write = true)
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failureOf(outcome).status)
        assertEquals(ContractNames.STATE_UNSUPPORTED, failureOf(outcome).detailReason)
        coVerify(exactly = 0) { client.request(any(), any()) }
    }

    @Test
    fun `needs_permission answers permission_missing with the hint and no request`() = runTest {
        stubStatus(status)
        val outcome = rpc.call(ContractNames.CAP_CALENDAR, Operation.CALENDAR_EVENTS, emptyBody, write = false)
        val failure = failureOf(outcome)
        assertEquals(LinkStatus.PERMISSION_MISSING, failure.status)
        assertEquals(listOf("calendar"), failure.missingPermissions)
        assertTrue(failure.hint!!.contains("calendar"))
        coVerify(exactly = 0) { client.request(any(), any()) }
    }

    @Test
    fun `disabled capability answers phone_unavailable without a request`() = runTest {
        stubStatus(status)
        val outcome = rpc.call(ContractNames.CAP_CALLS, Operation.CALL_LOG_QUERY, emptyBody, write = false)
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failureOf(outcome).status)
        coVerify(exactly = 0) { client.request(any(), any()) }
    }

    @Test
    fun `L7 a capability that is off or unsupported on the phone does not read as not connected`() = runTest {
        stubStatus(status)
        val off = failureOf(rpc.call(ContractNames.CAP_CALLS, Operation.CALL_LOG_QUERY, emptyBody, write = false))
        val unsupported = failureOf(rpc.call(ContractNames.CAP_SMS, Operation.SMS_SEND, emptyBody, write = true))
        stubStatus(null)
        val noSession = failureOf(rpc.call(ContractNames.CAP_CALLS, Operation.CALL_LOG_QUERY, emptyBody, write = false))

        assertTrue(off.hint.orEmpty(), off.hint.orEmpty().contains("switched off on the phone"))
        assertTrue(unsupported.hint.orEmpty(), unsupported.hint.orEmpty().contains("Update BYDMate Link"))
        assertTrue(noSession.hint.orEmpty(), noSession.hint.orEmpty().contains("isn't connected"))
    }

    @Test
    fun `ready capability passes the response through and a null capability skips the gate`() = runTest {
        stubStatus(status)
        val body = JsonValue.Obj(mapOf("threads" to JsonValue.Arr(emptyList())))
        coEvery { client.request(Operation.MESSAGES_ACTIVE, any()) } returns SessionReply.Response(body)
        coEvery { client.request(Operation.SESSION_STATUS, any()) } returns SessionReply.Response(emptyBody)
        val read = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_ACTIVE, emptyBody, write = false)
        assertEquals(body, (read as BackendOutcome.Ok).body)
        assertFalse(read.replayed)
        val session = rpc.call(null, Operation.SESSION_STATUS, emptyBody, write = false)
        assertTrue(session is BackendOutcome.Ok)
    }

    @Test
    fun `busy is retried once after retry_after_ms and the result passes through`() = runTest {
        stubStatus(status)
        val body = JsonValue.Obj(mapOf("applied" to JsonValue.Arr(emptyList())))
        coEvery { client.request(any(), any()) } returnsMany listOf(
            SessionReply.Error(ContractError(ContractNames.ERROR_BUSY, retryAfterMs = 1_500)),
            SessionReply.Response(body),
        )
        val outcome = rpc.call(null, Operation.SESSION_SETTINGS, emptyBody, write = false)
        assertEquals(body, (outcome as BackendOutcome.Ok).body)
        assertEquals(listOf(1_500L), delays)
        coVerify(exactly = 2) { client.request(any(), any()) }
    }

    @Test
    fun `busy twice maps to failed and delays at most the default wait`() = runTest {
        stubStatus(status)
        coEvery { client.request(any(), any()) } returns SessionReply.Error(ContractError(ContractNames.ERROR_BUSY))
        val outcome = rpc.call(null, Operation.SESSION_STATUS, emptyBody, write = false)
        assertEquals(LinkStatus.FAILED, failureOf(outcome).status)
        assertEquals(listOf(500L), delays)
        coVerify(exactly = 2) { client.request(any(), any()) }
    }

    @Test
    fun `write timeout becomes outcome_unknown and is not retried automatically`() = runTest {
        stubStatus(status)
        val writeBody = JsonValue.Obj(mapOf(ContractNames.F_OP_KEY to JsonValue.Str("op-key-1")))
        coEvery { client.request(any(), any()) } returns SessionReply.TimedOut
        val outcome = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_REPLY, writeBody, write = true)
        assertEquals(LinkStatus.OUTCOME_UNKNOWN, failureOf(outcome).status)
        // Exactly one send: a retry is the caller's decision and must reuse this same body.
        coVerify(exactly = 1) { client.request(Operation.MESSAGES_REPLY, writeBody) }
    }

    @Test
    fun `read timeout becomes failed and closed read becomes phone_unavailable`() = runTest {
        stubStatus(status)
        coEvery { client.request(Operation.SESSION_STATUS, any()) } returns SessionReply.TimedOut
        val timedOut = rpc.call(null, Operation.SESSION_STATUS, emptyBody, write = false)
        assertEquals(LinkStatus.FAILED, failureOf(timedOut).status)
        coEvery { client.request(Operation.SESSION_STATUS, any()) } returns SessionReply.Closed
        val closed = rpc.call(null, Operation.SESSION_STATUS, emptyBody, write = false)
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failureOf(closed).status)
    }

    @Test
    fun `closed write becomes outcome_unknown`() = runTest {
        stubStatus(status)
        coEvery { client.request(any(), any()) } returns SessionReply.Closed
        val outcome = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_REPLY, emptyBody, write = true)
        assertEquals(LinkStatus.OUTCOME_UNKNOWN, failureOf(outcome).status)
        coVerify(exactly = 1) { client.request(any(), any()) }
    }

    @Test
    fun `no-session reply from a dropped session becomes phone_unavailable`() = runTest {
        stubStatus(status)
        coEvery { client.request(any(), any()) } returns SessionReply.NoSession
        val outcome = rpc.call(null, Operation.SESSION_STATUS, emptyBody, write = false)
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failureOf(outcome).status)
    }

    @Test
    fun `replayed write response carries the replayed flag for already_done`() = runTest {
        stubStatus(status)
        val replayedBody = JsonValue.Obj(mapOf(ContractNames.F_REPLAYED to JsonValue.Bool(true)))
        coEvery { client.request(any(), any()) } returns SessionReply.Response(replayedBody)
        val write = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_REPLY, emptyBody, write = true) as BackendOutcome.Ok
        assertTrue(write.replayed)
        val read = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_ACTIVE, emptyBody, write = false) as BackendOutcome.Ok
        // Reads ignore the flag: only writes report already_done.
        assertFalse(read.replayed)
    }

    @Test
    fun `replayed write maps to LinkStatus ALREADY_DONE through the production result API`() = runTest {
        // Production mapping under test: BackendOutcome.Ok(replayed) -> LinkResult via
        // LinkBackendRouter.encodeExecute (LinkMessagesSource.reply) -> LinkResult.status.
        fun replyBackend(replayed: Boolean) = object : LinkBackend {
            override suspend fun call(
                capability: String?,
                op: Operation,
                body: JsonValue.Obj,
                write: Boolean,
            ): BackendOutcome {
                val replyBody = MessagesCodecs.encodeReplyResponse(MessagesReplyResponse(SendStatus.SENT))
                val responseBody = JsonValue.Obj(
                    replyBody.fields + (ContractNames.F_REPLAYED to JsonValue.Bool(replayed)),
                )
                return BackendOutcome.Ok(responseBody, replayed = replayed)
            }
        }
        val bus = LinkPushBus(backgroundScope)
        val replayedResult = LinkMessagesSource(
            LinkBackendRouter(real = replyBackend(replayed = true), fake = null, debugEnabled = false),
            bus,
        ).reply(opKey = "op-key-1", threadId = "t-1", text = "invented reply")
        assertTrue(replayedResult is LinkResult.Ok)
        assertTrue((replayedResult as LinkResult.Ok<*>).replayed)
        assertEquals(LinkStatus.ALREADY_DONE, replayedResult.status)
        assertEquals("already_done", replayedResult.status.wire)

        val freshResult = LinkMessagesSource(
            LinkBackendRouter(real = replyBackend(replayed = false), fake = null, debugEnabled = false),
            bus,
        ).reply(opKey = "op-key-2", threadId = "t-1", text = "invented reply")
        assertEquals(LinkStatus.DONE, freshResult.status)
        // The extension preserves ALREADY_DONE through mapOk (replayed is carried over).
        assertEquals(LinkStatus.ALREADY_DONE, replayedResult.mapOk { it }.status)
    }

    @Test
    fun `clock mismatch above five minutes refuses writes but allows reads`() = runTest {
        stubStatus(status)
        clockSync.onPhoneTime(wallNow + 6 * 60_000L, "Europe/Amsterdam")
        assertTrue(clockSync.isClockMismatch())
        val write = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_REPLY, emptyBody, write = true)
        assertEquals(LinkStatus.CLOCK_MISMATCH, failureOf(write).status)
        coVerify(exactly = 0) { client.request(any(), any()) }
        coEvery { client.request(any(), any()) } returns SessionReply.Response(emptyBody)
        val read = rpc.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_ACTIVE, emptyBody, write = false)
        assertTrue(read is BackendOutcome.Ok)
    }

    @Test
    fun `error replies are mapped through the section 4_3_4 table`() = runTest {
        // Calendar is READY here: the shared fixture gates it as needs-permission, which would
        // answer before the request is ever sent and the error mapping never exercised.
        stubStatus(
            status.copy(
                capabilities = status.capabilities +
                    (ContractNames.CAP_CALENDAR to CapabilityInfo(1, CapabilityStatus.READY)),
            ),
        )
        coEvery { client.request(any(), any()) } returns SessionReply.Error(
            ContractError(
                code = ContractNames.ERROR_NOT_ALLOWED,
                detail = JsonValue.Obj(mapOf(ContractNames.F_REASON to JsonValue.Str(ContractNames.REASON_NOT_ORGANIZER))),
            ),
        )
        val outcome = rpc.call(ContractNames.CAP_CALENDAR, Operation.CALENDAR_DELETE, emptyBody, write = true)
        assertEquals(LinkStatus.NOT_ORGANIZER, failureOf(outcome).status)
    }

    @Test
    fun `CAL-17 update answered series_has_exceptions keeps the reason and its hint`() = runTest {
        // Through the real request path (not only the mapper): a calendar.update answered
        // with failed/series_has_exceptions surfaces that detail.reason verbatim with the
        // way-out hint, so the caller can tell the driver to edit the series on the phone.
        stubStatus(
            status.copy(
                capabilities = status.capabilities +
                    (ContractNames.CAP_CALENDAR to CapabilityInfo(1, CapabilityStatus.READY)),
            ),
        )
        coEvery { client.request(any(), any()) } returns SessionReply.Error(
            ContractError(
                code = ContractNames.ERROR_FAILED,
                detail = JsonValue.Obj(
                    mapOf(ContractNames.F_REASON to JsonValue.Str(ContractNames.REASON_SERIES_HAS_EXCEPTIONS)),
                ),
            ),
        )
        val outcome = rpc.call(ContractNames.CAP_CALENDAR, Operation.CALENDAR_UPDATE, emptyBody, write = true)
        val failure = failureOf(outcome)
        assertEquals(LinkStatus.FAILED, failure.status)
        assertEquals("series_has_exceptions", failure.detailReason)
        assertTrue(
            "known calendar refusals carry the way out: ${failure.hint}",
            failure.hint.orEmpty().contains("phone"),
        )
        coVerify(exactly = 1) { client.request(Operation.CALENDAR_UPDATE, any()) }
    }

    @Test
    fun `op keys are 128-bit base64url, valid for the codecs, and never repeat`() {
        val keys = (1..200).map { LinkOpKeys.newOpKey() }
        assertEquals(keys.size, keys.toSet().size)
        keys.forEach { key ->
            assertEquals(22, key.length)
            // Must satisfy the LP.6 op_key alphabet the write codecs enforce.
            assertTrue(Regex("[A-Za-z0-9._:-]{1,64}").matches(key))
        }
    }
}
