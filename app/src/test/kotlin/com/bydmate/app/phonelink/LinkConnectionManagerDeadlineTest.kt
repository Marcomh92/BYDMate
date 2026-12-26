package com.bydmate.app.phonelink

import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.Limits
import io.mockk.coEvery
import io.mockk.every
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The LP.5 handshake deadline at the manager boundary, on a clock the test moves. */
class LinkConnectionManagerDeadlineTest : LinkConnectionManagerFixture() {

    @Test(timeout = 30_000)
    fun `handshake frames that arrive 1 ms before the deadline still open the session`() {
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            val now = AtomicLong(100_000L)
            harness.clock = { now.get() }
            val openAndRunCalls = AtomicInteger(0)
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } answers {
                openAndRunCalls.incrementAndGet()
                LinkSessionEnd.ClosedLocally
            }
            val manager = harness.manager()
            manager.start()
            val transport = PipeTransport()
            harness.transports += transport
            val fake = FakePhoneServer()
            Thread {
                runCatching {
                    val reader = FrameReader(transport.phoneIn)
                    val writer = FrameWriter(transport.phoneToCarOut)
                    // The deadline is fixed at the handshake start: every reply arrives 1 ms before it.
                    var body = reader.readPlainFrame()
                    now.addAndGet(Limits.HANDSHAKE_TIMEOUT_MS - 1)
                    while (body != null) {
                        fake.onPlainBody(body)?.let { writer.writePlainFrame(it) }
                        body = reader.readPlainFrame()
                    }
                }
            }.apply { isDaemon = true; start() }

            manager.completePairing(transport)

            harness.awaitTrue("session opened after last-moment frames") { openAndRunCalls.get() == 1 }
        } finally {
            harness.close()
        }
    }

    @Test(timeout = 30_000)
    fun `a silent phone ends the handshake at its deadline without a session`() {
        val harness = Harness(poweredInitial = PowerState.ON, hint = false)
        try {
            val now = AtomicLong(100_000L)
            harness.clock = { now.get() }
            val openAndRunCalls = AtomicInteger(0)
            coEvery { harness.client.openAndRun(any(), any(), any(), any()) } answers {
                openAndRunCalls.incrementAndGet()
                LinkSessionEnd.ClosedLocally
            }
            val manager = harness.manager()
            manager.start()
            val transport = PipeTransport()
            harness.transports += transport
            val helloAtPhone = CountDownLatch(1)
            Thread {
                runCatching {
                    FrameReader(transport.phoneIn).readPlainFrame()
                    helloAtPhone.countDown()
                }
            }.apply { isDaemon = true; start() }
            manager.completePairing(transport)
            assertTrue("auth_hello reaches the phone", helloAtPhone.await(8, TimeUnit.SECONDS))

            now.addAndGet(Limits.HANDSHAKE_TIMEOUT_MS)

            harness.awaitTrue("timed out connection closed") { transport.closed }
            harness.awaitTrue("link reported down") { harness.stateFlow.value == LinkState.Disconnected }
            assertEquals(0, openAndRunCalls.get())
        } finally {
            harness.close()
        }
    }
}
