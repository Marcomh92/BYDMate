package com.bydmate.app.phonelink

import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.diagnostics.LinkLog
import com.bydmate.app.phonelink.protocol.ClosingReason
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Connection-manager rules (plan section 4.3.2) over fake transports: connects at service
 * start and on the ACL broadcast, the 2/5/15/30/60 s backoff schedule, no automatic
 * reconnect after unknown_peer/bad_proof/version, no second connection while pairing,
 * completePairing refused while powered off (AV-16), session.closing unpaired deleting the
 * local pairing, and unpair connected/disconnected.
 *
 * Logic verified at the manager boundary with a scripted phone pump on piped streams, real
 * threads and bounded polling waits (@Test timeouts). Bugs documented: none.
 */
class LinkConnectionManagerTest {

    private class FakeBluetooth(
        var hint: Boolean?,
        var transportProvider: () -> LinkTransportConnection,
    ) : LinkBluetooth {
        val openCount = AtomicInteger(0)
        var onConnected: ((String) -> Unit)? = null
        var onDisconnected: ((String) -> Unit)? = null

        override fun isEnabled(): Boolean = true
        override fun bondedDevices(): List<PairedBluetoothDevice> = emptyList()
        override fun connectedHint(address: String): Boolean? = hint

        override fun openRfcomm(address: String): LinkTransportConnection {
            openCount.incrementAndGet()
            return transportProvider()
        }

        override fun registerAclObserver(
            onConnected: (String) -> Unit,
            onDisconnected: (String) -> Unit,
        ): AutoCloseable {
            this.onConnected = onConnected
            this.onDisconnected = onDisconnected
            return AutoCloseable { }
        }

        override fun cancelDiscovery() = Unit
    }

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

    /** One plain-frame exchange; returns false when the pump must stop. */
    private fun pumpOnePlainFrame(
        reader: FrameReader,
        writer: FrameWriter,
        fake: FakePhoneServer,
    ): Boolean {
        val body = reader.readPlainFrame() ?: return false
        val reply = fake.onPlainBody(body) ?: return true
        return try {
            writer.writePlainFrame(reply)
            true
        } catch (@Suppress("SwallowedException") e: Exception) { // stream ended: the pump is done
            false
        }
    }

    /** Runs the scripted phone over a pipe transport until the stream ends. */
    private fun startPhonePump(transport: PipeTransport, fake: FakePhoneServer, frameDelayMs: Long = 0): Thread {
        val thread = Thread {
            try {
                val reader = FrameReader(transport.phoneIn)
                val writer = FrameWriter(transport.phoneToCarOut)
                while (!transport.closed) {
                    // A delayed pump gives the manager actor a wide, deterministic window to
                    // process queued events (e.g. the initial power state) before the
                    // handshake completes.
                    if (frameDelayMs > 0) Thread.sleep(frameDelayMs)
                    if (!pumpOnePlainFrame(reader, writer, fake)) break
                }
            } catch (@Suppress("SwallowedException") e: Exception) {
                // Stream ended or was closed: the pump is done.
            }
        }
        thread.isDaemon = true
        thread.start()
        return thread
    }

    private class Holder : LinkContentHolder {
        val clears = AtomicInteger(0)
        override fun clearLinkContent() {
            clears.incrementAndGet()
        }
    }

