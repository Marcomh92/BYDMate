package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/**
 * U4: offline handoff preserves message boundaries (extends TtsRouterOfflineFallbackTest).
 * Adversary angles: no dropped/duplicated clauses, offline endMessage between messages,
 * handoff order matches clause order.
 */
class TtsRouterOfflineHandoffTest {

    private class HandoffFakeEngine(private val ready: Boolean = true) : TtsEngine {
        val offlineEnqueued: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val offlineEndMessages = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var offlineFinished = false
        override fun isReady() = ready
        override fun speak(text: String): Boolean = true
        override fun stop() = Unit
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean = true
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
            var wrote = false
            var chunk = chunks.poll(5, TimeUnit.SECONDS)
            while (chunk != null && chunk.isNotEmpty()) {
                wrote = true
                chunk = chunks.poll(5, TimeUnit.SECONDS)
            }
            return wrote
        }
        override fun startQueue(): TtsEngine.SpeechQueue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String): Boolean { offlineEnqueued += text; return true }
            override fun endMessage() { offlineEndMessages.incrementAndGet() }
            override fun finish() { offlineFinished = true }
        }
    }

    private class AlwaysFailStream : OnlineTtsBackend {
        override val id = "gemini"
        val streamCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm = throw IOException("unary refused")
        override suspend fun configured() = true
        override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            streamCalls += request.text
            throw IOException("stream broke")
        }
    }

    @Test fun `failed online reply hands both messages to offline in order with one boundary`() {
        val delegate = HandoffFakeEngine()
        val backend = AlwaysFailStream()
        val failures = Collections.synchronizedList(mutableListOf<OnlineTtsFailure>())
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { "gemini" },
            onOnlineFailure = { failures += it },
        )
        val queue = router.startQueue()!!
        assertTrue(queue.enqueue("The first test message plays now and is long enough. "))
        queue.endMessage()
        assertTrue(queue.enqueue("The second test message plays next and is long enough. "))
        queue.finish()
        runBlocking { withTimeout(15_000) { queue.awaitPlayed() } }
        assertTrue(delegate.offlineFinished)
        assertEquals(1, failures.size)
        // No clause dropped or duplicated: the handed-off texts reconstruct both
        // messages exactly (single spaces), each clause handed off once.
        assertEquals(
            "The first test message plays now and is long enough. " +
                "The second test message plays next and is long enough.",
            delegate.offlineEnqueued.joinToString(" "),
        )
        assertEquals(delegate.offlineEnqueued.size, delegate.offlineEnqueued.toSet().size)
        // Exactly one boundary between the two messages.
        assertEquals(1, delegate.offlineEndMessages.get())
        // Order: everything from message 0 precedes message 1 (boundary sits between them).
        val firstIdx = delegate.offlineEnqueued.indexOfFirst { it.contains("first test message") }
        val secondIdx = delegate.offlineEnqueued.indexOfFirst { it.contains("second test message") }
        assertTrue(firstIdx >= 0 && secondIdx > firstIdx)
    }
}
