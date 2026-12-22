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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Message-level events through the router: online start/end per message with the pause
 *  between them, one drained at the end, mapped ids across a local hand-off, a partial
 *  abort that still closes its message, throwing listeners, and silence after stop. */
@Suppress("TooManyFunctions") // one test per event-delivery scenario
class TtsMessageEventsRouterTest {

    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private class RecordingListener(
        private val throwOnEveryEvent: Boolean = false,
    ) : TtsEngine.SpeechQueue.MessageListener {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun onMessageAudioStart(id: Int) {
            events += "start$id"
            if (throwOnEveryEvent) throw IOException("listener broke")
        }

        override fun onMessageAudioEnd(id: Int) {
            events += "end$id"
            if (throwOnEveryEvent) throw IOException("listener broke")
        }

        override fun onDrained() {
            events += "drained"
            if (throwOnEveryEvent) throw IOException("listener broke")
        }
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
        )
    }

    private fun streamingBackend(): FakeOnlineTtsBackend {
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

    private fun queueOf(router: TtsRouter, listener: RecordingListener, vararg messages: String): TtsEngine.SpeechQueue {
        val queue = router.startQueue()!!
        queue.setMessageListener(listener)
        messages.forEach { text ->
            queue.enqueue(text)
            queue.endMessage()
        }
        queue.finish()
        return queue
    }

    @Test
    fun `online two messages emit start and end per message with one drained`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate, streamingBackend())
        val listener = RecordingListener()
        awaitPlayed(queueOf(router, listener, "First evented message.", "Second evented message."))
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            listener.events.toList(),
        )
    }

    @Test
    fun `online single message emits start end drained and no pause`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate, streamingBackend())
        val listener = RecordingListener()
        awaitPlayed(queueOf(router, listener, "Only evented message."))
        assertEquals(listOf("start0", "end0", "drained"), listener.events.toList())
        assertEquals(1, delegate.streamCalls.size)
    }

    @Test
    fun `a throwing listener never breaks playback and later events still arrive`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate, streamingBackend())
        val listener = RecordingListener(throwOnEveryEvent = true)
        awaitPlayed(queueOf(router, listener, "First message survives.", "Second message survives."))
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            listener.events.toList(),
        )
        assertTrue(delegate.streamCalls.any { it.first == listOf(2f) })
    }

    @Test
    fun `online stop emits no further message events`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val router = router(delegate, streamingBackend())
        val listener = RecordingListener()
        val queue = queueOf(router, listener, "Interrupted evented message.", "Unreached message.")
        awaitTrue { listener.events.isNotEmpty() }
        router.stop()
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        assertEquals("only the pre-stop start was delivered", listOf("start0"), listener.events.toList())
    }

    @Test
    fun `local fallback keeps the online message ids in order`() {
        val delegate = RecordingTtsEngine()
        delegate.queueFiresEventsOnFinish = true
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("go local") }
        val router = router(delegate, backend)
        val listener = RecordingListener()
        val speechStarts = Collections.synchronizedList(mutableListOf<Unit>())
        val queue = router.startQueue()!!
        queue.setMessageListener(listener)
        queue.setSpeechStartListener { speechStarts += Unit }
        queue.enqueue("First handed off message.")
        queue.endMessage()
        queue.enqueue("Second handed off message.")
        queue.endMessage()
        queue.finish()
        awaitPlayed(queue)
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            listener.events.toList(),
        )
        assertEquals("the local speech-start forwarder fired once", 1, speechStarts.size)
    }

    @Test
    fun `fallback remaps offline id zero to online message one when message zero played online`() {
        val delegate = RecordingTtsEngine()
        delegate.queueFiresEventsOnFinish = true
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (text.startsWith("Second")) throw IOException("second goes local")
            TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val router = router(delegate, backend)
        val listener = RecordingListener()
        awaitPlayed(queueOf(router, listener, "First plays online here.", "Second goes local now."))
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            listener.events.toList(),
        )
    }

    @Test
    fun `a partial abort closes its message and the next message still events independently`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        delegate.gateWaitsForQueueEnd = true
        val backend = FakeOnlineTtsBackend()
        val producerGate = CountDownLatch(1)
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            if (request.messageId == 0) {
                producerGate.await(10, TimeUnit.SECONDS)
                throw IOException("cut after first chunk")
            }
            sink.onChunk(SpeechChunk(request.messageId, 1, floatArrayOf(2f), 24_000))
        }
        val router = router(delegate, backend)
        val listener = RecordingListener()
        val queue = queueOf(router, listener, "Cut message text here.", "Following message text.")
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        producerGate.countDown()
        awaitPlayed(queue)
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            listener.events.toList(),
        )
    }
}
