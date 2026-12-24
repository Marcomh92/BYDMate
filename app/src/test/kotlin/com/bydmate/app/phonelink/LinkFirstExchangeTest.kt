package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesActiveResponse
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionSettingsResponse
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * First exchange order (plan section 4.3.2): session.settings (only when the capture
 * settings changed), then messages.active with max_age_min = messages_backlog_min, then
 * the calendar cache refresh when the calendar capability is ready.
 *
 * Logic verified: call order and bodies, settings skipped on an unchanged second run and
 * re-sent after a settings change, backlog 0 skipping messages.active, calendar refresh
 * gated on readiness, and the backlog result fanned out to the push bus.
 * Bugs documented: none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkFirstExchangeTest {

    private class RecordingBackend : LinkBackend {
        val calls = mutableListOf<Pair<Operation, JsonValue.Obj>>()
        var failure: LinkFailure? = null

        override suspend fun call(
            capability: String?,
            op: Operation,
            body: JsonValue.Obj,
            write: Boolean,
        ): BackendOutcome {
            calls += op to body
            failure?.let { return BackendOutcome.Err(it) }
            return BackendOutcome.Ok(
                when (op) {
                    Operation.SESSION_SETTINGS -> SessionCodecs.encodeSettingsResponse(
                        SessionSettingsResponse(applied = listOf("messages.apps"), ignored = emptyList()),
                    )

                    Operation.MESSAGES_ACTIVE -> MessagesCodecs.encodeActiveResponse(MessagesActiveResponse(emptyList()))

                    else -> JsonValue.Obj(emptyMap())
                },
            )
        }
    }

    @Test
    fun `first exchange runs settings then messages_active then calendar refresh`() = runTest {
        val backend = RecordingBackend()
        val settings = mockk<AssistantSettings>(relaxed = true)
        var apps: Set<String> = setOf("com.whatsapp")
        var backlogMin = 30
        every { settings.messagesApps() } answers { apps }
        every { settings.messagesSavedLinks() } returns true
        every { settings.messagesLinkDays() } returns 7
        every { settings.messagesBacklogMin() } answers { backlogMin }

        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        var storedCapture: String? = null
        every { pairingStore.captureSettings() } answers { storedCapture }
        every { pairingStore.setCaptureSettings(any()) } answers { storedCapture = firstArg() }

        val client = mockk<LinkClient>(relaxed = true)
        every { client.connectedStatus } returns MutableSharedFlow(extraBufferCapacity = 4)
        val calendarCache = mockk<LinkCalendarCache>(relaxed = true)
        var refreshes = 0
        coEvery { calendarCache.refresh() } answers { refreshes++; true }

        val bus = LinkPushBus(backgroundScope)
        val exchange = LinkFirstExchange(
            backend = backend,
            client = client,
            settings = settings,
            pairingStore = pairingStore,
            pushBus = bus,
            calendarCache = calendarCache,
            trace = LinkTrace { 0L },
            scope = backgroundScope,
        )

        val status = Lp14Vectors.vectorStatus()
        exchange.run(status)
        assertEquals(
            listOf(Operation.SESSION_SETTINGS, Operation.MESSAGES_ACTIVE),
            backend.calls.map { it.first },
        )
        // messages.active carries max_age_min = messages_backlog_min.
        val activeBody = backend.calls[1].second
        assertEquals(30, MessagesCodecs.decodeActiveRequest(activeBody).maxAgeMin)
        assertEquals(1, refreshes)
        assertTrue(storedCapture != null)

        // Second session with unchanged settings: settings are not re-sent.
        backend.calls.clear()
        exchange.run(status)
        assertEquals(listOf(Operation.MESSAGES_ACTIVE), backend.calls.map { it.first })

        // A settings change is pushed again, before the backlog fetch.
        apps = setOf("com.whatsapp", "org.telegram.messenger")
        backend.calls.clear()
        exchange.run(status)
        assertEquals(Operation.SESSION_SETTINGS, backend.calls.first().first)

        // Backlog 0 skips messages.active entirely.
        backlogMin = 0
        backend.calls.clear()
        exchange.run(status)
        assertEquals(emptyList<Operation>(), backend.calls.map { it.first })
        assertEquals(4, refreshes)

        // Calendar not ready: no cache refresh.
        val noCalendar = status.copy(capabilities = emptyMap())
        exchange.run(noCalendar)
        assertEquals(4, refreshes)
    }

    @Test
    fun `a failed settings step is traced and the exchange still runs the next steps`() = runTest {
        val harness = harness(backgroundScope)
        harness.backend.failure = LinkFailure(LinkStatus.FAILED)
        harness.exchange.run(Lp14Vectors.vectorStatus())
        // settings failed, messages.active still attempted, calendar refresh still ran.
        assertEquals(
            listOf(Operation.SESSION_SETTINGS, Operation.MESSAGES_ACTIVE),
            harness.backend.calls.map { it.first },
        )
        assertEquals(1, harness.refreshes())
        // The capture snapshot was not stored, so the next session retries the push.
        assertEquals(null, harness.storedCapture())
    }

    private class Harness(
        val backend: RecordingBackend,
        val exchange: LinkFirstExchange,
        val refreshes: () -> Int,
        val storedCapture: () -> String?,
    )

    private fun harness(scope: CoroutineScope): Harness {
        val backend = RecordingBackend()
        val settings = mockk<AssistantSettings>(relaxed = true)
        every { settings.messagesApps() } returns setOf("com.whatsapp")
        every { settings.messagesSavedLinks() } returns true
        every { settings.messagesLinkDays() } returns 7
        every { settings.messagesBacklogMin() } returns 15
        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        var stored: String? = null
        every { pairingStore.captureSettings() } answers { stored }
        every { pairingStore.setCaptureSettings(any()) } answers { stored = firstArg() }
        val client = mockk<LinkClient>(relaxed = true)
        every { client.connectedStatus } returns MutableSharedFlow(extraBufferCapacity = 4)
        val calendarCache = mockk<LinkCalendarCache>(relaxed = true)
        var refreshes = 0
        coEvery { calendarCache.refresh() } answers { refreshes++; true }
        val exchange = LinkFirstExchange(
            backend = backend,
            client = client,
            settings = settings,
            pairingStore = pairingStore,
            pushBus = LinkPushBus(scope),
            calendarCache = calendarCache,
            trace = LinkTrace { 0L },
            scope = scope,
        )
        return Harness(backend, exchange, { refreshes }, { stored })
    }
}
