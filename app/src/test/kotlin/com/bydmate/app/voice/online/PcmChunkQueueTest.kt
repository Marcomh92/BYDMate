package com.bydmate.app.voice.online

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/** [PcmChunkQueue] hand-off contract: finish preserves buffered chunks, cancel drops them,
 *  the read side is read-only, and the end marker is delivered exactly once through
 *  poll/take/peek (never through iterator/contains, which delegate to the backing buffer). */
@Suppress("TooManyFunctions") // one test per distinct queue end-state or race
class PcmChunkQueueTest {

    @Test
    fun `offer then poll returns chunks in arrival order`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        assertTrue(queue.offer(floatArrayOf(1f)))
        assertTrue(queue.offer(floatArrayOf(2f, 3f)))
        assertFalse(queue.isEnded)
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(1f)))
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(2f, 3f)))
        assertNull(queue.chunks.poll())
    }

    @Test
    fun `finish preserves buffered chunks then delivers the end marker once`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        queue.offer(floatArrayOf(1f))
        queue.finish()
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(1f)))
        assertEquals(0, queue.chunks.poll()?.size)
        assertNull("end marker delivered exactly once", queue.chunks.poll())
        assertTrue(queue.chunks.isEmpty())
        assertEquals(0, queue.chunks.size)
        assertSame(PcmChunkQueue.END_OF_STREAM, queue.chunks.take())
    }

    @Test
    fun `pending end marker counts in size and peek does not consume it`() = runTest {
        val queue = PcmChunkQueue(capacity = 2)
        queue.finish()
        assertEquals(1, queue.chunks.size)
        assertFalse(queue.chunks.isEmpty())
        assertEquals(0, queue.chunks.peek()?.size)
        assertEquals(0, queue.chunks.peek()?.size)
        assertEquals(0, queue.chunks.poll(1, TimeUnit.SECONDS)?.size)
        assertNull(queue.chunks.poll(1, TimeUnit.SECONDS))
        assertTrue(queue.chunks.isEmpty())
    }

    @Test
    fun `cancel drops buffered chunks and the next poll is the end marker`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        queue.offer(floatArrayOf(1f))
        queue.offer(floatArrayOf(2f))
        queue.cancel()
        assertTrue(queue.isEnded)
        assertEquals(0, queue.chunks.poll()?.size)
        assertNull(queue.chunks.poll())
    }

    @Test
    fun `take returns buffered chunks then the end marker without blocking after cancel`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        queue.offer(floatArrayOf(7f))
        assertTrue(queue.chunks.take().contentEquals(floatArrayOf(7f)))
        queue.cancel()
        assertEquals(0, queue.chunks.take().size)
    }

    @Test
    fun `offer of an empty array is ignored and never becomes the end marker`() = runTest {
        val queue = PcmChunkQueue(capacity = 2)
        assertTrue(queue.offer(FloatArray(0)))
        assertFalse(queue.isEnded)
        assertNull(queue.chunks.poll())
        queue.finish()
        assertEquals(0, queue.chunks.poll()?.size)
    }

    @Test
    fun `offer after finish or cancel returns false and enqueues nothing`() = runTest {
        val finished = PcmChunkQueue(capacity = 2)
        finished.finish()
        assertFalse(finished.offer(floatArrayOf(1f)))
        val cancelled = PcmChunkQueue(capacity = 2)
        cancelled.cancel()
        assertFalse(cancelled.offer(floatArrayOf(1f)))
    }

    @Test
    fun `offer suspends while full and resumes when the pump takes a chunk`() = runTest {
        val queue = PcmChunkQueue(capacity = 1)
        assertTrue(queue.offer(floatArrayOf(1f)))
        val second = async { queue.offer(floatArrayOf(2f)) }
        runCurrent()
        assertFalse(second.isCompleted)
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(1f)))
        advanceUntilIdle()
        assertTrue(second.await())
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(2f)))
    }

    @Test
    fun `finish racing a suspended offer makes the offer return false and drops its chunk`() = runTest {
        val queue = PcmChunkQueue(capacity = 1)
        assertTrue(queue.offer(floatArrayOf(1f)))
        val second = async { queue.offer(floatArrayOf(2f)) }
        runCurrent()
        queue.finish()
        advanceUntilIdle()
        assertFalse(second.await())
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(1f)))
        assertEquals(0, queue.chunks.poll()?.size)
        assertNull(queue.chunks.poll())
    }

    @Test
    fun `read side mutators all throw UnsupportedOperationException`() = runTest {
        val queue = PcmChunkQueue(capacity = 2)
        val chunks = queue.chunks
        assertThrowsUnsupported { chunks.offer(floatArrayOf(1f)) }
        assertThrowsUnsupported { chunks.add(floatArrayOf(1f)) }
        assertThrowsUnsupported { chunks.put(floatArrayOf(1f)) }
        assertThrowsUnsupported { chunks.clear() }
        assertThrowsUnsupported { chunks.remove(floatArrayOf(1f)) }
        assertThrowsUnsupported { chunks.drainTo(mutableListOf()) }
        assertThrowsUnsupported { chunks.drainTo(mutableListOf(), 1) }
        assertNull("no mutator enqueued anything", chunks.poll())
    }

    @Test
    fun `produce runs onChunk before queueing and finishes after the block returns`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        val seen = mutableListOf<Int>()
        queue.produce(onChunk = { chunk -> seen += chunk.messageId }) { sink ->
            sink.onChunk(SpeechChunk(messageId = 3, chunkIndex = 0, samples = floatArrayOf(1f), sampleRate = 24_000))
            sink.onChunk(SpeechChunk(messageId = 3, chunkIndex = 1, samples = floatArrayOf(2f), sampleRate = 24_000))
        }
        assertEquals(listOf(3, 3), seen)
        assertTrue(queue.isEnded)
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(1f)))
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(2f)))
        assertEquals(0, queue.chunks.poll()?.size)
    }

    @Test
    fun `produce finishes on a backend error so buffered chunks still play`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        try {
            queue.produce { sink ->
                sink.onChunk(SpeechChunk(0, 0, floatArrayOf(9f), 24_000))
                throw IOException("backend broke")
            }
            fail("produce must rethrow the backend error")
        } catch (expected: IOException) {
            assertEquals("backend broke", expected.message)
        }
        assertTrue(queue.chunks.poll().contentEquals(floatArrayOf(9f)))
        assertEquals(0, queue.chunks.poll()?.size)
    }

    @Test
    fun `produce cancels and drops buffered chunks when the producer coroutine is cancelled`() = runTest {
        val queue = PcmChunkQueue(capacity = 4)
        val emitted = CompletableDeferred<Unit>()
        val job = async {
            queue.produce { sink ->
                sink.onChunk(SpeechChunk(0, 0, floatArrayOf(5f), 24_000))
                emitted.complete(Unit)
                awaitCancellation()
            }
        }
        emitted.await()
        job.cancel()
        runCurrent()
        assertTrue(queue.isEnded)
        assertEquals("buffered chunk dropped, only the end marker remains", 0, queue.chunks.poll()?.size)
        assertNull(queue.chunks.poll())
    }

    @Test
    fun `zero capacity is rejected`() {
        try {
            PcmChunkQueue(capacity = 0)
            fail("capacity 0 must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("capacity"))
        }
    }

    private fun assertThrowsUnsupported(block: () -> Unit) {
        try {
            block()
            fail("read-only mutator must throw")
        } catch (expected: UnsupportedOperationException) {
            assertTrue(expected.message.orEmpty().contains("read side only"))
        }
    }
}