    private class Harness(
        poweredInitial: PowerState,
        hint: Boolean?,
        scopeOverride: CoroutineScope? = null,
        private val tcpActive: Boolean = false,
    ) {
        val scope: CoroutineScope = scopeOverride ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val ownsScope = scopeOverride == null
        val poweredFlow = MutableStateFlow(poweredInitial)
        val stateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
        val connectedStatuses = MutableSharedFlow<com.bydmate.app.phonelink.protocol.SessionStatus>(extraBufferCapacity = 4)
        val client = mockk<LinkClient>(relaxed = true)
        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        val capabilitiesStore = mockk<LinkCapabilitiesStore>(relaxed = true)
        val holder = Holder()
        val contentGate = LinkContentGate(scope, wallClock = { 0L })
        val transports = CopyOnWriteArrayList<PipeTransport>()
        val states = CopyOnWriteArrayList<LinkState>()
        val bluetooth = FakeBluetooth(hint) {
            PipeTransport().also { transports += it }
        }

        init {
            every { client.state } returns stateFlow
            every { client.connectedStatus } returns connectedStatuses
            every { client.currentStatus() } returns null
            every { client.setState(any()) } answers {
                states += firstArg<LinkState>()
                stateFlow.value = firstArg()
            }
            every { pairingStore.isPaired() } returns true
            every { pairingStore.record() } returns LinkPairingRecord(
                phoneId = Lp14Vectors.phoneId, phoneName = "Test Phone", deviceAddress = "AA:BB",
            )
            every { pairingStore.carId() } answers { Lp14Vectors.carId }
            every { pairingStore.loadPairingKey() } answers { Lp14Vectors.pairingKeyK }
            every { pairingStore.versionBlock() } returns null
            contentGate.register(holder)
        }

        fun manager(): LinkConnectionManager {
            val debugOptions = mockk<LinkDebugOptions> { every { isTcpActive() } returns tcpActive }
            val factory = LinkTransportFactory(bluetooth, debugOptions)
            return LinkConnectionManager(
                bluetooth = bluetooth,
                arbiter = BtChannelArbiter(),
                pairingStore = pairingStore,
                client = client,
                clockSync = LinkClockSync(wallClock = { 0L }, logWarn = {}),
                trace = LinkTrace { 0L },
                contentGate = contentGate,
                capabilitiesStore = capabilitiesStore,
                transportFactory = factory,
                powerSignal = object : LinkPowerSignal {
                    override val power: StateFlow<PowerState> = poweredFlow
                },
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                monotonic = { System.nanoTime() / 1_000_000 },
                appVersion = "3.0.0",
                carName = "Test Car",
            )
        }

        fun awaitTrue(description: String, timeoutMs: Long = 8_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(15)
            }
            fail("timed out waiting for: $description")
        }

