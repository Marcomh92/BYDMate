package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.FrameWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ConnectionFrameReader.read] around its timeout, in virtual time: the io dispatcher runs the
 * blocking read a fixed delay after it was requested, so a frame can be delivered at exactly the
 * virtual moment the timeout ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionFrameReaderTest {

    /**
     * Runs every task [delayMs] of virtual time after its dispatch. The delay is registered inside
     * [dispatch] (UNDISPATCHED), so it is ordered before a timeout the dispatching caller sets up
     * afterwards for the same moment. NonCancellable: a resumption of a cancelled reader must
     * still run, or a failed test would hang instead of reporting.
     */
    private class DelayingDispatcher(private val scope: TestScope) : CoroutineDispatcher() {
        var delayMs = 1L

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val wait = delayMs
            scope.launch(NonCancellable, start = CoroutineStart.UNDISPATCHED) {
                delay(wait)
                block.run()
            }
        }
    }

    private class StreamConnection(override val input: InputStream) : LinkTransportConnection {
        override val output: OutputStream = ByteArrayOutputStream()
        override fun close() = Unit
    }

    private val first = "first".toByteArray()
    private val second = "second".toByteArray()

    private fun TestScope.readerOver(io: DelayingDispatcher, vararg bodies: ByteArray): ConnectionFrameReader {
        val bytes = ByteArrayOutputStream()
        val writer = FrameWriter(bytes)
        bodies.forEach { writer.writePlainFrame(it) }
        // backgroundScope: a failed assertion must not leave the test waiting for the read loop.
        val input = ByteArrayInputStream(bytes.toByteArray())
        val reader = ConnectionFrameReader(StreamConnection(input), backgroundScope, io)
        // Lets the read loop start and wait for its first request.
        advanceUntilIdle()
        return reader
    }

    private fun bodyOf(item: ConnectionFrameReader.Item?): ByteArray? =
        (item as? ConnectionFrameReader.Item.Frame)?.body

    @Test
    fun `a frame delivered at the moment the timeout ends is not lost`() = runTest {
        val io = DelayingDispatcher(this)
        val reader = readerOver(io, first)
        io.delayMs = TIMEOUT_MS

        val item = reader.read(secure = false, timeoutMs = TIMEOUT_MS)
            ?: reader.read(secure = false, timeoutMs = TIMEOUT_MS)

        assertArrayEquals(first, bodyOf(item))
        reader.cancel()
    }

    @Test
    fun `a timed out read stays pending and a later call returns its frame in order`() = runTest {
        val io = DelayingDispatcher(this)
        val reader = readerOver(io, first, second)
        io.delayMs = TIMEOUT_MS * 2 + TIMEOUT_MS / 2

        assertNull(reader.read(secure = false, timeoutMs = TIMEOUT_MS))
        assertNull(reader.read(secure = false, timeoutMs = TIMEOUT_MS))
        assertArrayEquals(first, bodyOf(reader.read(secure = false, timeoutMs = TIMEOUT_MS)))

        io.delayMs = 1L
        assertArrayEquals(second, bodyOf(reader.read(secure = false, timeoutMs = TIMEOUT_MS)))
        assertEquals(ConnectionFrameReader.Item.Eof, reader.read(secure = false, timeoutMs = TIMEOUT_MS))
        reader.cancel()
    }

    private companion object {
        const val TIMEOUT_MS = 100L
    }
}
