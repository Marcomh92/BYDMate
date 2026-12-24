package com.bydmate.app.phonelink

import com.bydmate.app.data.automation.PairedBluetoothDevice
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
    private fun startPhonePump(transport: PipeTransport, fake: FakePhoneServer): Thread {
        val thread = Thread {
            try {
                val reader = FrameReader(transport.phoneIn)
                val writer = FrameWriter(transport.phoneToCarOut)
                while (!transport.closed) {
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
        poweredInitial: Boolean,
        hint: Boolean?,
        scopeOverride: CoroutineScope? = null,
    ) {
        val scope: CoroutineScope = scopeOverride ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val ownsScope = scopeOverride == null
        val poweredFlow = MutableStateFlow(poweredInitial)
        val stateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
        val sessionEnds = MutableSharedFlow<LinkSessionEnd>(extraBufferCapacity = 4)
        val connectedStatuses = MutableSharedFlow<com.bydmate.app.phonelink.protocol.SessionStatus>(extraBufferCapacity = 4)
        val client = mockk<LinkClient>(relaxed = true)
        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        val capabilitiesStore = mockk<LinkCapabilitiesStore>(relaxed = true)
        val holder = Holder()
        val contentGate = LinkContentGate(scope, wallClock = { 0L })
        val transports = CopyOnWriteArrayList<PipeTransport>()
        val bluetooth = FakeBluetooth(hint) {
            PipeTransport().also { transports += it }
        }

        init {
            every { client.state } returns stateFlow
            every { client.sessionEnds } returns sessionEnds
            every { client.connectedStatus } returns connectedStatuses
            every { client.currentStatus() } returns null
            every { client.setState(any()) } answers { stateFlow.value = firstArg() }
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
            val debugOptions = mockk<LinkDebugOptions> { every { isTcpActive() } returns false }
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
                powerSignal = LinkPowerSignal { poweredFlow },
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
        val harness = Harness(poweredInitial = true, hint = true)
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
            Thread.sleep(400)
            assertEquals(1, harness.bluetooth.openCount.get())
            assertEquals(LinkState.Error(LinkErrorReason.PAIR_AGAIN), harness.stateFlow.value)
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `version at handshake blocks until a reconnect is requested, then retries`() {
        val harness = Harness(poweredInitial = true, hint = true)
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
        val harness = Harness(poweredInitial = true, hint = true)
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
            Thread.sleep(400)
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
        val harness = Harness(poweredInitial = true, hint = true, scopeOverride = backgroundScope)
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
        val harness = Harness(poweredInitial = true, hint = true)
        try {
            val manager = harness.manager()
            assertTrue(manager.tryBeginPairing())
            assertTrue("a second pairing attempt must be refused", !manager.tryBeginPairing())
            manager.start()
            harness.bluetooth.onConnected?.invoke("AA:BB")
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
        val harness = Harness(poweredInitial = true, hint = true)
        try {
            harness.bluetooth.transportProvider = { throw IOException("no route") }
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("first attempt") { harness.bluetooth.openCount.get() == 1 }
            Thread.sleep(1_200)
            assertEquals("no retry before the 2 s backoff elapses", 1, harness.bluetooth.openCount.get())
            harness.awaitTrue("retry after backoff", timeoutMs = 8_000) { harness.bluetooth.openCount.get() >= 2 }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `completePairing while powered off closes the connection without a handshake`() {
        val harness = Harness(poweredInitial = false, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            // Synchronize on collector subscription, then use a barrier session-end event:
            // the actor is FIFO, so once the PhoneTooOld end event is processed (observable
            // Error state), the Powered(false) event sent on subscription was processed too.
            harness.awaitTrue("powered collector subscribed") { harness.poweredFlow.subscriptionCount.value >= 1 }
            harness.awaitTrue("sessionEnds collector subscribed") { harness.sessionEnds.subscriptionCount.value >= 1 }
            harness.sessionEnds.tryEmit(LinkSessionEnd.PhoneTooOld)
            harness.awaitTrue("actor processed the powered event (barrier)") {
                harness.stateFlow.value == LinkState.Error(LinkErrorReason.UPDATE_PHONE_APP)
            }
            val transport = PipeTransport()
            manager.completePairing(transport)
            // The powered-off branch closes synchronously inside completePairing.
            assertTrue("stale pairing connection closed without a handshake", transport.closed)
            assertEquals(0, harness.bluetooth.openCount.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `session closing unpaired deletes the local pairing and clears content`() {
        val harness = Harness(poweredInitial = true, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            // Wait until the manager's sessionEnds collector is actually subscribed
            // (replay = 0: an early tryEmit would be dropped silently).
            harness.awaitTrue("sessionEnds collector subscribed") {
                harness.sessionEnds.subscriptionCount.value >= 1
            }
            harness.sessionEnds.tryEmit(LinkSessionEnd.Closing(com.bydmate.app.phonelink.protocol.ClosingReason.UNPAIRED))
            harness.awaitTrue("deletePairing called") {
                runCatching {
                    verify(exactly = 1) { harness.pairingStore.deletePairing() }
                    true
                }.getOrDefault(false)
            }
            verify(exactly = 1) { harness.capabilitiesStore.clear() }
            assertEquals(LinkState.Unpaired, harness.stateFlow.value)
            assertEquals(1, harness.holder.clears.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `unpair while disconnected deletes locally only`() = kotlinx.coroutines.runBlocking {
        val harness = Harness(poweredInitial = true, hint = false)
        try {
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("manager collectors subscribed") {
                harness.sessionEnds.subscriptionCount.value >= 1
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
        val harness = Harness(poweredInitial = true, hint = false)
        try {
            every { harness.client.currentStatus() } returns Lp14Vectors.vectorStatus()
            coEvery { harness.client.request(any(), any()) } returns SessionReply.Response(JsonValueObjEmpty)
            val manager = harness.manager()
            manager.start()
            harness.awaitTrue("manager collectors subscribed") {
                harness.sessionEnds.subscriptionCount.value >= 1
            }
            val outcome = manager.unpair()
            assertEquals(UnpairOutcome.UNPAIRED_PHONE_NOTIFIED, outcome)
            verify(exactly = 1) { harness.pairingStore.deletePairing() }
            assertEquals(LinkState.Unpaired, harness.stateFlow.value)
        } finally {
            harness.close()
        }
    }

    private companion object {
        val JsonValueObjEmpty = com.bydmate.app.phonelink.protocol.JsonValue.Obj(emptyMap())
    }
}
