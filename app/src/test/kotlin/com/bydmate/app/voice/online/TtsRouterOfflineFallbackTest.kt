package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/** When the online voice fails, the reply is spoken by the offline voice and the failure is
 *  reported once. */
class TtsRouterOfflineFallbackTest {

    private class FakeTtsEngine(private val ready: Boolean = true) : TtsEngine {
        val speakCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val playPcmCalls: MutableList<Pair<FloatArray, Int>> = Collections.synchronizedList(mutableListOf())
        val queueEnqueued: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var queueFinished = false
        @Volatile var stopCalls = 0
        @Volatile var playPcmResult = true
        /** False = the audio device refuses the stream (a playback failure, not a synthesis one). */
        @Volatile var streamPlayable = true
        @Volatile var offlineQueuePlayed = false

        override fun isReady() = ready
        override fun speak(text: String): Boolean {
            speakCalls += text
            return true
        }
        override fun stop() { stopCalls++ }
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
            playPcmCalls += samples to sampleRate
            return playPcmResult
        }
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
            // Like the real engine: "played" needs at least one frame written, so a stream that
            // ends before its first chunk reports false.
            var wrote = false
            var chunk = chunks.poll(5, TimeUnit.SECONDS)
            while (chunk != null && chunk.isNotEmpty()) {
                wrote = true
                chunk = chunks.poll(5, TimeUnit.SECONDS)
            }
            return wrote && streamPlayable
        }
        override fun startQueue(): TtsEngine.SpeechQueue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String): Boolean { queueEnqueued += text; return true }
            override fun finish() { queueFinished = true }
            override suspend fun awaitPlayed() {
                delay(150)
                offlineQueuePlayed = true
            }
        }
    }

    private class ThrowingBackend(
        override val id: String = "gemini",
        private val delayMs: Long = 0,
        val error: Exception = IOException("OpenRouter TTS HTTP 404: refused"),
    ) : OnlineTtsBackend {
        @Volatile var synthCalls = 0
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            synthCalls++
            if (delayMs > 0) delay(delayMs)
            throw error
        }
        override suspend fun configured() = true
    }

    private class OkBackend(override val id: String = "gemini") : OnlineTtsBackend {
        override suspend fun synthesize(text: String, gender: TtsGender) = TtsPcm(floatArrayOf(0.1f, 0.2f), 16_000)
        override suspend fun configured() = true
    }

    /** Succeeds for [okText] only. Keyed by text, not by call order: the router
     *  synthesizes ahead of playback, so the order requests reach the backend is not fixed. */
    private class FlakyBackend(private val okText: String) : OnlineTtsBackend {
        override val id = "gemini"
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            if (text != okText) throw IOException("synthesis failed")
            return TtsPcm(floatArrayOf(0.1f), 16_000)
        }
        override suspend fun configured() = true
    }

    /** Streams at 24 kHz; every synthesis path throws, after one chunk for texts in [chunkThenFail]. */
    private class FailingStreamBackend(private val chunkThenFail: Set<String> = emptySet()) : OnlineTtsBackend {
        override val id = "gemini"
        val streamCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm = throw IOException("whole refused")
        override suspend fun configured() = true
        override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            streamCalls += request.text
            if (request.text in chunkThenFail) sink.onChunk(SpeechChunk(request.clauseId, 0, floatArrayOf(1f), 24_000))
            throw IOException("stream broke")
        }
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
    }

    private fun awaitIdle(scope: CoroutineScope) = runBlocking {
        withTimeout(5_000) { scope.coroutineContext.job.children.toList().joinAll() }
    }

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    private fun router(
        delegate: TtsEngine,
        backend: OnlineTtsBackend,
        scope: CoroutineScope,
        synthTimeoutMs: Long = TtsTimeouts.UNARY_MS,
        precache: List<String> = emptyList(),
    ) = TtsRouter(
        delegate = delegate,
        backends = listOf(backend),
        selectedSource = { backend.id },
        precachePhrases = { precache },
        scope = scope,
        synthTimeoutMs = synthTimeoutMs,
        onOnlineFailure = { failures += it },
    )

    private fun playAll(queue: TtsEngine.SpeechQueue, vararg texts: String) {
        texts.forEach { queue.enqueue(it) }
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    // B
    @Test
    fun `speak with a failing online backend is spoken offline and the failure reported once`() {
        val backend = ThrowingBackend()
        val delegate = FakeTtsEngine()
        val scope = testScope()
        assertTrue(router(delegate, backend, scope).speak("text"))
        awaitIdle(scope)
        assertEquals(listOf("text"), delegate.speakCalls.toList())
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, failures.size)
        assertEquals("gemini", failures[0].backendId)
        assertSame(backend.error, failures[0].cause)
        assertTrue(failures[0].spokenOffline)
    }

    // C
    @Test
    fun `speak with a failing backend and an unready offline voice reports spokenOffline false`() {
        val delegate = FakeTtsEngine(ready = false)
        val scope = testScope()
        router(delegate, ThrowingBackend(), scope).speak("text")
        awaitIdle(scope)
        assertTrue(delegate.speakCalls.isEmpty())
        assertEquals(1, failures.size)
        assertFalse(failures[0].spokenOffline)
    }

    // D
    @Test
    fun `speak with a synthesis timeout is spoken offline and the failure reported once`() {
        val delegate = FakeTtsEngine()
        val scope = testScope()
        router(delegate, ThrowingBackend(delayMs = 60_000), scope, synthTimeoutMs = 100).speak("text")
        awaitIdle(scope)
        assertEquals(listOf("text"), delegate.speakCalls.toList())
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, failures.size)
        assertTrue(failures[0].spokenOffline)
    }

    // E
    @Test
    fun `a playback failure is not an online voice failure and stays silent`() {
        val delegate = FakeTtsEngine().apply { playPcmResult = false }
        val scope = testScope()
        router(delegate, OkBackend(), scope).speak("text")
        awaitIdle(scope)
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(delegate.speakCalls.isEmpty())
        assertTrue(failures.isEmpty())
    }

    // F
    @Test
    fun `queue with a backend failing every sentence speaks the whole reply offline, reports once`() {
        val backend = ThrowingBackend()
        val delegate = FakeTtsEngine()
        val r = router(delegate, backend, testScope())
        // Each clause is 20-40 chars so the segmenter emits it separately; a single enqueue
        // carries the whole reply, like a streamed agent answer.
        val reply = listOf(
            "The first test sentence fails now.",
            "The second test sentence fails too.",
            "The third test sentence fails again.",
            "The fourth test sentence still fails.",
            "The fifth test sentence keeps failing.",
            "The sixth test sentence ends the reply.",
        )
        playAll(r.startQueue()!!, reply.joinToString(" "))
        assertEquals(reply, delegate.queueEnqueued.toList())
        assertTrue(delegate.queueFinished)
        // awaitPlayed() of the reply returned only after the offline voice finished its share.
        assertTrue(delegate.offlineQueuePlayed)
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, failures.size)
        assertTrue(failures[0].spokenOffline)
        // The first clause is retried on the same provider before the local hand-off: one free
        // unheard retry plus two reconnects, then the exact remainder goes offline.
        assertEquals(4, backend.synthCalls)
    }

    // G
    @Test
    fun `queue failing after the first sentence speaks the rest offline`() {
        val first = "The first test sentence plays now."
        val rest = listOf(
            "The second test sentence falls back.",
            "The third test sentence ends the reply.",
        )
        val delegate = FakeTtsEngine()
        val r = router(delegate, FlakyBackend(first), testScope())
        playAll(r.startQueue()!!, (listOf(first) + rest).joinToString(" "))
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(rest, delegate.queueEnqueued.toList())
        assertTrue(delegate.queueFinished)
        assertEquals(1, failures.size)
    }

    // H
    @Test
    fun `queue failing with an unready offline voice stays silent and reports spokenOffline false`() {
        val delegate = FakeTtsEngine(ready = false)
        val r = router(delegate, ThrowingBackend(), testScope())
        playAll(r.startQueue()!!, "one", "two", "three")
        assertTrue(delegate.queueEnqueued.isEmpty())
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, failures.size)
        assertFalse(failures[0].spokenOffline)
    }

    // I
    @Test
    fun `a heard clause is retried twice on the provider, then repeated once locally`() {
        // One clause is the resume unit: after the reconnect budget the interrupted clause is
        // spoken again locally (at most one repeat), followed by the exact remainder.
        val first = "The first streamed sentence breaks here."
        val second = "The second streamed sentence fails next."
        val backend = FailingStreamBackend(chunkThenFail = setOf(first))
        val delegate = FakeTtsEngine()
        val r = router(delegate, backend, testScope())
        playAll(r.startQueue()!!, "$first $second")
        assertEquals(listOf(first, second), delegate.queueEnqueued.toList())
        assertEquals(3, backend.streamCalls.count { it == first })
        assertEquals(1, failures.size)
    }

    // J
    @Test
    fun `a stream ending before its first chunk is retried, then the whole reply goes offline`() {
        // No audio was delivered, so the failure is unheard: the free retry plus two
        // reconnects run on the same provider, then the exact remainder (current clause
        // included) switches to the offline queue with one online-voice failure.
        val reply = "The first test sentence plays now. " +
            "The second test sentence falls back. " +
            "The third test sentence ends the reply."
        val delegate = FakeTtsEngine()
        val backend = FailingStreamBackend()
        val r = router(delegate, backend, testScope())
        playAll(r.startQueue()!!, reply)
        assertEquals(
            listOf(
                "The first test sentence plays now.",
                "The second test sentence falls back.",
                "The third test sentence ends the reply.",
            ),
            delegate.queueEnqueued.toList(),
        )
        assertTrue(delegate.queueFinished)
        assertEquals(
            "free retry plus two reconnects on the same provider",
            4,
            backend.streamCalls.count { it == "The first test sentence plays now." },
        )
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, failures.size)
        assertTrue(failures[0].spokenOffline)
    }

    @Test
    fun `a stream that the audio device refuses is a playback failure even when synthesis then breaks`() {
        // Each clause is 20-40 chars so the segmenter emits it separately (shorter texts would
        // accumulate into one clause and never match chunkThenFail). The first clause delivers
        // one chunk (heard) before the stream breaks while the device refuses playback — that
        // is a playback failure, so the reply is silenced with no local queue and no
        // online-voice failure, not retried.
        val first = "The first refused sentence plays."
        val reply = "$first The second refused sentence waits. The third refused sentence ends."
        repeat(100) { round ->
            failures.clear()
            val delegate = FakeTtsEngine().apply { streamPlayable = false }
            val r = router(delegate, FailingStreamBackend(chunkThenFail = setOf(first)), testScope())
            playAll(r.startQueue()!!, reply)
            assertTrue("round $round", delegate.queueEnqueued.isEmpty())
            assertTrue("round $round", failures.isEmpty())
        }
    }

    @Test
    fun `a new reply cuts the offline speech of the reply it replaces`() {
        val delegate = FakeTtsEngine()
        val r = router(delegate, ThrowingBackend(), testScope())
        val first = r.startQueue()!!
        val sentence = "The first offline sentence falls back."
        // A terminator at the end of a feed waits for following text; the trailing space closes
        // the clause without finish(), like a sentence that arrived mid-reply.
        first.enqueue("$sentence ")
        awaitTrue { delegate.queueEnqueued.contains(sentence) }
        assertEquals(0, delegate.stopCalls)
        r.startQueue() // no stop() in between: e.g. an automation speaks while the agent answers
        assertEquals(1, delegate.stopCalls)
    }

    // K
    @Test
    fun `a failed background precache at warmUp neither notifies nor speaks`() {
        val delegate = FakeTtsEngine()
        val scope = testScope()
        router(delegate, ThrowingBackend(), scope, precache = listOf("Есть.", "Готово.")).warmUp()
        awaitIdle(scope)
        assertTrue(failures.isEmpty())
        assertTrue(delegate.speakCalls.isEmpty())
        assertTrue(delegate.queueEnqueued.isEmpty())
    }

    // L
    @Test
    fun `stop after the queue fell back to offline rejects further sentences`() {
        val delegate = FakeTtsEngine()
        val r = router(delegate, ThrowingBackend(), testScope())
        val queue = r.startQueue()!!
        val sentence = "The first offline sentence falls back."
        queue.enqueue("$sentence ")
        awaitTrue { delegate.queueEnqueued.contains(sentence) }
        assertEquals(listOf(sentence), delegate.queueEnqueued.toList())
        r.stop()
        assertFalse(queue.enqueue("The rejected sentence never plays. "))
        Thread.sleep(100)
        assertEquals(listOf(sentence), delegate.queueEnqueued.toList())
        assertTrue(delegate.stopCalls >= 1)
    }
}
