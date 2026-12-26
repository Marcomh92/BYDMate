package com.bydmate.app.phonelink

import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import io.mockk.every
import io.mockk.mockk
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.fail
import org.junit.Test

/** Fake transports, the scripted phone pump and the manager harness of the connection-manager tests. */
abstract class LinkConnectionManagerFixture {

    protected class FakeBluetooth(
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

    protected class PipeTransport : LinkTransportConnection {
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
    protected fun pumpOnePlainFrame(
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
    protected fun startPhonePump(transport: PipeTransport, fake: FakePhoneServer, frameDelayMs: Long = 0): Thread {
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

    protected class Holder : LinkContentHolder {
        val clears = AtomicInteger(0)
        override fun clearLinkContent() {
            clears.incrementAndGet()
        }
    }

    protected class Harness(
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

        /** The manager's monotonic clock; a test may freeze or move it. */
        @Volatile
        var clock: () -> Long = { System.nanoTime() / 1_000_000 }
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
                monotonic = { clock() },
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
}
