package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * U4: online [TtsRouter.OnlineSpeechQueue] message boundaries.
 * Adversary angles: endMessage ordered through the pending channel, 300 ms rendered silence
 * before the next message, prefetch with prosody reset at the boundary, stop/supersede clean.
 */
class TtsRouterMessageBoundaryTest {

    private class FakeTtsEngine(private val ready: Boolean = true) : TtsEngine {
        val playPcmCalls: MutableList<Pair<FloatArray, Int>> = Collections.synchronizedList(mutableListOf())
        val playStreamCalls: MutableList<Pair<List<Float>, Int>> = Collections.synchronizedList(mutableListOf())
        /** Playback-path order: "pcm" for unary clause playback, "stream" for streamed playback. */
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var stopCalls = 0
        /** When true, streaming playback (including the inter-message silence) is
         *  refused like a dead audio route, while unary playback still succeeds. */
        @Volatile var refuseStream = false
        override fun isReady() = ready
        override fun speak(text: String): Boolean = true
        override fun stop() { stopCalls++ }
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
            events += "pcm"
            playPcmCalls += samples to sampleRate
            return true
        }
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
            events += "stream"
            val got = mutableListOf<Float>()
            var chunk = chunks.poll(5, TimeUnit.SECONDS)
            while (chunk != null && chunk.isNotEmpty()) {
                got += chunk.toList()
                chunk = chunks.poll(5, TimeUnit.SECONDS)
            }
            playStreamCalls += got to sampleRate
            return got.isNotEmpty() && !refuseStream
        }
        override fun startQueue(): TtsEngine.SpeechQueue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String) = true
            override fun finish() = Unit
        }
    }

    private class FakeBackend : OnlineTtsBackend {
        override val id = "gemini"
        // Text-derived samples so a test can tell which message a PCM block belongs to:
        // [0] is the first char's code, [1] the clause length.
        override suspend fun synthesize(text: String, gender: TtsGender) =
            TtsPcm(floatArrayOf(text.first().code.toFloat(), text.length.toFloat()), 16_000)
        override suspend fun configured() = true
    }

    private class ScriptBackend(
        val previousTexts: MutableList<String?> = Collections.synchronizedList(mutableListOf()),
    ) : OnlineTtsBackend {
        override val id = "gemini"
        val calls = AtomicInteger(0)
        override suspend fun synthesize(text: String, gender: TtsGender) = TtsPcm(floatArrayOf(0.1f), 16_000)
        override suspend fun configured() = true
        override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            previousTexts += request.previousText
            calls.incrementAndGet()
            sink.onChunk(SpeechChunk(request.clauseId, 0, floatArrayOf(1f, 2f), 24_000))
        }
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
        assertTrue("condition not met", condition())
    }

    @Test fun `inter-message pause constant is 300ms`() {
        assertEquals(300L, TtsEngine.INTER_MESSAGE_PAUSE_MS)
    }

    @Test fun `two messages play in order with a rendered 300ms silence between them`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(FakeBackend()), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        // Two single-clause messages (each 20-40 chars so the segmenter emits exactly one).
        assertTrue(queue.enqueue("First message plays now. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message plays next. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        assertEquals(2, delegate.playPcmCalls.size)
        // The pause is rendered silence through the streaming path (one stream call).
        assertEquals(1, delegate.playStreamCalls.size)
        val (silence, rate) = delegate.playStreamCalls.single()
        val expectedFrames = (rate.toLong() * TtsEngine.INTER_MESSAGE_PAUSE_MS / 1000L).toInt()
        assertEquals(expectedFrames, silence.size)
        assertTrue(silence.all { it == 0f })
        // Playback order: message 0, then the rendered pause, then message 1.
        assertEquals(listOf("pcm", "stream", "pcm"), delegate.events)
        // The PCM on each side of the pause belongs to its own message.
        assertEquals("First message plays now.".length.toFloat(), delegate.playPcmCalls[0].first[1])
        assertEquals('F'.code.toFloat(), delegate.playPcmCalls[0].first[0])
        assertEquals("Second message plays next.".length.toFloat(), delegate.playPcmCalls[1].first[1])
        assertEquals('S'.code.toFloat(), delegate.playPcmCalls[1].first[0])
    }

    @Test fun `single message inserts no pause`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(FakeBackend()), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        assertTrue(queue.enqueue("Only message plays now. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(delegate.playStreamCalls.isEmpty())
    }

    @Test fun `prosody previousText resets at the message boundary`() {
        val delegate = FakeTtsEngine()
        val backend = ScriptBackend()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        // Two messages, each two clauses: within-message clauses carry previousText,
        // the first clause after the boundary starts fresh (null).
        assertTrue(queue.enqueue("Eerste zin voor de test die lang is. Tweede zin voor de test die lang is. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Derde zin voor de test die lang is. Vierde zin voor de test die lang is. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { backend.calls.get() >= 4 }
        // First clause overall has no predecessor; every later first-of-message clause is null too.
        assertEquals(null, backend.previousTexts.first())
        // At least one null after the first proves the boundary reset (message 1 first clause).
        assertTrue(backend.previousTexts.drop(1).any { it == null })
        // Within-message continuity still holds for at least one clause.
        assertTrue(backend.previousTexts.any { it != null })
    }

    /**
     * Streaming backend that withholds message 0's second clause until message 1's first
     * clause starts synthesizing. The reply can only finish when the router prefetches
     * across the boundary while the previous message is still playing.
     */
    private class OverlapBackend : OnlineTtsBackend {
        override val id = "gemini"
        val startedIds: MutableList<Int> = Collections.synchronizedList(mutableListOf())
        val previousById: MutableMap<Int, String?> = Collections.synchronizedMap(mutableMapOf())
        private val nextMessageStarted = CountDownLatch(1)
        override suspend fun synthesize(text: String, gender: TtsGender) =
            TtsPcm(floatArrayOf(text.first().code.toFloat(), text.length.toFloat()), 16_000)
        override suspend fun configured() = true
        override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            startedIds += request.clauseId
            previousById[request.clauseId] = request.previousText
            if (request.clauseId == 2) nextMessageStarted.countDown()
            if (request.clauseId == 1 &&
                !nextMessageStarted.await(10, TimeUnit.SECONDS)
            ) {
                throw IOException("message 1 synth never started while message 0 played")
            }
            sink.onChunk(SpeechChunk(request.clauseId, 0, floatArrayOf(1f, 2f), 24_000))
        }
    }

    @Test fun `next message prefetches while the previous message still plays`() {
        val delegate = FakeTtsEngine()
        val backend = OverlapBackend()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        // Message 0 is two clauses (27 + 24 chars); message 1 is one clause (23 chars).
        assertTrue(queue.enqueue("Eerste deel is lang genoeg. Tweede deel is ook lang. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Derde deel is ook lang. "))
        queue.finish()
        // Clause 1's chunks were withheld until clause 2's synth started: completing here
        // proves the next message generated while the previous one still played.
        runBlocking { withTimeout(15_000) { queue.awaitPlayed() } }
        assertTrue("clause 2 synth started: ${backend.startedIds}", backend.startedIds.contains(2))
        // Prosody still resets at the boundary even on the overlapped path.
        assertEquals(null, backend.previousById[2])
        // The 300 ms pause was rendered between the messages on the same path.
        val expectedFrames = 24_000L * TtsEngine.INTER_MESSAGE_PAUSE_MS / 1000L
        assertTrue(
            delegate.playStreamCalls.any { (samples, _) ->
                samples.size == expectedFrames.toInt() && samples.all { it == 0f }
            },
        )
    }

    @Test fun `stop cancels the queue and rejects further enqueue`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(FakeBackend()),
            selectedSource = { "gemini" },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        val queue = router.startQueue()!!
        assertTrue(queue.enqueue("First message plays now. "))
        router.stop()
        assertFalse(queue.enqueue("The second test sentence never plays. "))
        assertEquals(1, delegate.stopCalls)
    }

    @Test fun `failed pause silences the remainder instead of speaking over a dead route`() {
        // Dead route: the silence pause is refused while unary clause playback still succeeds.
        val delegate = FakeTtsEngine().also { it.refuseStream = true }
        val router = TtsRouter(delegate = delegate, backends = listOf(FakeBackend()), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        assertTrue(queue.enqueue("First message plays now. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message plays next. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        // First message played, the pause was refused, the second message never reached playback.
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(1, delegate.playStreamCalls.size)
    }
}
