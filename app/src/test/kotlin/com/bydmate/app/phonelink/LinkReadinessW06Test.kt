package com.bydmate.app.phonelink

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SessionKeys
import com.bydmate.app.ui.settings.SettingsPhoneLinkViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-06 named cases (plan `assistant-v3-production-readiness`): LNK-4 failed pairing resumes the
 * old connect schedule, LNK-11 PBAP permit wait excluded from the attempt timer, LNK-13/SET-10
 * SettingsPhoneLink UI state, and the LinkClient write watchdog closing a blocked write.
 *
 * Logic verified: LinkConnectionManager.onPairingEnded resume, PbapContactsSource permit-before-
 * timer ordering over a real arbiter, SettingsPhoneLinkViewModel pair-again/waiting/paired/unpair
 * confirmation state, and LinkClient.writeSecureFrame watchdog close.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkReadinessW06Test {

    // --- LNK-4 ---

    private class FakeBluetooth : LinkBluetooth {
        val openCount = AtomicInteger(0)
        var hint: Boolean? = null

        override fun isEnabled(): Boolean = true
        override fun bondedDevices(): List<PairedBluetoothDevice> = emptyList()
        override fun connectedHint(address: String): Boolean? = hint

        override fun openRfcomm(address: String): LinkTransportConnection {
            openCount.incrementAndGet()
            return EofTransport()
        }

        override fun registerAclObserver(
            onConnected: (String) -> Unit,
            onDisconnected: (String) -> Unit,
        ): AutoCloseable = AutoCloseable { }

        override fun cancelDiscovery() = Unit
    }

    /** A transport at EOF: every handshake attempt ends immediately as transport-closed. */
    private class EofTransport : LinkTransportConnection {
        override val input: InputStream = ByteArrayInputStream(ByteArray(0))
        override val output: OutputStream = ByteArrayOutputStream()

        @Volatile
        var closed = false

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `LNK-4 connected then failed pairing resumes the old pairing connect schedule`() = runTest {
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

        val bluetooth = FakeBluetooth()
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
            monotonic = LinkClock { System.nanoTime() / 1_000_000 },
            appVersion = "3.0.0",
            carName = "Test Car",
        )
        manager.start()
        runCurrent()

        // The link came up: the driver sees Connected.
        stateFlow.value = LinkState.Connected(phoneName = "Test Phone", capabilities = LinkCapabilities.empty())
        val opensAtConnected = bluetooth.openCount.get()

        // A pairing attempt starts (and fails): the manager takes the pairing lock, then the
        // failed attempt releases it without a handover.
        assertTrue(manager.tryBeginPairing())
        runCurrent()
        manager.endPairing()
        runCurrent()

        // The old pairing's schedule resumes: after the retry delay a fresh attempt opens.
        advanceTimeBy(120_000L)
        runCurrent()
        assertTrue(
            "failed pairing must resume connecting (opens $opensAtConnected -> ${bluetooth.openCount.get()})",
            bluetooth.openCount.get() > opensAtConnected,
        )
    }

    // --- LNK-13 / SET-10: SettingsPhoneLink UI state ---

    private class VmHarness {
        val dispatcher = StandardTestDispatcher()
        val linkState = MutableStateFlow<LinkState>(LinkState.Disconnected)
        val pairingState = MutableStateFlow<LinkPairingState>(LinkPairingState.Idle)
        val client = mockk<LinkClient>(relaxed = true)
        val pairingManager = mockk<LinkPairingManager>(relaxed = true)
        val connectionManager = mockk<LinkConnectionManager>(relaxed = true)
        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        val calendarCache = mockk<LinkCalendarCache>(relaxed = true)
        val settings = mockk<AssistantSettings>(relaxed = true)
        val debugOptions = mockk<LinkDebugOptions>(relaxed = true)
        val router = mockk<LinkBackendRouter>(relaxed = true)

        init {
            Dispatchers.setMain(dispatcher)
            every { client.state } returns linkState
            every { client.capabilities } returns MutableStateFlow(LinkCapabilities.empty())
            every { pairingManager.state } returns pairingState
            every { calendarCache.calendars } returns MutableStateFlow<List<PhoneCalendar>>(emptyList())
            every { calendarCache.events } returns MutableStateFlow<List<PhoneEvent>>(emptyList())
            every { debugOptions.useTcp } returns MutableStateFlow(false)
            every { router.fakeActive } returns MutableStateFlow(false)
            every { settings.calendarWriteId() } returns "cal-1"
            every { pairingStore.record() } returns LinkPairingRecord(
                phoneId = Lp14Vectors.phoneId,
                phoneName = "Invented Phone",
                deviceAddress = "AA:BB:CC:DD:EE:FF",
            )
        }

        fun viewModel() = SettingsPhoneLinkViewModel(
            client = client,
            pairingManager = pairingManager,
            connectionManager = connectionManager,
            pairingStore = pairingStore,
            calendarCache = calendarCache,
            settings = settings,
            debugOptions = debugOptions,
            router = router,
            linkScope = CoroutineScope(dispatcher),
        )

        fun tearDown() = Dispatchers.resetMain()
    }

    @Test
    fun `LNK-13 pair-again state is mirrored and reconnect delegates to the manager`() {
        val h = VmHarness()
        runTest(h.dispatcher) {
        try {
            val viewModel = h.viewModel()
            h.linkState.value = LinkState.Error(LinkErrorReason.PAIR_AGAIN)
            advanceUntilIdle()

            assertEquals(LinkState.Error(LinkErrorReason.PAIR_AGAIN), viewModel.linkState.value)

            viewModel.requestReconnect()
            verify(exactly = 1) { h.connectionManager.requestReconnect() }
        } finally {
            h.tearDown()
        }
        }
    }

    @Test
    fun `LNK-13 waiting and paired pairing states are mirrored for their messages`() {
        val h = VmHarness()
        runTest(h.dispatcher) {
        try {
            val viewModel = h.viewModel()

            h.pairingState.value = LinkPairingState.WaitingForPhone
            advanceUntilIdle()
            assertEquals(LinkPairingState.WaitingForPhone, viewModel.pairingState.value)

            h.pairingState.value = LinkPairingState.Paired(phoneName = "Invented Phone")
            advanceUntilIdle()
            assertEquals(LinkPairingState.Paired("Invented Phone"), viewModel.pairingState.value)
        } finally {
            h.tearDown()
        }
        }
    }

    @Test
    fun `SET-10 unpair asks first - dismissing asks nothing and confirming runs the unpair`() {
        val h = VmHarness()
        runTest(h.dispatcher) {
        try {
            coEvery { h.connectionManager.unpair() } returns UnpairOutcome.LOCAL_ONLY
            val viewModel = h.viewModel()

            viewModel.askUnpair()
            assertTrue(viewModel.unpairConfirmVisible.value)
            viewModel.dismissUnpair()
            assertFalse(viewModel.unpairConfirmVisible.value)
            advanceUntilIdle()
            coVerify(exactly = 0) { h.connectionManager.unpair() }

            viewModel.askUnpair()
            viewModel.confirmUnpair()
            assertFalse("confirmation closes the dialog", viewModel.unpairConfirmVisible.value)
            advanceUntilIdle()
            coVerify(exactly = 1) { h.connectionManager.unpair() }
            assertEquals(UnpairOutcome.LOCAL_ONLY, viewModel.unpairOutcome.value)
        } finally {
            h.tearDown()
        }
        }
    }

    // --- Write watchdog: a blocked write closes the connection ---

    private class BlockingOutputStream : OutputStream() {
        private val released = CountDownLatch(1)
        val writeStarted = AtomicBoolean(false)

        override fun write(b: Int) = block()
        override fun write(b: ByteArray, off: Int, len: Int) = block()
        override fun write(b: ByteArray) = block()

        private fun block() {
            writeStarted.set(true)
            released.await(30, TimeUnit.SECONDS)
            throw IOException("output closed while writing")
        }

        override fun close() {
            released.countDown()
        }
    }

    private class BlockingTransport : LinkTransportConnection {
        val blockingOut = BlockingOutputStream()
        private val pipeOut = PipedOutputStream()
        override val input: InputStream = PipedInputStream(pipeOut, 1024)
        override val output: OutputStream = blockingOut

        @Volatile
        var closed = false

        override fun close() {
            closed = true
            runCatching { blockingOut.close() }
            runCatching { pipeOut.close() }
        }
    }

    private fun sessionKeys(): SessionKeys {
        val fake = FakePhoneServer()
        val hs = CarHandshake(Lp14Vectors.pairingKeyK, Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(1_000L)
        val challenge = fake.onPlainBody(hs.pollOutbound()!!)!!
        hs.onPlainFrame(challenge, 1_001L)
        val ok = fake.onPlainBody(hs.pollOutbound()!!)!!
        return (hs.onPlainFrame(ok, 1_002L) as HandshakeResult.Ready).keys
    }

    @Test(timeout = 30_000)
    fun `write watchdog closes the connection when a write stays blocked`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val trace = LinkTrace { 0L }
        val transport = BlockingTransport()
        val client = LinkClient(
            capabilitiesStore = LinkCapabilitiesStore(
                AssistantSettings(FakeSharedPreferences()),
                wallClock = { 0L },
            ),
            clockSync = LinkClockSync(wallClock = { 0L }, logWarn = {}),
            trace = trace,
            pushBus = LinkPushBus(scope),
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            monotonic = LinkClock { System.nanoTime() / 1_000_000 },
            wallClock = { 0L },
            // Comfortably above the 200 ms session tick so the close can only be attributed
            // to the write watchdog, never to a tick-driven path.
            writeTimeoutMs = 500L,
        )
        try {
            val run = scope.async {
                client.openAndRun(
                    transport,
                    sessionKeys(),
                    SessionHelloRequest(carVersion = "3.0.0", carName = "Test Car"),
                    "Test Phone",
                )
            }

            // First prove the hello write actually entered the blocking stream: only then is
            // the write genuinely stuck, and only the watchdog can unstick it. Without this
            // synchronization the close could be observed before any write blocked (or not
            // at all under load), exercising nothing.
            val writeDeadline = System.currentTimeMillis() + 10_000L
            while (!transport.blockingOut.writeStarted.get() && System.currentTimeMillis() < writeDeadline) {
                Thread.sleep(10)
            }
            assertTrue(
                "the hello write must be blocked inside the transport stream",
                transport.blockingOut.writeStarted.get(),
            )
            val blockedAtMs = System.currentTimeMillis()

            // Bounded wait for the watchdog close, then for the session run to settle.
            val deadline = System.currentTimeMillis() + 10_000L
            while (!transport.closed && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("watchdog must close the blocked transport", transport.closed)
            // The watchdog waits out writeTimeoutMs before closing; an (almost) immediate
            // close would mean something else closed the transport, not the watchdog.
            // Slack below the 500 ms timeout absorbs the poll granularity.
            val watchdogWaitMs = System.currentTimeMillis() - blockedAtMs
            assertTrue(
                "close must come from the write watchdog timeout, not immediately (${watchdogWaitMs}ms)",
                watchdogWaitMs >= 250L,
            )
            val end = kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(10_000L) { run.await() }
            }
            assertEquals(LinkSessionEnd.TransportClosed, end)
            assertTrue(
                "trace must carry the write timeout: ${trace.snapshot().map { it.errorCode }}",
                trace.snapshot().any { it.errorCode == "write_timeout" },
            )
        } finally {
            transport.close()
            scope.cancel()
        }
    }
}

