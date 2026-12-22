package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch

/** Message boundaries online: strict playback order, one rendered 300 ms silence between
 *  messages (never before the first or after the last), next-message prefetch while the
 *  current one plays, and blank messages still consuming their message id. */
@Suppress("TooManyFunctions") // one test per boundary behavior of the queue
class TtsRouterMessageBoundaryTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
    ): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            scope = scope,
            onOnlineFailure = { failures += it },
        )
    }

    /** Backend that answers each message with one chunk carrying its message id as the sample. */
    private fun idBackend(): FakeOnlineTtsBackend {
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(
                SpeechChunk(request.messageId, 0, floatArrayOf((request.messageId + 1).toFloat()), 24_000),
            )
        }
        return backend
    }

    private fun awaitPlayed(queue: TtsEngine.SpeechQueue) {
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    @Test
    fun `two messages play in order with a rendered silence between them`() {
        val delegate = RecordingTtsEngine()
        val backend = idBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("First complete message.")
        queue.endMessage()
        queue.enqueue("Second complete message.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        assertEquals(3, delegate.streamCalls.size)
        assertEquals(listOf(1f), delegate.streamCalls[0].first)
        val pause = delegate.streamCalls[1].first
        assertEquals("300ms of silence at 24kHz", 7_200, pause.size)
        assertTrue(pause.all { it == 0f })
        assertEquals(listOf(2f), delegate.streamCalls[2].first)
        assertEquals(listOf(0, 1), backend.streamRequests.map { it.messageId })
        assertEquals("one bind for the whole multi-message queue", 1, backend.bindGenders.size)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a single message inserts no pause`() {
        val delegate = RecordingTtsEngine()
        val backend = idBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("Only message here.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        assertEquals(1, delegate.streamCalls.size)
    }

    @Test
    fun `the next message prefetches while the previous message still plays`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = idBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("Message one is playing now.")
        queue.endMessage()
        queue.enqueue("Message two prefetches already.")
        queue.endMessage()
        queue.finish()
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        awaitTrue { backend.streamRequests.size == 2 }
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        assertEquals(listOf(1f), delegate.streamCalls.first().first)
        assertTrue(delegate.streamCalls.any { it.first == listOf(2f) })
    }

    @Test
    fun `stop cancels the queue and rejects further enqueue`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = idBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("Message interrupted by stop.")
        queue.endMessage()
        queue.enqueue("Never reached message.")
        queue.endMessage()
        queue.finish()
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        router.stop()
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        assertFalse(queue.enqueue("Too late."))
        assertTrue(delegate.stopCalls.get() >= 1)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a failed pause silences the remainder instead of speaking over a dead route`() {
        val delegate = RecordingTtsEngine()
        delegate.twoArgStreamResult = false
        val backend = idBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("First message plays fully here.")
        queue.endMessage()
        queue.enqueue("Second message never plays.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        assertEquals("first message plus the failed pause only", 2, delegate.streamCalls.size)
        assertEquals(listOf(1f), delegate.streamCalls[0].first)
        assertTrue(failures.isEmpty())
        assertTrue(delegate.createdQueues.isEmpty())
    }

    @Test
    fun `a blank message still consumes its message id`() {
        val delegate = RecordingTtsEngine()
        val backend = idBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("Message zero text.")
        queue.endMessage()
        assertFalse(queue.enqueue("   "))
        queue.endMessage()
        queue.enqueue("Message after the blank one.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        assertEquals(listOf(0, 2), backend.streamRequests.map { it.messageId })
        assertFalse("enqueue after finish is rejected", queue.enqueue("Late text."))
    }
}
