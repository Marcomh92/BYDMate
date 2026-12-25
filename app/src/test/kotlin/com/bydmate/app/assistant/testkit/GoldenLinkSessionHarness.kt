package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.phonelink.FakePhoneServer
import com.bydmate.app.phonelink.LinkBackendRouter
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkCapabilitiesStore
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkPushBus
import com.bydmate.app.phonelink.LinkRpc
import com.bydmate.app.phonelink.LinkSessionEnd
import com.bydmate.app.phonelink.LinkTrace
import com.bydmate.app.phonelink.LinkTransportConnection
import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SessionKeys
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.StrictJson
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel

/** Wall instant of the strict fake's seeded session status (`phonelink/transcripts.json`). */
const val GOLDEN_LINK_NOW_MS: Long = 1797638400000L

/**
 * W-19b golden harness: a real [LinkClient] session over pipe transport with the strict
 * [FakePhoneServer] as the phone role — the minimal copy of the `LinkClientIntegrationTest`
 * harness, exposing the production [LinkCalendarSource]/[LinkMessagesSource] over the real
 * router so golden scenarios drive calendar and message data through a real link session
 * (hello, framing, crypto, codecs and the fake's LP.9 validation included).
 */
class GoldenLinkSessionHarness(
    private val nowMs: Long = GOLDEN_LINK_NOW_MS,
    /** Replaces the fake's seeded session status; the fake's clocks then read [nowMs]. */
    status: SessionStatus? = null,
) {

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

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val fake = FakePhoneServer()
    private val lock = Any()
    private val transport = PipeTransport()
    private val phoneWriter = FrameWriter(transport.phoneToCarOut)
    internal val bus = LinkPushBus(scope)
    internal val clockSync = LinkClockSync(wallClock = { nowMs }, logWarn = {})
    internal val client = LinkClient(
        capabilitiesStore = LinkCapabilitiesStore(
            AssistantSettings(FakeSharedPreferences()),
            wallClock = { nowMs },
        ),
        clockSync = clockSync,
        trace = LinkTrace { 0L },
        pushBus = bus,
        scope = scope,
        ioDispatcher = Dispatchers.IO,
        monotonic = LinkClock { System.nanoTime() / 1_000_000 },
        wallClock = { nowMs },
    )

    init {
        if (status != null) {
            fake.status = status
            fake.pingNowMs = nowMs
            fake.fakeNowMs = nowMs
        }
    }

    internal val router: LinkBackendRouter = LinkBackendRouter(
        real = LinkRpc(client, clockSync),
        fake = null,
        debugEnabled = false,
    )

    /** Production calendar source over the real session. */
    val calendarSource: LinkCalendarSource = LinkCalendarSource(router)

    /** Production messages source over the real session. */
    val messagesSource: LinkMessagesSource = LinkMessagesSource(router, bus)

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

    private fun keys(): SessionKeys {
        val hs = CarHandshake(Lp14Vectors.pairingKeyK, Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(1_000L)
        val challenge = fake.onPlainBody(hs.pollOutbound()!!)!!
        hs.onPlainFrame(challenge, 1_001L)
        val ok = fake.onPlainBody(hs.pollOutbound()!!)!!
        return (hs.onPlainFrame(ok, 1_002L) as HandshakeResult.Ready).keys
    }

    /** Starts the client session run; requests complete once the hello exchange settles. */
    fun start(): Deferred<LinkSessionEnd> = scope.async {
        client.openAndRun(
            transport,
            keys(),
            SessionHelloRequest(carVersion = "3.0.0", carName = "Test Car"),
            "Test Phone",
        )
    }

    /** Every operation the fake received, in wire order. */
    fun receivedOps(): List<String> = synchronized(lock) { fake.receivedRequests.map { it.op } }

    /** Sends a phone push with the raw contract body [json] over the live session. */
    fun push(op: String, json: String) {
        synchronized(lock) { phoneWriter.writeSecureFrame(fake.push(op, StrictJson.parseObject(json))) }
    }

    /** Scripts the fake's response body for [op]. */
    fun script(op: String, json: String) {
        synchronized(lock) { fake.scriptedResponses[op] = StrictJson.parseObject(json) }
    }

    fun close() {
        scope.cancel()
        transport.close()
        pumpThread.interrupt()
    }
}
