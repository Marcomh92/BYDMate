package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarCalendarsResponse
import com.bydmate.app.phonelink.protocol.CalendarEventsResponse
import com.bydmate.app.phonelink.protocol.CalendarItemKind
import com.bydmate.app.phonelink.protocol.CallsCodecs
import com.bydmate.app.phonelink.protocol.CallsMissedPush
import com.bydmate.app.phonelink.protocol.CallsStatePush
import com.bydmate.app.phonelink.protocol.CallStateKind
import com.bydmate.app.phonelink.protocol.ClosingReason
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.EventAvailability
import com.bydmate.app.phonelink.protocol.EventStatus
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkCalendar
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.LinkEvent
import com.bydmate.app.phonelink.protocol.LinkThread
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesActiveResponse
import com.bydmate.app.phonelink.protocol.MessagesPostedPush
import com.bydmate.app.phonelink.protocol.MessagesRemovedPush
import com.bydmate.app.phonelink.protocol.RemovedReason
import com.bydmate.app.phonelink.protocol.SelfStatus
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SessionKeys
import com.bydmate.app.phonelink.protocol.ThreadMessage
import com.bydmate.app.phonelink.protocol.ThreadSender
import io.mockk.mockk
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [LinkClient] integration over a pipe transport with the scripted [FakePhoneServer] as the
 * phone role: hello -> persisted capabilities, every push fan-out to [LinkPushBus] (and from
 * the bus into [LinkCalendarCache]), `session.changed` -> a real `session.status` request
 * whose response is applied and persisted, reload/clear of the persisted snapshot, and the
 * integrated first exchange in wire order.
 *
 * Logic verified: session.changed status refresh + persistence/reload/clear, messages.posted/
 * removed, calendar.changed (bus and cache collector), calls.state/missed fan-out,
 * session.closing ending the session, the first-exchange order
 * hello -> settings -> messages.active -> calendars -> events with applied settings and a
 * populated cache, and trace content-freeness for sentinel-bearing payloads driven through
 * the real client (the sentinels reach the client as phone content but must appear in no
 * trace entry). Real threads with bounded polling waits (manager-test pattern); the client
 * ticker is 200 ms so the session stays live without a ping in these short runs.
 * Bugs documented: none.
 */
class LinkClientIntegrationTest {

    private class PipeTransport : LinkTransportConnection {
        val carToPhoneOut = PipedOutputStream()
        val phoneIn = PipedInputStream(carToPhoneOut, 65_536)
        val phoneToCarOut = PipedOutputStream()
        val carIn = PipedInputStream(phoneToCarOut, 65_536)

        override val input = carIn
        override val output = carToPhoneOut

        @Volatile
        var closed = false

        override fun close() {
            closed = true
            runCatching { carToPhoneOut.close() }
            runCatching { phoneToCarOut.close() }
        }
    }

    /** One running client session against one scripted phone pump. */
    private inner class Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fake = FakePhoneServer()
        val lock = Any()
        val transport = PipeTransport()
        val phoneWriter = FrameWriter(transport.phoneToCarOut)
        val trace = LinkTrace { 0L }
        val settings = AssistantSettings(FakeSharedPreferences())
        val capabilitiesStore = LinkCapabilitiesStore(settings, wallClock = { FIXED_NOW_MS })
        val bus = LinkPushBus(scope)
        val clockSync = LinkClockSync(wallClock = { FIXED_NOW_MS }, logWarn = {})
        val client = LinkClient(
            capabilitiesStore = capabilitiesStore,
            clockSync = clockSync,
            trace = trace,
            pushBus = bus,
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            monotonic = LinkClock { System.nanoTime() / 1_000_000 },
            wallClock = { FIXED_NOW_MS },
        )
        val router: LinkBackendRouter = LinkBackendRouter(
            real = LinkRpc(client, clockSync),
            fake = null,
            debugEnabled = false,
        )

        private val pumpThread = Thread {
            try {
                val reader = FrameReader(transport.phoneIn)
                while (!transport.closed) {
                    val body = reader.readSecureFrame() ?: break
                    synchronized(lock) {
                        val replies = fake.onSecureBody(body)
                        replies.forEach { phoneWriter.writeSecureFrame(it) }
                    }
                }
            } catch (@Suppress("SwallowedException") e: Exception) {
                // Stream ended or transport closed: the pump is done.
            }
        }.apply { isDaemon = true; start() }

