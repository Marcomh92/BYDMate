package com.bydmate.app.phonelink

import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.ConfirmRole
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.LinkCrypto
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.P256
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.jsonObject
import com.bydmate.app.phonelink.protocol.requireString
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * LNK-2 (W-06 named test): the phone confirms the pairing code first, then the driver confirms,
 * and the link connects on the SAME connection through the REAL [LinkConnectionManager] and
 * [LinkPairingManager] with one reader handed from pairing into the handshake. A second reader
 * in the handshake would swallow the buffered first frame and the Connected assertion below
 * would never be reached.
 *
 * Logic verified: real manager + real pairing manager over a pipe transport with the scripted
 * [FakePhoneServer] pump sending its own `pair_confirm` immediately after the reveal; the
 * session runs on the handed-over transport and the state reaches Connected on it.
 * Bugs documented: none.
 */
class LinkReadinessW06PhoneFirstTest {

    private class PipeTransport : LinkTransportConnection {
        val carToPhoneOut = PipedOutputStream()
        val phoneIn = PipedInputStream(carToPhoneOut, 65_536)
        val phoneToCarOut = PipedOutputStream()
        val carIn = PipedInputStream(phoneToCarOut, 65_536)

        override val input: InputStream = carIn
        override val output: OutputStream = carToPhoneOut

        @Volatile
        var closed = false

        override fun close() {
            closed = true
            runCatching { carToPhoneOut.close() }
            runCatching { phoneToCarOut.close() }
        }
    }

    private val device = PairedBluetoothDevice(name = "Invented Phone", address = "AA:BB:CC:DD:EE:FF")

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LoopWithTooManyJumpStatements") // one real manager, pairing and phone-pump timeline end to end
    @Test(timeout = 60_000)
    fun `LNK-2 phone confirms first then car confirms - connected on the same connection`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = PipeTransport()
        val fake = FakePhoneServer()
        val stored = AtomicBoolean(false)
        val nowMs = 100_000L

        val stateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
        val client = mockk<LinkClient>(relaxed = true)
        every { client.state } returns stateFlow
        every { client.connectedStatus } returns MutableSharedFlow(extraBufferCapacity = 4)
        every { client.currentStatus() } returns null
        every { client.setState(any()) } answers { stateFlow.value = firstArg() }
        val sessionConnection = AtomicReference<LinkTransportConnection?>()
        val releaseSession = CountDownLatch(1)
        coEvery { client.openAndRun(any(), any(), any(), any()) } answers {
            sessionConnection.set(firstArg<LinkTransportConnection>())
            stateFlow.value = LinkState.Connected(phoneName = Lp14Vectors.PHONE_NAME, capabilities = LinkCapabilities.empty())
            // Hold the session open until the assertions are done (bounded so a failed run
            // cannot hang the suite).
            releaseSession.await(20, TimeUnit.SECONDS)
            LinkSessionEnd.ClosedLocally
        }

        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        every { pairingStore.isPaired() } answers { stored.get() }
        every { pairingStore.record() } answers {
            if (stored.get()) {
                LinkPairingRecord(
                    phoneId = Lp14Vectors.phoneId,
                    phoneName = Lp14Vectors.PHONE_NAME,
                    deviceAddress = device.address,
                )
            } else {
                null
            }
        }
        every { pairingStore.carId() } answers { Lp14Vectors.carId }
        // The handshake must use the key THIS pairing actually derived over the wire (the fake
        // derives it from the car's ephemeral pk_car), not the LP.14 vector key: the vector
        // key only matches when the phone never ran the pairing phase. The pairing manager
        // wipes the array it passed in, so copy on the way in; the manager wipes the loaded
        // copy too, so hand out a fresh copy per load.
        val storedKey = AtomicReference<ByteArray?>()
        every { pairingStore.loadPairingKey() } answers { storedKey.get()?.copyOf() ?: Lp14Vectors.pairingKeyK }
        every { pairingStore.versionBlock() } returns null
        every { pairingStore.storePairing(any(), any(), any(), any()) } answers {
            storedKey.set(firstArg<ByteArray>().copyOf())
            stored.set(true)
            true
        }

        val openCount = AtomicInteger(0)
        val bluetooth = object : LinkBluetooth {
            override fun isEnabled(): Boolean = true
            override fun bondedDevices(): List<PairedBluetoothDevice> = listOf(device)
            override fun connectedHint(address: String): Boolean? = null
            override fun openRfcomm(address: String): LinkTransportConnection {
                openCount.incrementAndGet()
                return transport
            }

            override fun registerAclObserver(
                onConnected: (String) -> Unit,
                onDisconnected: (String) -> Unit,
            ): AutoCloseable = AutoCloseable { }

            override fun cancelDiscovery() = Unit
        }
        val debugOptions = mockk<LinkDebugOptions> { every { isTcpActive() } returns false }
        val poweredFlow = MutableStateFlow(PowerState.ON)
        val connectionManager = LinkConnectionManager(
            bluetooth = bluetooth,
            arbiter = BtChannelArbiter(),
            pairingStore = pairingStore,
            client = client,
            clockSync = LinkClockSync(wallClock = { 0L }, logWarn = {}),
            trace = LinkTrace { 0L },
            contentGate = LinkContentGate(scope, wallClock = { 0L }),
            capabilitiesStore = mockk<LinkCapabilitiesStore>(relaxed = true),
            transportFactory = LinkTransportFactory(bluetooth, debugOptions),
            powerSignal = object : LinkPowerSignal {
                override val power: StateFlow<PowerState> = poweredFlow
            },
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            monotonic = { System.nanoTime() / 1_000_000 },
            appVersion = "3.0.0",
            carName = "Test Car",
        )
        val keyStore = mockk<LinkKeyStore>(relaxed = true)
        every { keyStore.isAvailable() } returns true
        val pairingManager = LinkPairingManager(
            connectionManager = connectionManager,
            pairingStore = pairingStore,
            keyStore = keyStore,
            monotonic = LinkClock { nowMs },
            trace = LinkTrace { 0L },
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            carName = "Test Car",
        )

