package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.testkit.GoldenLinkSessionHarness
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSendStatus
import com.bydmate.app.phonelink.protocol.ContractNames
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-19b golden scenarios over a real link session: S35/S46-shaped calendar and message flows
 * driven through the production `LinkCalendarSource`/`LinkMessagesSource` over a real
 * [com.bydmate.app.phonelink.LinkClient] session against the strict
 * [com.bydmate.app.phonelink.FakePhoneServer] (seeded from `phonelink/transcripts.json`).
 * Framing, handshake crypto, codecs, capability gating and the fake's LP.9 validation all
 * run for real; only the transport is an in-memory pipe, exactly as in
 * `LinkClientIntegrationTest`.
 *
 * Logic verified: hello-first wire order, seeded calendars/events reads, a calendar create
 * that the strict fake accepts and re-reads, a messages.reply the fake accepts as SENT, and
 * the fake's strict rejection of a reply on a no-reply thread.
 */
class GoldenLinkSessionTest {

    /** Seed window covering evt-weekly (1797840000000) through evt-allday (1798070400000). */
    private val windowFromMs = 1797800000000L
    private val windowToMs = 1798200000000L

    private suspend fun GoldenLinkSessionHarness.awaitCalendars(): LinkResult<List<com.bydmate.app.phonelink.PhoneCalendar>> {
        var last: LinkResult<List<com.bydmate.app.phonelink.PhoneCalendar>>? = null
        repeat(40) {
            last = withTimeoutOrNull(2_000) { calendarSource.calendars() }
            if (last is LinkResult.Ok) return last
            Thread.sleep(100)
        }
        return last ?: error("calendars() never completed")
    }

    @Test
    fun `S35-shaped calendar read create and re-read over the real link session`() = runBlocking {
        val harness = GoldenLinkSessionHarness()
        harness.start()
        try {
            val calendars = harness.awaitCalendars()
            assertTrue("calendars read succeeds: $calendars", calendars is LinkResult.Ok)
            val calendarList = (calendars as LinkResult.Ok).value
            assertTrue("seeded cal-1 is listed: $calendarList", calendarList.any { it.calendarId == "cal-1" && it.name == "Invented" })
            assertEquals("session.hello is the first wire op", ContractNames.OP_SESSION_HELLO, harness.receivedOps().first())

            val events = withTimeoutOrNull(5_000) { harness.calendarSource.events(windowFromMs, windowToMs) }
            assertTrue("events read succeeds: $events", events is LinkResult.Ok)
            val titles = (events as LinkResult.Ok).value.events.map { it.title }
            assertTrue("seeded evt-weekly read back: $titles", "Invented weekly" in titles)
            assertTrue("seeded evt-single read back: $titles", "Invented single" in titles)

            val draft = PhoneEventDraft(
                calendarId = "cal-1",
                title = "Golden invented lunch",
                beginMs = 1798100000000L,
                endMs = 1798103600000L,
                tz = "Europe/Amsterdam",
                availability = PhoneAvailability.BUSY,
                kind = PhoneItemKind.EVENT,
            )
            val created = withTimeoutOrNull(5_000) { harness.calendarSource.create("golden-op-create-1", draft) }
            assertTrue("strict fake accepts the create: $created", created is LinkResult.Ok)
            assertTrue(
                "calendar.create reached the wire",
                ContractNames.OP_CALENDAR_CREATE in harness.receivedOps(),
            )

            val reread = withTimeoutOrNull(5_000) { harness.calendarSource.events(windowFromMs, windowToMs) }
            assertTrue("re-read succeeds: $reread", reread is LinkResult.Ok)
            val rereadTitles = (reread as LinkResult.Ok).value.events.map { it.title }
            assertTrue("created event is read back: $rereadTitles", "Golden invented lunch" in rereadTitles)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `S46-shaped thread read and reply over the real link session, no-reply thread rejected`() = runBlocking {
        val harness = GoldenLinkSessionHarness()
        harness.start()
        try {
            val started = harness.awaitCalendars()
            assertTrue("session is up before message reads: $started", started is LinkResult.Ok)

            val active = withTimeoutOrNull(5_000) { harness.messagesSource.active() }
            assertTrue("messages.active succeeds: $active", active is LinkResult.Ok)
            val threads = (active as LinkResult.Ok).value
            assertTrue("seeded t-reply listed: $threads", threads.any { it.threadId == "t-reply" })

            val replied = withTimeoutOrNull(5_000) {
                harness.messagesSource.reply("golden-op-reply-1", "t-reply", "Invented golden reply")
            }
            assertTrue("strict fake accepts the reply: $replied", replied is LinkResult.Ok)
            assertEquals(PhoneSendStatus.SENT, (replied as LinkResult.Ok).value)
            assertTrue(
                "messages.reply reached the wire",
                ContractNames.OP_MESSAGES_REPLY in harness.receivedOps(),
            )

            val rejected = withTimeoutOrNull(5_000) {
                harness.messagesSource.reply("golden-op-reply-2", "t-noreply", "Invented golden reply")
            }
            assertTrue(
                "reply on a can_reply=false thread is rejected by the strict fake: $rejected",
                rejected is LinkResult.Err,
            )
        } finally {
            harness.close()
        }
    }
}
