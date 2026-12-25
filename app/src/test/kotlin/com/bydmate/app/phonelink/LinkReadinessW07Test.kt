package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.diagnostics.LinkLog
import com.bydmate.app.phonelink.protocol.ContactNumber
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkText
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.MessagesActiveResponse
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionSettingsResponse
import com.bydmate.app.phonelink.protocol.SmsCodecs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-07 named cases (plan `assistant-v3-production-readiness`): LNK-5/IOP-01 re-pair resends
 * capture settings over the real pairing store, LNK-6/CLL-05 call state reset on session loss,
 * LNK-8 failed-handshake link log entry, LNK-10 elapsed-time clearing after deep sleep, IOP-02
 * number normalization, IOP-04 hint per `detail.reason`, CAL-17 calendar refusal reasons.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkReadinessW07Test {

    // --- LNK-5 / IOP-01 ---

    private class RecordingBackend(var ignored: List<String> = emptyList()) : LinkBackend {
        val calls = mutableListOf<Operation>()

        override suspend fun call(
            capability: String?,
            op: Operation,
            body: JsonValue.Obj,
            write: Boolean,
        ): BackendOutcome {
            calls += op
            return BackendOutcome.Ok(
                when (op) {
                    Operation.SESSION_SETTINGS -> SessionCodecs.encodeSettingsResponse(
                        SessionSettingsResponse(applied = listOf("messages.apps"), ignored = ignored),
                    )
                    Operation.MESSAGES_ACTIVE -> MessagesCodecs.encodeActiveResponse(MessagesActiveResponse(emptyList()))
                    else -> JsonValue.Obj(emptyMap())
                },
            )
        }
    }

    private class FirstExchangeHarness(
        scope: CoroutineScope,
        val backend: RecordingBackend = RecordingBackend(),
    ) {
        private fun fakeKeyStore(): LinkKeyStore {
            val store = mockk<LinkKeyStore>(relaxed = true)
            every { store.wrap(any()) } answers { ByteArray(LinkKeyStore.WRAPPED_KEY_BYTES) { 0x2A } }
            every { store.unwrap(any()) } answers { Lp14Vectors.pairingKeyK.copyOf() }
            return store
        }

        val pairingStore = LinkPairingStore(FakeSharedPreferences(), fakeKeyStore())
        val settings = mockk<AssistantSettings>(relaxed = true)
        val calendarCache = mockk<LinkCalendarCache>(relaxed = true)
        val exchange: LinkFirstExchange

        init {
            every { settings.messagesApps() } returns setOf("com.whatsapp")
            every { settings.messagesSavedLinks() } returns true
            every { settings.messagesLinkDays() } returns 7
            every { settings.messagesBacklogMin() } returns 0
            coEvery { calendarCache.refresh() } returns true
            val client = mockk<LinkClient>(relaxed = true)
            every { client.connectedStatus } returns MutableSharedFlow(extraBufferCapacity = 4)
            exchange = LinkFirstExchange(
                backend = backend,
                client = client,
                settings = settings,
                pairingStore = pairingStore,
                pushBus = LinkPushBus(scope),
                calendarCache = calendarCache,
                trace = LinkTrace { 0L },
                scope = scope,
            )
        }
    }

    @Test
    fun `LNK-5 IOP-01 pair exchange unpair pair another phone - session settings sent again and old choices cleared`() = runTest {
        val h = FirstExchangeHarness(backgroundScope)
        val status = Lp14Vectors.vectorStatus()
        val otherPhoneId = Lp14Vectors.phoneId.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }

        // Pair with the first phone and run the first exchange: settings go out and are stored.
        assertTrue(h.pairingStore.storePairing(Lp14Vectors.pairingKeyK, Lp14Vectors.phoneId, "Phone One", "AA:BB"))
        h.exchange.run(status)
        assertEquals(listOf(Operation.SESSION_SETTINGS), h.backend.calls)
        assertNotNull("applied snapshot stored in the real store", h.pairingStore.captureSettings())

        // Unpair: the snapshot goes with the pairing.
        h.pairingStore.deletePairing()
        assertNull(h.pairingStore.captureSettings())
        assertFalse(h.pairingStore.isPaired())

        // Pair with another phone id: the new phone must receive the settings again.
        assertTrue(h.pairingStore.storePairing(Lp14Vectors.pairingKeyK, otherPhoneId, "Phone Two", "CC:DD"))
        assertNull("no snapshot may leak to the new phone", h.pairingStore.captureSettings())
        h.backend.calls.clear()
        h.exchange.run(status)
        assertEquals(
            "session.settings is sent again for the new phone",
            listOf(Operation.SESSION_SETTINGS),
            h.backend.calls,
        )

        // Store + delete + store each fired the pairing-changed listener: capabilities,
        // calendar choices and cached content of the old pairing were cleared every time.
        verify(exactly = 3) { h.settings.setLinkCapabilities("") }
        verify(exactly = 3) { h.settings.setLinkPermissions("") }
        verify(exactly = 3) { h.settings.setCalendarVisibleIds(emptySet()) }
        verify(exactly = 3) { h.settings.setCalendarDetailLevels(emptyMap()) }
        verify(exactly = 3) { h.settings.setCalendarWriteId(null) }
        verify(exactly = 3) { h.settings.setCalendarReminderId(null) }
        verify(exactly = 3) { h.calendarCache.clearLinkContent() }
    }

    @Test
    fun `LNK-5 direct re-pair over an existing pairing resends settings and clears the old snapshot`() = runTest {
        // No unpair in between: storing a pairing for another phone id over the existing one
        // must clear the applied snapshot (and, via the listener, the old phone's choices) so
        // the new phone receives session.settings again.
        val h = FirstExchangeHarness(backgroundScope)
        val status = Lp14Vectors.vectorStatus()
        val otherPhoneId = Lp14Vectors.phoneId.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }

        assertTrue(h.pairingStore.storePairing(Lp14Vectors.pairingKeyK, Lp14Vectors.phoneId, "Phone One", "AA:BB"))
        h.exchange.run(status)
        assertNotNull("applied snapshot stored for the first phone", h.pairingStore.captureSettings())

        assertTrue(h.pairingStore.storePairing(Lp14Vectors.pairingKeyK, otherPhoneId, "Phone Two", "CC:DD"))
        assertNull("the first phone's snapshot must not leak to the second", h.pairingStore.captureSettings())
        assertTrue("still paired (directly re-paired)", h.pairingStore.isPaired())

        h.backend.calls.clear()
        h.exchange.run(status)
        assertEquals(
            "session.settings is sent again after a direct re-pair",
            listOf(Operation.SESSION_SETTINGS),
            h.backend.calls,
        )
        verify(exactly = 2) { h.settings.setLinkCapabilities("") }
        verify(exactly = 2) { h.settings.setCalendarVisibleIds(emptySet()) }
        verify(exactly = 2) { h.settings.setCalendarWriteId(null) }
        verify(exactly = 2) { h.calendarCache.clearLinkContent() }
    }

    @Test
    fun `IOP-01 a settings key the phone ignores is not recorded as applied and is offered again`() = runTest {
        val h = FirstExchangeHarness(backgroundScope, RecordingBackend(ignored = listOf("messages.apps")))
        assertTrue(h.pairingStore.storePairing(Lp14Vectors.pairingKeyK, Lp14Vectors.phoneId, "Phone", "AA:BB"))

        h.exchange.run(Lp14Vectors.vectorStatus())

        val stored = h.pairingStore.captureSettings()
        assertTrue("ignored key must not be recorded as applied: $stored", stored == null || !stored.contains("messages.apps"))

        h.backend.calls.clear()
        h.exchange.run(Lp14Vectors.vectorStatus())
        assertEquals(
            "settings are offered again next session",
            listOf(Operation.SESSION_SETTINGS),
            h.backend.calls,
        )
    }

    // --- LNK-6 / CLL-05 ---

    @Test
    fun `LNK-6 CLL-05 off-hook disconnect reconnect without push - call state is idle`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val bus = LinkPushBus(scope)
            val gate = LinkContentGate(scope, wallClock = { 0L })
            val connected = MutableStateFlow(true)
            val source = LinkCallStateSource(bus, gate, scope) { 0L }
            gate.start(MutableStateFlow(true), connected)
            runCurrent()

            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.OFFHOOK, tsMs = 10L, name = "Anna Sentinel", number = "+31612345678",
                ),
            )
            runCurrent()
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)

            // The session drops (gate linkConnected falls)...
            connected.value = false
            runCurrent()
            assertEquals(
                "losing the session resets the call state at once",
                PhoneCallState.IDLE,
                source.state.value.state,
            )

            // ...and reconnects without any push: still idle, no stale off-hook.
            connected.value = true
            runCurrent()
            assertEquals(PhoneCallState.IDLE, source.state.value.state)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `LNK-6 CLL-05 push while the link is down is ignored and a quick reconnect does not resurrect it`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val bus = LinkPushBus(scope)
            val gate = LinkContentGate(scope, wallClock = { 0L })
            val connected = MutableStateFlow(true)
            val source = LinkCallStateSource(bus, gate, scope) { 0L }
            gate.start(MutableStateFlow(true), connected)
            runCurrent()

            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.OFFHOOK, tsMs = 10L, name = "Anna Sentinel", number = "+31612345678",
                ),
            )
            runCurrent()
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)
            assertEquals("Anna Sentinel", source.state.value.name)

            // Link loss resets at once (the source's own collector, not the gate's 10-minute
            // clear): caller details and the active flag are gone.
            connected.value = false
            runCurrent()
            assertEquals(PhoneCallState.IDLE, source.state.value.state)
            assertNull(source.state.value.name)
            assertNull(source.state.value.number)

            // A push that lands while the link is down must not be assigned at all.
            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.OFFHOOK, tsMs = 20L, name = "Late Caller", number = "+31687654321",
                ),
            )
            runCurrent()
            assertEquals("push while disconnected is ignored", PhoneCallState.IDLE, source.state.value.state)
            assertNull(source.state.value.name)

            // Reconnecting well inside the gate's 10-minute window cancels that delayed
            // clearAll (the epoch never moves), yet nothing stale comes back: the source
            // already reset on the loss itself.
            connected.value = true
            runCurrent()
            assertEquals(PhoneCallState.IDLE, source.state.value.state)
            assertNull(source.state.value.name)
            assertEquals("a reconnect under 10 minutes must not run the gate clear", 0L, gate.epoch.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `L4 the first push of a new session is kept before the gate reports connected`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val bus = LinkPushBus(scope)
            val gate = LinkContentGate(scope, wallClock = { 0L })
            val connected = MutableStateFlow(true)
            var clientSessionUp = false
            val source = LinkCallStateSource(bus, gate, scope, sessionUp = { clientSessionUp }, wallClock = { 0L })
            gate.start(MutableStateFlow(true), connected)
            runCurrent()

            // A live session, then its loss.
            bus.publishCallState(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 1L))
            runCurrent()
            connected.value = false
            runCurrent()

            // The client is up again, the gate still says down.
            clientSessionUp = true
            bus.publishCallState(
                PhoneCallStateEvent(state = PhoneCallState.RINGING, tsMs = 20L, name = "Anna Sentinel"),
            )
            runCurrent()

            assertEquals(PhoneCallState.RINGING, source.state.value.state)
            assertEquals("Anna Sentinel", source.state.value.name)
        } finally {
            scope.cancel()
        }
    }

    @Suppress("LongMethod") // D-1/LNK-6: one queued-push race scenario, sequential phases (off → idle → reset → re-enable)
    @Test
    fun `D-1 LNK-6 push queued before calls switch-off never leaves caller details after the clear`() = runTest {
        // StandardTestDispatcher: pushes stay queued until runCurrent, so the switch-off
        // lands deterministically between publish and delivery — the race under test.
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val bus = LinkPushBus(scope)
            val gate = LinkContentGate(scope, wallClock = { 0L }, elapsedClock = { 0L })
            val settings = AssistantSettings(FakeSharedPreferences())
            // The production eviction wiring: a revoked kind clears its gate holders at once.
            val access = PhoneContentAccess(settings, PhoneContentEvictionPort { kind -> gate.clearKind(kind) })
            val source = LinkCallStateSource(bus, gate, scope, phoneContent = access) { 0L }
            // No gate.start(): its linkConnected default is already true and its prune
            // loop would share the test scheduler (covered by the LNK-6 test above).
            runCurrent()

            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.OFFHOOK, tsMs = 10L, name = "Anna Sentinel", number = "+31612345678",
                ),
            )
            runCurrent()
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)
            assertEquals("Anna Sentinel", source.state.value.name)
            assertEquals("+31612345678", source.state.value.number)

            // Queue a ringing push, then switch calls off before it is delivered.
            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.RINGING, tsMs = 20L, name = "Jan Sentinel", number = "+31687654321",
                ),
            )
            settings.setLinkUseCalls(false)
            // The synchronous eviction already dropped the caller details while keeping
            // the knowledge that a call is active (D-1: assistant stays quiet, no content).
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)
            assertNull("switch-off drops the held caller name at once", source.state.value.name)
            assertNull(source.state.value.number)
            assertNull(source.state.value.e164)

            // Delivering the queued push (and the permissions collector) must not restore
            // Jan: the push re-checks the permission under the lock before assigning.
            runCurrent()
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)
            assertNull("a push racing switch-off must not retain caller details", source.state.value.name)
            assertNull(source.state.value.number)

            // While calls stay off, an IDLE push ends the known activity, still with no caller.
            bus.publishCallState(
                PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 30L, name = "Jan Sentinel"),
            )
            runCurrent()
            assertEquals(PhoneCallState.IDLE, source.state.value.state)
            assertNull(source.state.value.name)

            // A full reset (link loss / clearAll) also clears the activity flag itself:
            // a later ringing push while calls are off reads IDLE, not a stale OFFHOOK.
            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.OFFHOOK, tsMs = 40L, name = "Anna Sentinel", number = "+31612345678",
                ),
            )
            runCurrent()
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)
            assertNull("calls off keeps only the activity, never the caller", source.state.value.name)
            gate.clearAll()
            runCurrent()
            assertEquals(PhoneCallState.IDLE, source.state.value.state)
            bus.publishCallState(
                PhoneCallStateEvent(state = PhoneCallState.RINGING, tsMs = 50L, name = "Jan Sentinel"),
            )
            runCurrent()
            assertEquals(
                "reset cleared the activity flag, so no stale off-hook survives",
                PhoneCallState.IDLE,
                source.state.value.state,
            )
            assertNull(source.state.value.name)

            // Switching calls back on lets caller details flow again (off is no latch).
            settings.setLinkUseCalls(true)
            bus.publishCallState(
                PhoneCallStateEvent(
                    state = PhoneCallState.OFFHOOK, tsMs = 60L, name = "Anna Sentinel", number = "+31612345678",
                ),
            )
            runCurrent()
            assertEquals(PhoneCallState.OFFHOOK, source.state.value.state)
            assertEquals("Anna Sentinel", source.state.value.name)
        } finally {
            scope.cancel()
        }
    }

    // --- LNK-8 ---

    private class EofBluetooth : LinkBluetooth {
        val openCount = AtomicInteger(0)
        override fun isEnabled(): Boolean = true
        override fun bondedDevices(): List<PairedBluetoothDevice> = emptyList()
        override fun connectedHint(address: String): Boolean? = null
        override fun openRfcomm(address: String): LinkTransportConnection {
            openCount.incrementAndGet()
            return object : LinkTransportConnection {
                override val input: InputStream = ByteArrayInputStream(ByteArray(0))
                override val output: OutputStream = ByteArrayOutputStream()
                override fun close() = Unit
            }
        }

        override fun registerAclObserver(
            onConnected: (String) -> Unit,
            onDisconnected: (String) -> Unit,
        ): AutoCloseable = AutoCloseable { }

        override fun cancelDiscovery() = Unit
    }

    @Suppress("LongMethod") // LNK-8: manager wiring, log/export/journal assertions and ring bound in one scenario
    @Test
    fun `LNK-8 failed handshake leaves content-free link log entry`() = runTest {
        LinkLog.clear()
        val journalEntries = mutableListOf<LinkLog.Entry>()
        LinkLog.setVoiceSink { entry -> journalEntries += entry }
        try {
            val stateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
            val client = mockk<LinkClient>(relaxed = true)
            every { client.state } returns stateFlow
            every { client.connectedStatus } returns MutableSharedFlow(extraBufferCapacity = 4)
            every { client.currentStatus() } returns null
            every { client.setState(any()) } answers { stateFlow.value = firstArg() }
            val pairingStore = mockk<LinkPairingStore>(relaxed = true)
            every { pairingStore.isPaired() } returns true
            every { pairingStore.record() } returns LinkPairingRecord(
                phoneId = Lp14Vectors.phoneId, phoneName = "Test Phone", deviceAddress = "AA:BB",
            )
            every { pairingStore.carId() } answers { Lp14Vectors.carId }
            every { pairingStore.loadPairingKey() } answers { Lp14Vectors.pairingKeyK }
            every { pairingStore.versionBlock() } returns null
            val bluetooth = EofBluetooth()
            val debugOptions = mockk<LinkDebugOptions> { every { isTcpActive() } returns false }
            val manager = LinkConnectionManager(
                bluetooth = bluetooth,
                arbiter = BtChannelArbiter(),
                pairingStore = pairingStore,
                client = client,
                clockSync = LinkClockSync(wallClock = { 0L }, logWarn = {}),
                trace = LinkTrace { 0L },
                contentGate = LinkContentGate(backgroundScope, wallClock = { 0L }),
                capabilitiesStore = mockk<LinkCapabilitiesStore>(relaxed = true),
                transportFactory = LinkTransportFactory(bluetooth, debugOptions),
                powerSignal = object : LinkPowerSignal {
                    override val power = MutableStateFlow(PowerState.ON)
                },
                scope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                monotonic = com.bydmate.app.phonelink.protocol.LinkClock { System.nanoTime() / 1_000_000 },
                appVersion = "3.0.0",
                carName = "Test Car",
            )
            manager.start()
            runCurrent()
            advanceTimeBy(5_000L)
            runCurrent()

            val handshakeEntries = LinkLog.snapshot().filter { it.op == "handshake" && it.reason != null }
            assertTrue(
                "failed handshake must leave a link-log entry: ${LinkLog.snapshot()}",
                handshakeEntries.isNotEmpty(),
            )
            assertTrue(
                "diagnostic export lines carry the entry",
                LinkLog.lines().any { it.contains("handshake") && it.contains("reason=") },
            )
            assertTrue(
                "journal sink received the notable entry",
                journalEntries.any { it.op == "handshake" && it.isProblem },
            )
            assertNotNull("last problem in plain words", LinkLog.plainWords(LinkLog.lastProblem.value))
            assertTrue(
                "entries are content-free (no phone name or numbers)",
                LinkLog.lines().none { it.contains("Test Phone") || it.contains("AA:BB") },
            )

            // The ring is bounded: recording past capacity drops the oldest entries.
            repeat(LinkLog.CAPACITY + 25) { i ->
                LinkLog.record(LinkLog.Entry(atMs = i.toLong(), op = "flood", direction = "local"))
            }
            assertEquals(LinkLog.CAPACITY, LinkLog.snapshot().size)
            assertEquals("flood", LinkLog.snapshot().first().op)
        } finally {
            LinkLog.setVoiceSink(null)
            LinkLog.clear()
        }
    }

    // --- LNK-10 ---

    private class AgingHolder(var itemTsMs: Long?) : LinkContentHolder {
        var prunes = 0
        override fun clearLinkContent() {
            itemTsMs = null
        }

        override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
            prunes++
            val ts = itemTsMs ?: return
            if (nowWallMs - ts > maxAgeMs) itemTsMs = null
        }
    }

    @Test
    fun `LNK-10 wake prune judges age on elapsed real time before the content is used`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var wallMs = 1_000_000_000L
            var elapsedMs = 0L
            val gate = LinkContentGate(
                scope,
                wallClock = { wallMs },
                elapsedClock = { elapsedMs },
            )
            val holder = AgingHolder(itemTsMs = wallMs)
            gate.register(holder)
            val flow = MutableStateFlow("value")

            // Deep-sleep wake: BOTH clocks jump 3 hours with no coroutine time passing (the
            // head unit was asleep; delay() and the wall clock are not the judge). The very
            // next guarded read must prune on elapsed real time BEFORE the value is handed out:
            // the item is 3 wall-hours old, over the 2 h bound.
            wallMs += 3 * 3_600_000L
            elapsedMs += 3 * 3_600_000L
            assertEquals("value", gate.guarded(flow).value)
            assertEquals("pruned on the first guarded read after wake", 1, holder.prunes)
            assertNull("item aged out on elapsed-time prune after sleep", holder.itemTsMs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `LNK-10 guarded read does not prune until the prune interval of elapsed time passes`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var wallMs = 1_000_000_000L
            var elapsedMs = 0L
            val gate = LinkContentGate(
                scope,
                wallClock = { wallMs },
                elapsedClock = { elapsedMs },
            )
            val holder = AgingHolder(itemTsMs = wallMs)
            gate.register(holder)
            val flow = MutableStateFlow("value")

            // A wall-clock jump alone (only a minute of elapsed time) does not make the prune
            // overdue: serving the value without pruning is the interval gate working as built.
            wallMs += 3 * 3_600_000L
            elapsedMs += 60_000L
            assertEquals("value", gate.guarded(flow).value)
            assertEquals(0, holder.prunes)
            assertNotNull(holder.itemTsMs)

            // Once the prune interval of elapsed real time has passed, the next guarded read
            // judges the item's age and drops it (3 wall-hours old, over the 2 h bound).
            elapsedMs += LinkContentGate.PRUNE_INTERVAL_MS
            assertEquals("value", gate.guarded(flow).value)
            assertEquals(1, holder.prunes)
            assertNull("item aged out on elapsed-time prune", holder.itemTsMs)
        } finally {
            scope.cancel()
        }
    }

    // --- IOP-02 ---

    @Test
    fun `IOP-02 non-breaking-space number is normalized`() {
        assertEquals("+31612345678", LinkText.cleanRequestNumber("+31 6 1234 5678"))
        assertEquals("+31612345678", SmsCodecs.requestNumber("+31 6 1234 5678", null))
    }

    @Test
    fun `IOP-02 direction-mark-wrapped number is normalized and invalid numbers are left out`() {
        val wrapped = "‪+31 6 1234 5678‬"
        assertEquals("+31612345678", LinkText.cleanRequestNumber(wrapped))
        assertEquals("+31612345678", LinkText.cleanRequestNumber("‏+31 6 1234 5678‎"))

        // The phone's e164 wins when valid; an invalid e164 falls back to the cleaned number.
        assertEquals(
            "+31612345678",
            SmsCodecs.requestNumber("+31 6 0000 0000", "+31 6 1234 5678"),
        )
        assertEquals(
            "+31612345678",
            SmsCodecs.requestNumber("+31 6 1234 5678", "not a number"),
        )

        // One bad number does not fail the whole request: it is simply left out.
        val numbers = MessagesCodecs.requestNumbers(
            listOf(
                ContactNumber(number = "+31 6 1234 5678", type = com.bydmate.app.phonelink.protocol.ContactNumberType.MOBILE, primary = true),
                ContactNumber(number = "garbage!!", type = com.bydmate.app.phonelink.protocol.ContactNumberType.MOBILE, primary = false),
                ContactNumber(number = "+31 6 1234 5678", type = com.bydmate.app.phonelink.protocol.ContactNumberType.MOBILE, primary = false),
            ),
        )
        assertEquals(listOf("+31612345678"), numbers)

        // And a routes request with one bad number still encodes with the good one.
        val encoded = MessagesCodecs.encodeRoutesRequest(
            com.bydmate.app.phonelink.protocol.MessagesRoutesRequest(
                name = null,
                numbers = listOf("garbage!!", "+31 6 1234 5678"),
            ),
        )
        assertTrue(encoded.toString().contains("31612345678") || encoded.fields.toString().contains("31612345678"))
    }

    @Test
    fun `IOP-02 explicit NBSP and direction-mark escapes are cleaned and invalid numbers left out`() {
        // Same vectors as the literal-character test above, plus guaranteed-codepoint forms
        // below so the source encoding can never silently turn them into plain spaces.
        assertEquals("+31612345678", LinkText.cleanRequestNumber("+31 6 1234 5678"))
        assertEquals("+31612345678", LinkText.cleanRequestNumber("‪+31 6 1234 5678‬"))
        assertEquals("+31612345678", SmsCodecs.requestNumber("‏+31 6 1234 5678‎", null))

        // A routes request carrying one invalid and one NBSP number encodes with only the
        // valid one, and decoding the wire body shows exactly that list.
        val encoded = MessagesCodecs.encodeRoutesRequest(
            com.bydmate.app.phonelink.protocol.MessagesRoutesRequest(
                name = null,
                numbers = listOf("garbage!!", "+31 6 1234 5678"),
            ),
        )
        assertEquals(listOf("+31612345678"), MessagesCodecs.decodeRoutesRequest(encoded).numbers)

        // Guaranteed codepoints (built from hex, immune to source-encoding mangling): NBSP
        // U+00A0 inside the number and the U+202D/U+202C direction marks around it.
        assertEquals("+31612345678", LinkText.cleanRequestNumber("+31" + 0xA0.toChar() + "6 1234 5678"))
        assertEquals(
            "+31612345678",
            LinkText.cleanRequestNumber(0x202D.toChar() + "+31 6 1234 5678" + 0x202C.toChar()),
        )
    }

    // --- IOP-04 ---

    private fun contractError(code: String, reason: String? = null, missing: List<String> = emptyList()): ContractError =
        ContractError(
            code = code,
            detail = JsonValue.Obj(
                buildMap {
                    if (reason != null) put(ContractNames.F_REASON, JsonValue.Str(reason))
                    if (missing.isNotEmpty()) put(ContractNames.F_MISSING, JsonValue.Arr(missing.map { JsonValue.Str(it) }))
                },
            ),
        )

    @Test
    fun `IOP-04 hint per detail reason - no SIM radio off notification access and no session`() {
        val noSim = LinkErrorMapper.map(contractError(ContractNames.ERROR_UNAVAILABLE, ContractNames.REASON_NO_SIM))
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, noSim.status)
        assertEquals(ContractNames.REASON_NO_SIM, noSim.detailReason)
        assertTrue(noSim.hint.orEmpty().contains("SIM"))

        val radioOff = LinkErrorMapper.map(contractError(ContractNames.ERROR_UNAVAILABLE, ContractNames.REASON_RADIO_OFF))
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, radioOff.status)
        assertEquals(ContractNames.REASON_RADIO_OFF, radioOff.detailReason)
        assertTrue(radioOff.hint.orEmpty().contains("radio"))

        val noSession = LinkErrorMapper.phoneUnavailable()
        assertEquals("no_session", noSession.detailReason)
        assertTrue(noSession.hint.orEmpty().contains("connected"))

        // Notification access lost reaches the car as the missing-permission surface and as a
        // phone_unavailable detail reason; both give the way-out hint, not "not connected".
        val notifMissing = LinkErrorMapper.map(
            contractError(ContractNames.ERROR_PERMISSION_MISSING, missing = listOf(ContractNames.PERM_NOTIFICATION_ACCESS)),
        )
        assertTrue(notifMissing.hint.orEmpty().contains("Notification access"))
        assertTrue(
            LinkErrorMapper.problemHint("notification_access_lost").orEmpty().contains("Notification access"),
        )
        assertTrue(
            LinkErrorMapper.problemHint(
                LinkFailure(LinkStatus.PHONE_UNAVAILABLE, detailReason = "notification_access_lost"),
            ).orEmpty().contains("Notification access"),
        )
    }

    // --- CAL-17 ---

    @Test
    fun `CAL-17 update answered series_has_exceptions keeps the reason and its hint`() {
        val failure = LinkErrorMapper.map(
            contractError(ContractNames.ERROR_FAILED, ContractNames.REASON_SERIES_HAS_EXCEPTIONS),
        )
        assertEquals(LinkStatus.FAILED, failure.status)
        assertEquals("series_has_exceptions", failure.detailReason)
        assertTrue(
            "known calendar refusals carry the way out: ${failure.hint}",
            failure.hint.orEmpty().contains("phone"),
        )
        assertEquals(
            com.bydmate.app.phonelink.protocol.FailedReason.SERIES_HAS_EXCEPTIONS,
            com.bydmate.app.phonelink.protocol.FailedReason.fromWire(failure.detailReason),
        )

        // The other calendar refusals keep their reason and hint too.
        for ((reason, hintWord) in listOf(
            ContractNames.REASON_SERIES_NOT_SYNCED to "sync",
            ContractNames.REASON_SERIES_HAS_RDATE to "phone",
            ContractNames.REASON_CALENDAR_NOT_SYNCED to "Sync",
        )) {
            val f = LinkErrorMapper.map(contractError(ContractNames.ERROR_FAILED, reason))
            assertEquals(reason, f.detailReason)
            assertTrue("$reason hint: ${f.hint}", f.hint.orEmpty().contains(hintWord))
        }

        // Unknown future reasons are kept verbatim (no hint invented).
        val unknown = LinkErrorMapper.map(contractError(ContractNames.ERROR_FAILED, "some_future_refusal"))
        assertEquals("some_future_refusal", unknown.detailReason)
    }
}

/*
 * Logic verified: see class doc.
 * Bugs documented: none found while writing (uncompiled in PARALLEL mode).
 * Fakes updated: none; reuses the real LinkPairingStore and LinkPushBus.
 */