        // The scripted phone: answers plain frames and, phone-confirms-first, sends its own
        // pair_confirm immediately after answering the car's pair_key reveal.
        val pumpThread = Thread {
            try {
                val reader = FrameReader(transport.phoneIn)
                val writer = FrameWriter(transport.phoneToCarOut)
                while (!transport.closed) {
                    val body = reader.readPlainFrame() ?: break
                    val type = StrictJson.parseObject(body).requireString(ContractNames.F_T)
                    val reply = fake.onPlainBody(body) ?: continue
                    // Phone-confirms-first: the phone's pair_confirm already went out right
                    // after the reveal below, so the fake's reply to the car's later
                    // pair_confirm must NOT be written — a real phone does not send its
                    // confirmation twice, and the duplicate frame would be the first thing
                    // the handshake reader sees (PROTOCOL_ERROR/RETRY in CarHandshake).
                    if (type == ContractNames.T_PAIR_CONFIRM) continue
                    writer.writePlainFrame(reply)
                    if (type == ContractNames.T_PAIR_KEY) {
                        writer.writePlainFrame(phoneConfirmBody(body))
                    }
                }
            } catch (@Suppress("SwallowedException") e: Exception) {
                // Stream ended or transport closed: the pump is done.
            }
        }.apply { isDaemon = true; start() }

        fun awaitTrue(description: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(15)
            }
            fail("timed out waiting for: $description (link=${stateFlow.value}, pairing=${pairingManager.state.value})")
        }

        try {
            connectionManager.start()
            pairingManager.start(device)
            awaitTrue("ShowCode state") { pairingManager.state.value is LinkPairingState.ShowCode }

            // The phone's early pair_confirm lands (and may sit buffered in the pairing reader)
            // before the driver confirms; the car must still be waiting for the driver.
            Thread.sleep(300)
            assertTrue(
                "still waiting for the driver, was ${pairingManager.state.value}",
                pairingManager.state.value is LinkPairingState.ShowCode,
            )

            pairingManager.confirm()

            awaitTrue("Paired state after the driver confirms") {
                pairingManager.state.value == LinkPairingState.Paired(Lp14Vectors.PHONE_NAME)
            }
            awaitTrue("Connected on the handed-over connection") {
                stateFlow.value is LinkState.Connected
            }
            assertTrue(
                "the session runs on the very transport pairing used",
                sessionConnection.get() === transport,
            )
            assertTrue("the phone accepted the car's confirm", fake.acceptedCarConfirm)
            assertTrue("the phone completed the handshake on this connection", fake.handshakeComplete)
            assertEquals("exactly one connection was opened (pairing reused for the session)", 1, openCount.get())
            assertFalse("the adopted connection stays open for the session", transport.closed)
        } finally {
            releaseSession.countDown()
            transport.close()
            scope.cancel()
            pumpThread.join(2_000)
        }
    }

    /** The phone's own pair_confirm MAC, independently derived from the captured pair_key. */
    private fun phoneConfirmBody(pairKeyBody: ByteArray): ByteArray {
        val json = StrictJson.parseObject(pairKeyBody)
        val pkCar = Base64Url.decodeExact(json.requireString(ContractNames.F_PK), 65)!!
        val nCar = Base64Url.decodeExact(json.requireString(ContractNames.F_NONCE), 32)!!
        val z = P256.ecdhX(Lp14Vectors.dPhone, pkCar)
        val transcript = LinkCrypto.pairingTranscript(
            Lp14Vectors.carId, Lp14Vectors.phoneId, pkCar, Lp14Vectors.pkPhone, nCar, Lp14Vectors.nPhone,
        )
        val prk = LinkCrypto.pairingPrk(nCar, Lp14Vectors.nPhone, z)
        val key = LinkCrypto.pairingKey(prk, transcript)
        val mac = LinkCrypto.confirmMac(key, ConfirmRole.PHONE, transcript)
        LinkCrypto.wipe(z, prk)
        return StrictJson.writeBytes(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_CONFIRM)
                put(ContractNames.F_MAC, Base64Url.encode(mac))
            },
        )
    }
}

/*
 * Logic verified: see class doc.
 * Bugs documented: none.
 * Fakes updated: none; the scripted FakePhoneServer pump is local to this file.
 */
