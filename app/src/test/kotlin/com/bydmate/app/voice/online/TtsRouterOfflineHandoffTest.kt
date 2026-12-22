package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/** Whole-reply hand-off to the local queue: every remaining message arrives whole and in
 *  order with its boundaries, including messages still arriving after the fallback began. */
class TtsRouterOfflineHandoffTest {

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

    private fun awaitPlayed(queue: TtsEngine.SpeechQueue) {
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    @Test
    fun `a failed online reply hands every message to offline in order with boundaries`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("provider down") }
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        listOf("Handed message one.", "Handed message two.", "Handed message three.").forEach { text ->
            queue.enqueue(text)
            queue.endMessage()
        }
        queue.finish()
        awaitPlayed(queue)
        val local = delegate.createdQueues.single()
        assertEquals(
            listOf("Handed message one.", "Handed message two.", "Handed message three."),
            local.enqueued.toList(),
        )
        assertEquals("one endMessage boundary between handed messages", 2, local.boundaries.get())
        assertTrue(local.finished)
        assertEquals(1, failures.size)
    }

    @Test
    fun `a streaming failure before audio hands the whole reply local without streaming the rest`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { _, _ -> throw IOException("stream never starts") }
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("First streamed message fails.")
        queue.endMessage()
        queue.enqueue("Second streamed message goes local.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        assertEquals(
            "only the failed message was streamed (attempt plus retry)",
            listOf("First streamed message fails.", "First streamed message fails."),
            backend.streamRequests.map { it.text },
        )
        assertEquals(
            listOf("First streamed message fails.", "Second streamed message goes local."),
            delegate.createdQueues.single().enqueued.toList(),
        )
    }

    @Test
    fun `messages arriving after the fallback started are still forwarded whole`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("provider down mid-reply") }
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("First message starts the fallback.")
        queue.endMessage()
        awaitTrue { delegate.createdQueues.firstOrNull()?.enqueued?.isNotEmpty() == true }
        queue.enqueue("Late message forwarded too.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        val local = delegate.createdQueues.single()
        assertEquals(
            listOf("First message starts the fallback.", "Late message forwarded too."),
            local.enqueued.toList(),
        )
        assertEquals(1, local.boundaries.get())
        assertTrue(local.finished)
    }
}
