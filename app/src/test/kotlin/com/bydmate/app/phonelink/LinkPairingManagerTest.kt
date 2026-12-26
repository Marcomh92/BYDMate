package com.bydmate.app.phonelink

import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.ConfirmRole
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkCrypto
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.P256
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.jsonObject
import com.bydmate.app.phonelink.protocol.requireString
import io.mockk.every
import io.mockk.mockk
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [LinkPairingManager] over a pipe transport with the scripted [FakePhoneServer] as the phone
 * (W-02/TST-6): accept stores the pairing and hands the connection over, reject and the decision
 * timeout end in `Failed(CANCELLED)`, a dropped transport ends in `Failed(FAILED)`, a cancel
 * before the code ends in `Failed(CANCELLED)`, an unavailable keystore refuses to start, and the
 * phone-confirms-first ordering still completes on the same connection once the driver confirms.
 *
 * Logic verified at the manager boundary with real threads and bounded polling waits; the phone
 * pump answers plain frames, optionally withholding the first reply or sending its own
 * `pair_confirm` immediately after the reveal (computed here from the LP.14 vector key pair).
 * Bugs documented: none at this layer (the LNK-2 same-connection fix is W-06; the
 * phone-confirms-first test is its regression guard).
 */
class LinkPairingManagerTest {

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

    /** LAST_MOMENT: the clock stands 1 ms before the running phase's deadline when each reply arrives. */
    private enum class PumpMode { NORMAL, PHONE_CONFIRMS_FIRST, WITHHOLD_FIRST, LAST_MOMENT }