/**
 * LNK-11 needs the Robolectric Bluetooth shadows; kept in its own class so the virtual-time
 * rules above stay free of the Robolectric looper.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LinkReadinessW06PbapTest {

    private class FakeSocket {
        val closed = AtomicBoolean(false)
        val input = ByteArrayInputStream(byteArrayOf(9))
        val output = ByteArrayOutputStream()
        val mock: BluetoothSocket = mockk {
            every { connect() } returns Unit
            every { close() } answers { closed.set(true); Unit }
            every { inputStream } returns input
            every { outputStream } returns output
        }
    }

    private fun device(address: String): BluetoothDevice = mockk {
        every { this@mockk.address } returns address
    }

    @Test(timeout = 60_000)
    fun `LNK-11 permit held nine seconds - contacts still load because the timer starts after the permit`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        // Real arbiter semantics, but the PBAP wait bound is long so the permit is held by the
        // test latch, not by the arbiter timeout.
        val arbiter = BtChannelArbiter(pbapWaitForLinkMs = 60_000L)
        val heldPermit = arbiter.acquireLinkSetup()

        val socket = FakeSocket()
        var socketRequested = false
        val source = PbapContactsSource(context, Dispatchers.IO, channelArbiter = arbiter)
        source.adapterProvider = {
            mockk<BluetoothAdapter> {
                every { isEnabled } returns true
                every { bondedDevices } returns setOf(device("AA:00:00:00:00:01"))
                every { cancelDiscovery() } returns true
                every { getRemoteDevice(any<String>()) } answers { device(firstArg()) }
            }
        }
        source.connectedAddresses = { emptySet() }
        source.socketFactory = { _, _ ->
            socketRequested = true
            socket.mock
        }
        source.obexClientFactory = {
            mockk<com.bydmate.app.agent.contacts.PbapObexClient> {
                every { fetchPhonebook(any(), any()) } returns byteArrayOf(1, 2, 3)
            }
        }
        source.vCardParser = {
            listOf(Contact(0, "Permit Contact", listOf(ContactPhone("+31612345678", "+31612345678", 2))))
        }
        source.fetchTimeoutMs = 2_000L
        source.totalTimeoutMs = 60_000L

        val releaser = Thread {
            // Hold the permit well past the 2 s attempt timeout, then release it.
            Thread.sleep(9_000L)
            heldPermit.close()
        }.apply { isDaemon = true }

        val startedAt = System.currentTimeMillis()
        val result = kotlinx.coroutines.runBlocking {
            val deferred = async(Dispatchers.IO) { source.contacts() }
            releaser.start()
            try {
                kotlinx.coroutines.withTimeout(30_000L) { deferred.await() }
            } catch (e: Exception) {
                fail("contacts must load after a 9 s permit hold, got $e")
                emptyList()
            }
        }
        val waitedMs = System.currentTimeMillis() - startedAt

        assertTrue("socket requested after the permit: $socketRequested", socketRequested)
        assertEquals(listOf("Permit Contact"), result.map { it.name })
        assertTrue("the fetch really waited out the permit hold (${waitedMs}ms)", waitedMs >= 9_000L)
    }
}

/*
 * Logic verified: see class docs.
 * Bugs documented: none found while writing (uncompiled in PARALLEL mode; button-label compose
 * logic has no compose-test dependency in this module, so the VM state inputs are pinned here).
 * Fakes updated: none.
 */