        fun close() {
            transports.forEach { it.close() }
            if (ownsScope) scope.cancel()
        }
    }

    @Test
    fun `retry delays are 2, 5, 15, 30 then 60 seconds`() {
        assertEquals(
            listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L),
            LinkConnectionManager.RETRY_DELAYS_MS.toList(),
        )
    }

    @Test(timeout = 30_000)
    fun `unknown_peer at handshake stops automatic reconnecting and asks to pair again`() {
        val harness = Harness(poweredInitial = PowerState.ON, hint = true)
        try {
            val fake = FakePhoneServer().also { it.authFailReason = "unknown_peer" }
            harness.bluetooth.transportProvider = {
                PipeTransport().also { transport ->
                    harness.transports += transport
                    startPhonePump(transport, fake)
                }
            }
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("PAIR_AGAIN state") {
                harness.stateFlow.value == LinkState.Error(LinkErrorReason.PAIR_AGAIN)
            }
            assertEquals(1, harness.bluetooth.openCount.get())
            // An ACL broadcast and an explicit reconnect request must not open a second
            // connection while the pair-again block stands.
            harness.bluetooth.onConnected?.invoke("AA:BB")
            manager.requestReconnect()
            // Deterministic actor-drain proof instead of a settle sleep: the actor is
            // FIFO, and processing ReconnectRequested while pair-again-blocked re-emits
            // the PAIR_AGAIN state (recorded in `states`). Only after that second emission
            // is it proven that the earlier AclConnected was processed too — and opened
            // nothing.
            harness.awaitTrue("ReconnectRequested processed (second PAIR_AGAIN state)") {
                harness.states.count { it == LinkState.Error(LinkErrorReason.PAIR_AGAIN) } >= 2
            }
            assertEquals(1, harness.bluetooth.openCount.get())
            assertEquals(LinkState.Error(LinkErrorReason.PAIR_AGAIN), harness.stateFlow.value)
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `version at handshake blocks until a reconnect is requested, then retries`() {
        val harness = Harness(poweredInitial = PowerState.ON, hint = true)
        try {
            val fake = FakePhoneServer().also { it.authFailReason = "version" }
            harness.bluetooth.transportProvider = {
                PipeTransport().also { transport ->
                    harness.transports += transport
                    startPhonePump(transport, fake)
                }
            }
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("UPDATE_PHONE_APP state") {
                harness.stateFlow.value == LinkState.Error(LinkErrorReason.UPDATE_PHONE_APP)
            }
            verify(exactly = 1) { harness.pairingStore.setVersionBlock("3.0.0") }
            assertEquals(1, harness.bluetooth.openCount.get())
            harness.bluetooth.onConnected?.invoke("AA:BB")
            // Bounded absence wait, kept deliberately: AclConnected while version-blocked
            // emits no state, so there is no drain signal to await — the assertion's
            // subject is exactly "nothing opens within this window". The following
            // requestReconnect awaitTrue proves the block then releases.
            Thread.sleep(300)
            assertEquals("no reconnect while the version block stands", 1, harness.bluetooth.openCount.get())

            // The app was updated: the driver (or Settings) asks to reconnect again.
            fake.authFailReason = "unknown_peer"
            manager.requestReconnect()
            harness.awaitTrue("second connection after requestReconnect") { harness.bluetooth.openCount.get() == 2 }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `bad_proof at handshake stops automatic reconnecting at the manager level`() {
        // Manager-level counterpart of the CarHandshake bad_proof recovery test: the phone
        // answers auth_challenge with a bad P, the car sends auth_fail/bad_proof, and the
        // manager must take the STOP_PAIR_AGAIN path (same as unknown_peer), never retrying.
        val harness = Harness(poweredInitial = PowerState.ON, hint = true)
        try {
            val fake = FakePhoneServer().also { it.badProofP = true }
            harness.bluetooth.transportProvider = {
                PipeTransport().also { transport ->
                    harness.transports += transport
                    startPhonePump(transport, fake)
                }
            }
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("PAIR_AGAIN state after bad_proof") {
                harness.stateFlow.value == LinkState.Error(LinkErrorReason.PAIR_AGAIN)
            }
            assertEquals(1, harness.bluetooth.openCount.get())
            harness.bluetooth.onConnected?.invoke("AA:BB")
            manager.requestReconnect()
            // Same deterministic drain as the unknown_peer case above: the blocked
            // ReconnectRequested re-emits PAIR_AGAIN, proving the queued AclConnected
            // before it was processed (FIFO actor) and opened nothing.
            harness.awaitTrue("ReconnectRequested processed (second PAIR_AGAIN state)") {
                harness.states.count { it == LinkState.Error(LinkErrorReason.PAIR_AGAIN) } >= 2
            }
            assertEquals("no reconnect after bad_proof", 1, harness.bluetooth.openCount.get())
            assertEquals(LinkState.Error(LinkErrorReason.PAIR_AGAIN), harness.stateFlow.value)
        } finally {
            harness.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `full backoff schedule 2 5 15 30 then 60 seconds runs on virtual time`() = runTest {
        // The manager scope is the test backgroundScope, so its retry delays run on virtual
        // time: every scheduled delay is asserted at bound-1 (no attempt) and bound (attempt).
        val harness = Harness(poweredInitial = PowerState.ON, hint = true, scopeOverride = backgroundScope)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            runCurrent()
            assertEquals(1, harness.bluetooth.openCount.get())
            var expectedAttempts = 1
            for (delayMs in listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L, 60_000L)) {
                advanceTimeBy(delayMs - 1)
                runCurrent()
                assertEquals(
                    "no retry before the ${delayMs} ms backoff elapses",
                    expectedAttempts,
                    harness.bluetooth.openCount.get(),
                )
                advanceTimeBy(1)
                runCurrent()
                runCurrent()
                expectedAttempts++
                assertEquals(
                    "retry fires exactly at the ${delayMs} ms backoff",
                    expectedAttempts,
                    harness.bluetooth.openCount.get(),
                )
            }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `no second connection opens while a pairing attempt holds the lock`() {
        val harness = Harness(poweredInitial = PowerState.ON, hint = true)
        try {
            val manager = harness.manager()
            assertTrue(manager.tryBeginPairing())
            assertTrue("a second pairing attempt must be refused", !manager.tryBeginPairing())
            manager.start()
            harness.bluetooth.onConnected?.invoke("AA:BB")
            // Bounded absence wait, kept deliberately: AclConnected while the pairing
            // lock is held emits no state, so there is no drain signal to await — the
            // assertion's subject is "nothing opens while locked". Lock release is
            // proven deterministically by the awaitTrue after endPairing() below.
            Thread.sleep(400)
            assertEquals(0, harness.bluetooth.openCount.get())
            manager.endPairing()
            harness.bluetooth.onConnected?.invoke("AA:BB")
            harness.awaitTrue("connection after the pairing lock is released") {
                harness.bluetooth.openCount.get() >= 1
            }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `a failed connect retries after the first 2 s backoff`() {
        val harness = Harness(poweredInitial = PowerState.ON, hint = true)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("first attempt") { harness.bluetooth.openCount.get() == 1 }
            // Bounded absence wait, kept deliberately: the subject is real elapsed time
            // still under the 2 s backoff (the exact schedule is pinned on virtual time
            // by the full-backoff test above); the retry itself is awaited below.
            Thread.sleep(1_200)
            assertEquals("no retry before the 2 s backoff elapses", 1, harness.bluetooth.openCount.get())
            harness.awaitTrue("retry after backoff", timeoutMs = 8_000) { harness.bluetooth.openCount.get() >= 2 }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `completePairing while powered off runs the handshake but opens no session`() {
        // LNK-3/AV-16 (W-06): a driver-started pairing always completes its handshake even
        // while the car reports PowerState.OFF; only the session is refused, and the
        // connection is then closed. The delayed pump guarantees the actor has processed
        // the initial PowerChanged(OFF) long before the handshake can complete.
        val harness = Harness(poweredInitial = PowerState.OFF, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("power collector subscribed") { harness.poweredFlow.subscriptionCount.value >= 1 }
            val openAndRunCalls = AtomicInteger(0)
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } answers {
                openAndRunCalls.incrementAndGet()
                LinkSessionEnd.ClosedLocally
            }
            val transport = PipeTransport()
            startPhonePump(transport, FakePhoneServer(), frameDelayMs = 250)
            manager.completePairing(transport)
            harness.awaitTrue("handshake connection closed without a session") { transport.closed }
            assertEquals("no session opened while powered off", 0, openAndRunCalls.get())
            assertEquals(LinkState.Disconnected, harness.stateFlow.value)
            assertEquals(0, harness.bluetooth.openCount.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `session closing unpaired deletes the local pairing and clears content`() {
        // The real W-06 path: the manager connects, handshakes through the scripted phone,
        // runs the session via client.openAndRun, and that run's return value
        // (LinkSessionEnd.Closing(UNPAIRED)) is fed to the actor as Event.SessionEnded.
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            val fake = FakePhoneServer()
            harness.bluetooth.transportProvider = {
                PipeTransport().also { transport ->
                    harness.transports += transport
                    startPhonePump(transport, fake)
                }
            }
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } returns
                LinkSessionEnd.Closing(ClosingReason.UNPAIRED)
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("power collector subscribed") {
                harness.poweredFlow.subscriptionCount.value >= 1
            }
            harness.bluetooth.onConnected?.invoke("AA:BB")
            // Unpaired is published only after deleteLocalPairing returns, so reaching it
            // proves the delete and the capability/content clears have all happened.
            harness.awaitTrue("unpaired state after session closing") {
                harness.stateFlow.value == LinkState.Unpaired
            }
            verify(exactly = 1) { harness.pairingStore.deletePairing() }
            verify(exactly = 1) { harness.capabilitiesStore.clear() }
            assertEquals(LinkState.Unpaired, harness.stateFlow.value)
            assertEquals(1, harness.holder.clears.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `unpair while disconnected deletes locally only`() = kotlinx.coroutines.runBlocking {
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("manager collectors subscribed") {
                harness.poweredFlow.subscriptionCount.value >= 1
            }
            val outcome = manager.unpair()
            assertEquals(UnpairOutcome.LOCAL_ONLY, outcome)
            verify(exactly = 1) { harness.pairingStore.deletePairing() }
            verify(exactly = 1) { harness.capabilitiesStore.clear() }
            assertEquals(LinkState.Unpaired, harness.stateFlow.value)
            assertEquals(1, harness.holder.clears.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `unpair while connected notifies the phone first`() = kotlinx.coroutines.runBlocking {
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            every { harness.client.currentStatus() } returns Lp14Vectors.vectorStatus()
            coEvery { harness.client.request(any(), any()) } returns SessionReply.Response(JsonValueObjEmpty)
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("manager collectors subscribed") {
                harness.poweredFlow.subscriptionCount.value >= 1
            }
            val outcome = manager.unpair()
            assertEquals(UnpairOutcome.UNPAIRED_PHONE_NOTIFIED, outcome)
            verify(exactly = 1) { harness.pairingStore.deletePairing() }
            assertEquals(LinkState.Unpaired, harness.stateFlow.value)
        } finally {
            harness.close()
        }
    }

    // --- LNK-1: unknown hint keeps the full retry schedule (W-06 named test) ---

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `LNK-1 unknown hint with always failing transport retries at 2 5 15 30 then every 60 seconds`() = runTest {
        // The named LNK-1 case: hint stays unknown (null), no Bluetooth event ever arrives, and
        // the transport always fails. Every retry of the 2/5/15/30/60 schedule must still happen;
        // the old hint-clearing code stopped after the first failure.
        val harness = Harness(poweredInitial = PowerState.ON, hint = null, scopeOverride = backgroundScope)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            runCurrent()
            assertEquals(1, harness.bluetooth.openCount.get())
            var expectedAttempts = 1
            for (delayMs in listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L, 60_000L)) {
                advanceTimeBy(delayMs - 1)
                runCurrent()
                assertEquals(
                    "unknown hint must not stop the schedule before the ${delayMs} ms retry",
                    expectedAttempts,
                    harness.bluetooth.openCount.get(),
                )
                advanceTimeBy(1)
                runCurrent()
                runCurrent()
                expectedAttempts++
                assertEquals(
                    "retry fires at the ${delayMs} ms backoff with an unknown hint",
                    expectedAttempts,
                    harness.bluetooth.openCount.get(),
                )
            }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `LNK-1 an accepted hello marks the phone present so the schedule resumes despite a false hint`() {
        // Start with a known-absent hint: nothing opens. An accepted hello proves presence, so
        // after a pairing attempt ends the LNK-4 resume must schedule a retry even though the
        // Bluetooth hint still reports false.
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("power collector subscribed") { harness.poweredFlow.subscriptionCount.value >= 1 }
            harness.awaitTrue("hello collector subscribed") {
                harness.connectedStatuses.subscriptionCount.value >= 1
            }
            // Bounded absence wait, kept deliberately: with a false hint the Init event
            // opens nothing and emits nothing to await (collector subscriptions above
            // are already awaited) — the subject is absence at start.
            Thread.sleep(200)
            assertEquals("a false hint opens nothing at start", 0, harness.bluetooth.openCount.get())

            harness.connectedStatuses.tryEmit(Lp14Vectors.vectorStatus())
            // Bounded wait, kept deliberately: the collector-to-actor handoff
            // (HelloAccepted) has no acknowledgement seam — it only sets internal
            // flags. This lets the collector enqueue HelloAccepted; the actor's FIFO
            // queue then guarantees it is processed before the PairingEnded from
            // endPairing() below, which the final awaitTrue proves.
            Thread.sleep(300)
            assertTrue(manager.tryBeginPairing())
            manager.endPairing()

            harness.awaitTrue("retry scheduled after the hello marked the phone present") {
                harness.bluetooth.openCount.get() >= 1
            }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `LNK-1 a finished pairing marks the phone present so a failed session retries despite a false hint`() {
        // The driver-started pairing completes its handshake (which records presence); when that
        // session then ends transport-closed, the retry schedule must run even though the
        // Bluetooth hint still says false.
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("power collector subscribed") { harness.poweredFlow.subscriptionCount.value >= 1 }
            assertEquals(0, harness.bluetooth.openCount.get())
            val openAndRunCalls = AtomicInteger(0)
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } answers {
                openAndRunCalls.incrementAndGet()
                LinkSessionEnd.TransportClosed
            }
            val transport = PipeTransport()
            startPhonePump(transport, FakePhoneServer())
            manager.completePairing(transport)

            harness.awaitTrue("retry opens a fresh connection after the paired session failed") {
                harness.bluetooth.openCount.get() >= 1
            }
            assertTrue("the paired session really ran", openAndRunCalls.get() >= 1)
        } finally {
            harness.close()
        }
    }

    // --- LNK-3 / D-10: production power order, OFF latch, driver pairing ---

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `LNK-3 production order unknown then on - unknown never blocks and on resets the backoff`() = runTest {
        // Production order at manager start: UNKNOWN first (never blocks, retries run), then ON
        // (resumes at once and restarts the schedule from the 2 s step).
        val harness = Harness(poweredInitial = PowerState.UNKNOWN, hint = true, scopeOverride = backgroundScope)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            runCurrent()
            assertEquals("UNKNOWN must not block the first attempt", 1, harness.bluetooth.openCount.get())

            advanceTimeBy(2_000L)
            runCurrent()
            runCurrent()
            assertEquals("UNKNOWN must not stop the retry schedule", 2, harness.bluetooth.openCount.get())

            // The confirmed ON resumes immediately and resets the backoff.
            harness.poweredFlow.value = PowerState.ON
            runCurrent()
            runCurrent()
            assertEquals("ON resumes connecting at once", 3, harness.bluetooth.openCount.get())

            advanceTimeBy(1_999L)
            runCurrent()
            assertEquals("backoff restarted: no retry before 2 s", 3, harness.bluetooth.openCount.get())
            advanceTimeBy(1)
            runCurrent()
            runCurrent()
            assertEquals("backoff restarted: retry at 2 s after ON", 4, harness.bluetooth.openCount.get())
        } finally {
            harness.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `LNK-3 OFF then UNKNOWN stays latched off until a confirmed ON`() = runTest {
        // A known OFF latches: a following UNKNOWN (or a manual reconnect request) must not
        // resume connecting after the ignition-off clear; only a confirmed ON does (M-1).
        val harness = Harness(poweredInitial = PowerState.ON, hint = true, scopeOverride = backgroundScope)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            runCurrent()
            assertEquals(1, harness.bluetooth.openCount.get())

            harness.poweredFlow.value = PowerState.OFF
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals("OFF stops the schedule", 1, harness.bluetooth.openCount.get())

            harness.poweredFlow.value = PowerState.UNKNOWN
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals("OFF to UNKNOWN must not resume", 1, harness.bluetooth.openCount.get())

            manager.requestReconnect()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals("reconnect while latched off opens nothing", 1, harness.bluetooth.openCount.get())

            harness.poweredFlow.value = PowerState.ON
            runCurrent()
            runCurrent()
            assertEquals("a confirmed ON clears the latch and resumes at once", 2, harness.bluetooth.openCount.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `LNK-3 driver-started pairing completes its handshake and opens a session while power is unknown`() {
        // Companion to the powered-off case above: UNKNOWN is not OFF, so the session must open.
        val harness = Harness(poweredInitial = PowerState.UNKNOWN, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("power collector subscribed") { harness.poweredFlow.subscriptionCount.value >= 1 }
            val openAndRunCalls = AtomicInteger(0)
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } answers {
                openAndRunCalls.incrementAndGet()
                LinkSessionEnd.ClosedLocally
            }
            val transport = PipeTransport()
            startPhonePump(transport, FakePhoneServer(), frameDelayMs = 250)
            manager.completePairing(transport)
            harness.awaitTrue("handshake connection closed after the session") { transport.closed }
            assertEquals("a session opens on UNKNOWN power", 1, openAndRunCalls.get())
        } finally {
            harness.close()
        }
    }

    // --- LNK-5 residual: pairing-store changes clear in-memory state in the manager ---

    @Test
    fun `LNK-5 pairing changed listener clears client capabilities and held link content`() {
        // Direct re-pair (storePairing over an existing pairing, no delete) fires the store
        // listener the manager registered at init: the old phone's capabilities and held
        // content must go at once, not at the next hello.
        val harness = Harness(poweredInitial = PowerState.ON, hint = true)
        try {
            var listener: (() -> Unit)? = null
            every { harness.pairingStore.addPairingChangedListener(any()) } answers {
                listener = firstArg()
            }
            harness.manager()
            assertTrue("manager registers a pairing-changed listener at init", listener != null)

            listener!!.invoke()

            verify(exactly = 1) { harness.client.clearCapabilities() }
            assertEquals("held content cleared on pairing change", 1, harness.holder.clears.get())
        } finally {
            harness.close()
        }
    }

    // --- link:M1: the shown link problem ends with the session or pairing it belonged to ---

    private fun recordConnectProblem() {
        LinkLog.record(LinkLog.Entry(atMs = 1L, op = "connect", direction = "local", reason = "connect_failed"))
    }

    @Test(timeout = 30_000)
    fun `M1 an accepted hello clears the shown problem`() {
        LinkLog.clear()
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            harness.manager().start()
            harness.awaitTrue("hello collector subscribed") {
                harness.connectedStatuses.subscriptionCount.value >= 1
            }
            recordConnectProblem()

            harness.connectedStatuses.tryEmit(Lp14Vectors.vectorStatus())

            harness.awaitTrue("problem cleared by the session") { LinkLog.lastProblem.value == null }
        } finally {
            harness.close()
            LinkLog.clear()
        }
    }

    @Test(timeout = 30_000)
    fun `M1 a pairing change clears the shown problem of the previous pairing`() {
        LinkLog.clear()
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            var listener: (() -> Unit)? = null
            every { harness.pairingStore.addPairingChangedListener(any()) } answers { listener = firstArg() }
            harness.manager()
            recordConnectProblem()

            listener!!.invoke()

            assertEquals(null, LinkLog.lastProblem.value)
        } finally {
            harness.close()
            LinkLog.clear()
        }
    }

    /** Runs one session that the phone ends with `unpaired`; [stillPaired] is the store then. */
    private fun problemAfterUnpairedClosing(stillPaired: Boolean): String? {
        LinkLog.clear()
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            val fake = FakePhoneServer()
            harness.bluetooth.transportProvider = {
                PipeTransport().also { transport ->
                    harness.transports += transport
                    startPhonePump(transport, fake, frameDelayMs = 50)
                }
            }
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } answers {
                every { harness.pairingStore.isPaired() } returns stillPaired
                LinkSessionEnd.Closing(ClosingReason.UNPAIRED)
            }
            harness.manager().start()
            harness.awaitTrue("power collector subscribed") { harness.poweredFlow.subscriptionCount.value >= 1 }
            harness.bluetooth.onConnected?.invoke("AA:BB")
            harness.awaitTrue("unpaired state") { harness.stateFlow.value == LinkState.Unpaired }
            return LinkLog.lastProblem.value?.reason
        } finally {
            harness.close()
            LinkLog.clear()
        }
    }

    @Test(timeout = 30_000)
    fun `M1 a removal by the phone is shown as a problem`() {
        assertEquals("unpaired", problemAfterUnpairedClosing(stillPaired = true))
    }

    @Test(timeout = 30_000)
    fun `M1 an unpaired closing for a pairing the car already dropped is not a problem`() {
        assertEquals(null, problemAfterUnpairedClosing(stillPaired = false))
    }

    // --- LNK-9: debug TCP bypasses the Bluetooth hint, ACL and ignition ---

    @Test(timeout = 30_000)
    fun `LNK-9 debug TCP connects despite a false Bluetooth hint unknown power and an ACL drop`() {
        // With the debug TCP transport active the Bluetooth hint is unknown (never false), an
        // ACL disconnect is ignored and UNKNOWN power does not block: attempts keep launching
        // and retrying without any bonded-device/Bluetooth presence.
        val harness = Harness(poweredInitial = PowerState.UNKNOWN, hint = false, tcpActive = true)
        try {
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("first TCP attempt despite the false hint (states=${harness.states})", 15_000) {
                harness.states.count { it is LinkState.Connecting } >= 1
            }

            harness.bluetooth.onDisconnected?.invoke("AA:BB")

            harness.awaitTrue("TCP retry after the ignored ACL drop (states=${harness.states})", 15_000) {
                harness.states.count { it is LinkState.Connecting } >= 2
            }
            assertEquals("TCP never opens a Bluetooth transport", 0, harness.bluetooth.openCount.get())
        } finally {
            harness.close()
        }
    }

    private companion object {
        val JsonValueObjEmpty = com.bydmate.app.phonelink.protocol.JsonValue.Obj(emptyMap())
    }
}