    private inner class Harness(
        val mode: PumpMode = PumpMode.NORMAL,
        keyStoreAvailable: Boolean = true,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fake = FakePhoneServer()
        val transport = PipeTransport()
        val openCount = AtomicInteger(0)
        val endPairingCount = AtomicInteger(0)
        val completedWith = mutableListOf<LinkTransportConnection>()

        @Volatile
        var nowMs: Long = 100_000L

        @Volatile
        var storedPhoneId: ByteArray? = null

        @Volatile
        var storedPhoneName: String? = null

        val framesAtPhone = AtomicInteger(0)

        val connectionManager = mockk<LinkConnectionManager>(relaxed = true)
        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        val keyStore = mockk<LinkKeyStore>(relaxed = true)
        val manager: LinkPairingManager

        private val pumpThread: Thread

        init {
            every { keyStore.isAvailable() } returns keyStoreAvailable
            every { pairingStore.carId() } answers { Lp14Vectors.carId }
            every { pairingStore.storePairing(any(), any(), any(), any()) } answers {
                storedPhoneId = secondArg<ByteArray>().copyOf()
                storedPhoneName = thirdArg<String>()
                true
            }
            every { connectionManager.tryBeginPairing() } returns true
            every { connectionManager.openPairingConnection(any()) } answers {
                openCount.incrementAndGet()
                transport
            }
            every { connectionManager.completePairing(any(), any()) } answers {
                completedWith += firstArg<LinkTransportConnection>()
            }
            every { connectionManager.endPairing() } answers { endPairingCount.incrementAndGet() }
            manager = LinkPairingManager(
                connectionManager = connectionManager,
                pairingStore = pairingStore,
                keyStore = keyStore,
                monotonic = LinkClock { nowMs },
                trace = LinkTrace { 0L },
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                carName = "Test Car",
            )
            pumpThread = Thread { pump() }.apply { isDaemon = true; start() }
        }

        private fun pump() {
            try {
                val reader = FrameReader(transport.phoneIn)
                val writer = FrameWriter(transport.phoneToCarOut)
                var first = true
                while (!transport.closed) {
                    val body = reader.readPlainFrame() ?: break
                    val withhold = first && mode == PumpMode.WITHHOLD_FIRST
                    first = false
                    framesAtPhone.incrementAndGet()
                    if (!withhold) replyToFrame(writer, body)
                }
            } catch (@Suppress("SwallowedException") e: Exception) {
                // Stream ended or transport closed: the pump is done.
            }
        }

        private fun replyToFrame(writer: FrameWriter, body: ByteArray) {
            val type = StrictJson.parseObject(body).requireString(ContractNames.F_T)
            val reply = fake.onPlainBody(body) ?: return
            if (mode == PumpMode.LAST_MOMENT) {
                val phaseMs = if (type == ContractNames.T_PAIR_CONFIRM) {
                    Limits.PAIR_PEER_CONFIRM_TIMEOUT_MS
                } else {
                    Limits.PAIR_STEP_TIMEOUT_MS
                }
                nowMs += phaseMs - 1
            }
            writer.writePlainFrame(reply)
            if (mode == PumpMode.PHONE_CONFIRMS_FIRST && type == ContractNames.T_PAIR_KEY) {
                writer.writePlainFrame(phoneConfirmBody(body))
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

        fun awaitState(description: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(15)
            }
            fail("timed out waiting for: $description (state=${manager.state.value})")
        }

        fun awaitShowCode(): LinkPairingState.ShowCode {
            awaitState("ShowCode state") { manager.state.value is LinkPairingState.ShowCode }
            return manager.state.value as LinkPairingState.ShowCode
        }

        fun close() {
            transport.close()
            scope.cancel()
            pumpThread.join(2_000)
        }
    }

    private val device = PairedBluetoothDevice(name = "Invented Phone", address = "AA:BB:CC:DD:EE:FF")

    @Test(timeout = 30_000)
    fun `pairing accept stores the pairing and hands the same connection to the manager`() {
        val harness = Harness()
        try {
            harness.manager.start(device)
            val shown = harness.awaitShowCode()
            assertEquals(device.name, shown.deviceName)
            assertEquals(Lp14Vectors.PHONE_NAME, shown.peerName)
            assertTrue("SAS shown as grouped digits", shown.code.matches(Regex("[0-9]{3} [0-9]{3}")))

            harness.manager.confirm()

            harness.awaitState("Paired after accept") {
                harness.manager.state.value == LinkPairingState.Paired(Lp14Vectors.PHONE_NAME)
            }
            assertTrue(Lp14Vectors.phoneId.contentEquals(harness.storedPhoneId!!))
            assertEquals(Lp14Vectors.PHONE_NAME, harness.storedPhoneName)
            assertEquals(listOf<LinkTransportConnection>(harness.transport), harness.completedWith)
            assertFalse("adopted connection must stay open for the handshake", harness.transport.closed)
            assertEquals(1, harness.endPairingCount.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `pairing reject ends in Failed CANCELLED and closes the connection`() {
        val harness = Harness()
        try {
            harness.manager.start(device)
            harness.awaitShowCode()

            harness.manager.cancel()

            harness.awaitState("Failed CANCELLED after reject") {
                harness.manager.state.value == LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
            }
            harness.awaitState("connection closed") { harness.transport.closed }
            assertTrue(harness.completedWith.isEmpty())
            assertEquals(null, harness.storedPhoneId)
            assertEquals(1, harness.endPairingCount.get())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `pairing decision timeout ends in Failed CANCELLED`() {
        val harness = Harness()
        try {
            harness.manager.start(device)
            harness.awaitShowCode()

            // Advance the virtual monotonic clock past the 60 s user-decision deadline.
            harness.nowMs += 61_000L

            harness.awaitState("Failed CANCELLED after timeout") {
                harness.manager.state.value == LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
            }
            assertTrue(harness.completedWith.isEmpty())
            assertEquals(null, harness.storedPhoneId)
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `frames that arrive 1 ms before each phase deadline still complete the pairing`() {
        val harness = Harness(mode = PumpMode.LAST_MOMENT)
        try {
            harness.manager.start(device)
            harness.awaitShowCode()

            harness.manager.confirm()

            harness.awaitState("Paired with last-moment frames") {
                harness.manager.state.value == LinkPairingState.Paired(Lp14Vectors.PHONE_NAME)
            }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `a silent phone ends the step at its deadline and closes the pending read`() {
        val harness = Harness(mode = PumpMode.WITHHOLD_FIRST)
        try {
            harness.manager.start(device)
            harness.awaitState("pair_start at the phone") { harness.framesAtPhone.get() == 1 }

            harness.nowMs += Limits.PAIR_STEP_TIMEOUT_MS

            harness.awaitState("Failed CANCELLED after the step timeout") {
                harness.manager.state.value == LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
            }
            harness.awaitState("connection closed") { harness.transport.closed }
            harness.awaitState("pairing lock released") { harness.endPairingCount.get() == 1 }
            assertTrue(harness.completedWith.isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `transport disconnect during pairing ends in Failed FAILED`() {
        val harness = Harness()
        try {
            harness.manager.start(device)
            harness.awaitShowCode()

            harness.transport.close()

            harness.awaitState("Failed FAILED after disconnect") {
                harness.manager.state.value == LinkPairingState.Failed(LinkPairingFailureReason.FAILED)
            }
            assertTrue(harness.completedWith.isEmpty())
            assertEquals(null, harness.storedPhoneId)
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `cancel before the code ends in Failed CANCELLED`() {
        val harness = Harness(mode = PumpMode.WITHHOLD_FIRST)
        try {
            harness.manager.start(device)
            assertEquals(LinkPairingState.Connecting(device), harness.manager.state.value)

            harness.manager.cancel()

            harness.awaitState("Failed CANCELLED after early cancel") {
                harness.manager.state.value == LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
            }
            assertTrue(harness.completedWith.isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `L5 cancel during a blocking connect fails at once and closes the late socket`() {
        val harness = Harness()
        val connectReturns = CountDownLatch(1)
        every { harness.connectionManager.openPairingConnection(any()) } answers {
            connectReturns.await(20, TimeUnit.SECONDS)
            harness.transport
        }
        try {
            harness.manager.start(device)

            harness.manager.cancel()

            harness.awaitState("Failed CANCELLED while the connect still blocks", timeoutMs = 5_000) {
                harness.manager.state.value == LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
            }
            harness.awaitState("pairing lock released") { harness.endPairingCount.get() == 1 }

            connectReturns.countDown()

            harness.awaitState("the late socket is closed") { harness.transport.closed }
            assertTrue(harness.completedWith.isEmpty())
        } finally {
            connectReturns.countDown()
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `phone confirms first completes on the same connection after the driver confirms`() {
        val harness = Harness(mode = PumpMode.PHONE_CONFIRMS_FIRST)
        try {
            harness.manager.start(device)
            harness.awaitShowCode()
            // Give the early pair_confirm a chance to be consumed before confirming; the state
            // must stay ShowCode (the car still waits for the driver's own confirmation).
            Thread.sleep(300)
            assertTrue(
                "still waiting for the driver, was ${harness.manager.state.value}",
                harness.manager.state.value is LinkPairingState.ShowCode,
            )

            harness.manager.confirm()

            harness.awaitState("Paired after phone-first accept") {
                harness.manager.state.value == LinkPairingState.Paired(Lp14Vectors.PHONE_NAME)
            }
            assertTrue(Lp14Vectors.phoneId.contentEquals(harness.storedPhoneId!!))
            assertEquals(listOf<LinkTransportConnection>(harness.transport), harness.completedWith)
            assertFalse(harness.transport.closed)
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `unavailable keystore refuses pairing without opening a connection`() {
        val harness = Harness(keyStoreAvailable = false)
        try {
            harness.manager.start(device)
            harness.awaitState("Failed KEY_STORE_UNAVAILABLE") {
                harness.manager.state.value ==
                    LinkPairingState.Failed(LinkPairingFailureReason.KEY_STORE_UNAVAILABLE)
            }
            assertEquals(0, harness.openCount.get())
            assertEquals(0, harness.endPairingCount.get())
            assertTrue(harness.completedWith.isEmpty())
        } finally {
            harness.close()
        }
    }
}