        fun keys(): SessionKeys {
            val hs = CarHandshake(Lp14Vectors.pairingKeyK, Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
            hs.start(1_000L)
            val challenge = fake.onPlainBody(hs.pollOutbound()!!)!!
            hs.onPlainFrame(challenge, 1_001L)
            val ok = fake.onPlainBody(hs.pollOutbound()!!)!!
            return (hs.onPlainFrame(ok, 1_002L) as HandshakeResult.Ready).keys
        }

        /** Starts the client session run; the caller awaits its end under a timeout. */
        fun runClient() = scope.async {
            client.openAndRun(
                transport,
                keys(),
                SessionHelloRequest(carVersion = "3.0.0", carName = "Test Car"),
                "Test Phone",
            )
        }

        /** Pushes one phone->car secure message; sealing and writing stay under [lock]. */
        fun push(op: String, body: JsonValue.Obj) {
            synchronized(lock) {
                phoneWriter.writeSecureFrame(fake.push(op, body))
            }
        }

        fun receivedOps(): List<String> = synchronized(lock) { fake.receivedRequests.map { it.op } }

        fun awaitTrue(description: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(15)
            }
            fail("timed out waiting for: $description")
        }

        fun close() {
            transport.close()
            scope.cancel()
            pumpThread.join(2_000)
        }
    }

    private fun sentinelThread() = LinkThread(
        threadId = "t-sentinel",
        app = "com.whatsapp",
        appLabel = "WhatsApp",
        group = false,
        title = "Zo\u00EB Sentinel",
        messages = listOf(
            ThreadMessage(tsMs = 1L, from = "Zo\u00EB Sentinel", text = "SENTINEL-TEXT-7f3a invented"),
        ),
        canReply = true,
        canMarkRead = true,
        sender = ThreadSender(name = "Zo\u00EB Sentinel", number = "+31699999999"),
    )

    private fun scriptCalendarResponses(fake: FakePhoneServer) {
        fake.scriptedResponses[ContractNames.OP_CALENDAR_CALENDARS] = CalendarCodecs.encodeCalendarsResponse(
            CalendarCalendarsResponse(
                calendars = listOf(
                    LinkCalendar(
                        calendarId = "cal-1",
                        name = "Invented",
                        accountName = "invented@example.invalid",
                        accountType = "invented",
                        writable = true,
                        visible = true,
                        primary = true,
                    ),
                ),
            ),
        )
        fake.scriptedResponses[ContractNames.OP_CALENDAR_EVENTS] = CalendarCodecs.encodeEventsResponse(
            CalendarEventsResponse(
                events = listOf(
                    LinkEvent(
                        eventId = "evt-1",
                        calendarId = "cal-1",
                        title = "Invented event",
                        beginMs = FIXED_NOW_MS,
                        endMs = FIXED_NOW_MS + 900_000L,
                        allDay = false,
                        online = false,
                        status = EventStatus.CONFIRMED,
                        selfStatus = SelfStatus.ORGANIZER,
                        attendees = emptyList(),
                        attendeeCount = 0,
                        recurring = false,
                        availability = EventAvailability.BUSY,
                        kind = CalendarItemKind.EVENT,
                        hasNotes = false,
                    ),
                ),
                truncated = false,
            ),
        )
    }

    /** Bus collectors subscribed for one integration run. */
    private inner class PushCollectors(harness: Harness) {
        val posted = CopyOnWriteArrayList<PhoneMessageThread>()
        val removed = CopyOnWriteArrayList<PhoneMessagesRemoved>()
        val states = CopyOnWriteArrayList<PhoneCallStateEvent>()
        val missed = CopyOnWriteArrayList<PhoneMissedCall>()
        val calendarChanges = CopyOnWriteArrayList<Unit>()

        init {
            harness.scope.launch { harness.bus.messagesPosted.collect { posted += it } }
            harness.scope.launch { harness.bus.messagesRemoved.collect { removed += it } }
            harness.scope.launch { harness.bus.callState.collect { states += it } }
            harness.scope.launch { harness.bus.callMissed.collect { missed += it } }
            harness.scope.launch { harness.bus.calendarChanged.collect { calendarChanges += it } }
        }
    }

    private fun calendarCache(harness: Harness) = LinkCalendarCache(
        source = LinkCalendarSource(harness.router),
        pushBus = harness.bus,
        clockSync = harness.clockSync,
        contentGate = LinkContentGate(harness.scope, wallClock = { FIXED_NOW_MS }),
        scope = harness.scope,
        linkState = harness.client.state,
        monotonicMs = { System.nanoTime() / 1_000_000 },
        wallClock = { FIXED_NOW_MS },
    )

    private fun firstExchange(harness: Harness): Pair<LinkPairingStore, LinkCalendarCache> {
        val cache = calendarCache(harness)
        val pairingStore = LinkPairingStore(FakeSharedPreferences(), mockk(relaxed = true))
        LinkFirstExchange(
            backend = harness.router,
            client = harness.client,
            settings = harness.settings,
            pairingStore = pairingStore,
            pushBus = harness.bus,
            calendarCache = cache,
            trace = harness.trace,
            scope = harness.scope,
        )
        return pairingStore to cache
    }

    private fun pushMessageAndCallPushes(harness: Harness, collectors: PushCollectors) {
        // Push fan-out, including sentinel-bearing phone content.
        harness.push(
            ContractNames.PUSH_MESSAGES_POSTED,
            MessagesCodecs.encodePostedPush(MessagesPostedPush(sentinelThread())),
        )
        harness.awaitTrue("messages.posted fanned out") { collectors.posted.isNotEmpty() }
        assertEquals("t-sentinel", collectors.posted.single().threadId)
        assertEquals("SENTINEL-TEXT-7f3a invented", collectors.posted.single().messages.single().text)

        harness.push(
            ContractNames.PUSH_MESSAGES_REMOVED,
            MessagesCodecs.encodeRemovedPush(MessagesRemovedPush("t-sentinel", RemovedReason.READ)),
        )
        harness.push(
            ContractNames.PUSH_CALLS_STATE,
            CallsCodecs.encodeStatePush(
                CallsStatePush(CallStateKind.RINGING, tsMs = 7L, number = "+31699999999", name = "Zo\u00EB Sentinel"),
            ),
        )
        harness.push(
            ContractNames.PUSH_CALLS_MISSED,
            CallsCodecs.encodeMissedPush(CallsMissedPush(tsMs = 9L, number = "+31699999999")),
        )
        harness.awaitTrue("removed/state/missed fanned out") {
            collectors.removed.isNotEmpty() && collectors.states.isNotEmpty() && collectors.missed.isNotEmpty()
        }
        assertEquals(PhoneRemovedReason.READ, collectors.removed.single().reason)
        assertEquals(PhoneCallState.RINGING, collectors.states.single().state)
        assertEquals(9L, collectors.missed.single().tsMs)
    }

    private fun pushCalendarChanged(harness: Harness, cache: LinkCalendarCache, collectors: PushCollectors) {
        // calendar.changed: bus fan-out and the cache's own push collector refresh.
        harness.push(ContractNames.PUSH_CALENDAR_CHANGED, JsonValue.Obj(emptyMap()))
        harness.awaitTrue("calendar.changed reached the bus") { collectors.calendarChanges.isNotEmpty() }
        harness.awaitTrue("calendar.changed refreshed the cache") { cache.events.value.isNotEmpty() }
        assertEquals(listOf("cal-1"), cache.calendars.value.map { it.calendarId })
        assertEquals(listOf("evt-1"), cache.events.value.map { it.eventId })
    }

    private fun refreshStatusOnSessionChanged(harness: Harness) {
        // session.changed -> exactly one session.status request -> applied + persisted.
        val statusRequestsBefore = harness.receivedOps().count { it == ContractNames.OP_SESSION_STATUS }
        synchronized(harness.lock) {
            harness.fake.status = harness.fake.status.copy(phoneVersion = "9.9.9")
        }
        harness.push(ContractNames.PUSH_SESSION_CHANGED, JsonValue.Obj(emptyMap()))
        harness.awaitTrue("session.status issued after session.changed") {
            harness.receivedOps().count { it == ContractNames.OP_SESSION_STATUS } == statusRequestsBefore + 1
        }
        harness.awaitTrue("capabilities updated from session.status") {
            harness.client.capabilities.value.phoneVersion == "9.9.9"
        }
        // Persistence survives a fresh store over the same preferences...
        val reloaded = LinkCapabilitiesStore(harness.settings, wallClock = { FIXED_NOW_MS }).load()
        assertEquals("9.9.9", reloaded.phoneVersion)
        assertTrue(reloaded.hasState)
        assertTrue(reloaded.permissionGranted("calendar"))
        // ...and clear (the unpair path) drops it.
        harness.capabilitiesStore.clear()
        harness.client.clearCapabilities()
        assertFalse(LinkCapabilitiesStore(harness.settings, wallClock = { FIXED_NOW_MS }).load().hasState)
        assertEquals(LinkCapabilities.empty(), harness.client.capabilities.value)
    }

    private fun assertTraceHidesSentinels(harness: Harness) {
        // Sentinel hygiene over the real path: the trace saw the pushes (ops recorded)
        // but no sentinel content from any payload may appear in any entry.
        harness.awaitTrue("pushes traced") {
            harness.trace.snapshot().any { it.op == ContractNames.PUSH_MESSAGES_POSTED }
        }
        val rendered = harness.trace.snapshot().joinToString("\n") {
            "${it.op}|${it.direction.wire}|${it.bytes}|${it.latencyMs}|${it.errorCode}"
        }
        for (sentinel in listOf("SENTINEL-TEXT-7f3a", "Zo\u00EB Sentinel", "+31699999999", "906bc1880688")) {
            assertFalse("trace leaked sentinel: $sentinel", rendered.contains(sentinel))
        }
    }

    @Test(timeout = 60_000)
    fun `client fans out pushes, refreshes status on session changed, persists and traces without content`() =
        runBlocking {
            val harness = Harness()
            try {
                scriptCalendarResponses(harness.fake)
                val cache = calendarCache(harness)
                val collectors = PushCollectors(harness)
                val run = harness.runClient()
                harness.awaitTrue("connected state") { harness.client.state.value is LinkState.Connected }
                assertEquals("1.0.0", harness.client.capabilities.value.phoneVersion)
                assertEquals("1.0.0", harness.capabilitiesStore.load().phoneVersion)

                pushMessageAndCallPushes(harness, collectors)
                pushCalendarChanged(harness, cache, collectors)
                refreshStatusOnSessionChanged(harness)
                assertTraceHidesSentinels(harness)

                // session.closing ends the session with the pushed reason.
                harness.push(
                    ContractNames.PUSH_SESSION_CLOSING,
                    SessionCodecs.encodeClosingPush(ClosingReason.UNPAIRED),
                )
                val end = withTimeout(10_000) { run.await() }
                assertEquals(LinkSessionEnd.Closing(ClosingReason.UNPAIRED), end)
            } finally {
                harness.close()
            }
        }

    @Test(timeout = 60_000)
    fun `integrated first exchange runs hello settings active calendars events in order`() = runBlocking {
        val harness = Harness()
        try {
            scriptCalendarResponses(harness.fake)
            harness.fake.scriptedResponses[ContractNames.OP_MESSAGES_ACTIVE] =
                MessagesCodecs.encodeActiveResponse(MessagesActiveResponse(threads = listOf(sentinelThread())))

            val (pairingStore, cache) = firstExchange(harness)
            val activeThreads = CopyOnWriteArrayList<List<PhoneMessageThread>>()
            harness.scope.launch { harness.bus.messagesActive.collect { activeThreads += it } }

            val run = harness.runClient()
            harness.awaitTrue("first exchange completed through calendar events") {
                harness.receivedOps().takeLast(5) == listOf(
                    ContractNames.OP_SESSION_HELLO,
                    ContractNames.OP_SESSION_SETTINGS,
                    ContractNames.OP_MESSAGES_ACTIVE,
                    ContractNames.OP_CALENDAR_CALENDARS,
                    ContractNames.OP_CALENDAR_EVENTS,
                ) && cache.events.value.isNotEmpty()
            }
            // Full wire order from the first request the phone saw.
            assertEquals(
                listOf(
                    ContractNames.OP_SESSION_HELLO,
                    ContractNames.OP_SESSION_SETTINGS,
                    ContractNames.OP_MESSAGES_ACTIVE,
                    ContractNames.OP_CALENDAR_CALENDARS,
                    ContractNames.OP_CALENDAR_EVENTS,
                ),
                harness.receivedOps().take(5),
            )
            // Settings were applied by the phone and the snapshot persisted...
            assertNotNull(pairingStore.captureSettings())
            // ...the backlog was fanned out...
            harness.awaitTrue("messages.active fanned out to the bus") { activeThreads.isNotEmpty() }
            assertEquals(listOf("t-sentinel"), activeThreads.single().map { it.threadId })
            // ...and the cache is populated.
            assertEquals(listOf("cal-1"), cache.calendars.value.map { it.calendarId })
            assertEquals(listOf("evt-1"), cache.events.value.map { it.eventId })

            harness.push(
                ContractNames.PUSH_SESSION_CLOSING,
                SessionCodecs.encodeClosingPush(ClosingReason.SHUTDOWN),
            )
            val end = withTimeout(10_000) { run.await() }
            assertEquals(LinkSessionEnd.Closing(ClosingReason.SHUTDOWN), end)
        } finally {
            harness.close()
        }
    }

}

private const val FIXED_NOW_MS: Long = 1_797_638_400_000L
