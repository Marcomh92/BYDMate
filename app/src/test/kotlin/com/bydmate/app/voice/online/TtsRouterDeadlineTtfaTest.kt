package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Per-attempt first-chunk deadlines (streaming, unary and whole-message-per-chunk binds,
 *  each retry arm gets a fresh deadline) and the reply TTFA statistics contract: one sample
 *  per online reply, none for previews, single speaks or cache hits. */
@Suppress("TooManyFunctions") // one test per deadline mode plus the TTFA sample rules
class TtsRouterDeadlineTtfaTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        synthTimeoutMs: Long = TtsTimeouts.UNARY_MS,
        latencyStats: TtsLatencyStats? = null,
    ): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            scope = scope,
            synthTimeoutMs = synthTimeoutMs,
            onOnlineFailure = { failures += it },
            latencyStats = latencyStats,
        )
    }

    private fun awaitPlayed(queue: TtsEngine.SpeechQueue) {
        runBlocking { withTimeout(15_000) { queue.awaitPlayed() } }
    }

    private fun queueOf(router: TtsRouter, vararg messages: String): TtsEngine.SpeechQueue {
        val queue = router.startQueue()!!
        messages.forEach { text ->
            queue.enqueue(text)
            queue.endMessage()
        }
        queue.finish()
        return queue
    }

    @Test
    fun `streaming first chunk deadline fires per attempt and the retry gets a fresh one`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            if (backend.streamRequests.size == 1) awaitCancellation()
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(6f), 24_000))
        }
        val router = router(delegate, backend, synthTimeoutMs = 600)
        awaitPlayed(queueOf(router, "The first attempt hangs before any audio is produced."))
        assertEquals(2, backend.streamCalls)
        assertEquals(listOf(6f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `unary synthesis deadline turns into a retryable unheard failure`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (backend.synthTexts.size == 1) delay(5_000)
            TtsPcm(floatArrayOf(0.25f), 24_000)
        }
        val router = router(delegate, backend, synthTimeoutMs = 600)
        awaitPlayed(queueOf(router, "Unary synthesis hangs past its bounded wait once."))
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `whole message per chunk bind keeps the unary deadline budget`() {
        val backend = FakeOnlineTtsBackend(
            capabilities = StreamCapabilities(24_000, wholeMessagePerChunk = true),
        )
        val deadline = runBlocking { backend.bind(TtsGender.MALE).firstChunkDeadlineMs }
        assertEquals(TtsTimeouts.UNARY_MS, deadline)
        val streamingDeadline = runBlocking {
            FakeOnlineTtsBackend().bind(TtsGender.MALE).firstChunkDeadlineMs
        }
        assertEquals(TtsTimeouts.FIRST_CHUNK_MS, streamingDeadline)
    }

    @Test
    fun `a bound speech custom first chunk deadline bounds the attempt with the default synth timeout`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.firstChunkDeadlineMsOverride = 600
        backend.streamBehavior = { request, sink ->
            if (backend.streamRequests.size == 1) awaitCancellation()
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(5f), 24_000))
        }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "The bound deadline cuts the hanging first attempt here."))
        assertEquals(2, backend.streamCalls)
        assertEquals(listOf(5f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `slow chunks after the first one are never cut by the first chunk deadline`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            delay(900)
            sink.onChunk(SpeechChunk(request.messageId, 1, floatArrayOf(2f), 24_000))
            delay(900)
            sink.onChunk(SpeechChunk(request.messageId, 2, floatArrayOf(3f), 24_000))
        }
        val router = router(delegate, backend, synthTimeoutMs = 600)
        awaitPlayed(queueOf(router, "A slow but healthy stream that takes its time to arrive."))
        assertEquals(1, backend.streamCalls)
        assertEquals(listOf(1f, 2f, 3f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a streamed reply records exactly one ttfa sample for its bound identity`() {
        val stats = TtsLatencyStats()
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend, latencyStats = stats)
        awaitPlayed(queueOf(router, "One streamed reply for the latency ring buffer."))
        assertEquals(1, stats.count("fake|gemini|voice|24000"))
    }

    @Test
    fun `a cache hit first chunk records no new ttfa sample`() {
        val stats = TtsLatencyStats()
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend, latencyStats = stats)
        awaitPlayed(queueOf(router, "Short cached reply."))
        awaitPlayed(queueOf(router, "Short cached reply."))
        assertEquals("second reply was a cache hit, no new stream", 1, backend.streamCalls)
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(1, stats.count("fake|gemini|voice|24000"))
    }

    @Test
    fun `preview and single speak record no ttfa samples`() {
        val stats = TtsLatencyStats()
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend, latencyStats = stats)
        assertTrue(router.speakPreview("Preview text for latency exclusion."))
        awaitTrue { delegate.streamCalls.isNotEmpty() }
        assertTrue(router.speak("Single spoken text for latency exclusion."))
        awaitTrue { delegate.streamCalls.size >= 2 }
        assertEquals(0, stats.count("fake|gemini|voice|24000"))
        assertTrue(stats.dumpLines().isEmpty())
    }

    @Test
    fun `the ttfa first chunk waits for the first active message delayed chunk`() {
        val stats = TtsLatencyStats()
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            if (request.messageId == 0) delay(500)
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
        }
        val router = router(delegate, backend, latencyStats = stats)
        awaitPlayed(
            queueOf(router, "First message arrives slowly from the provider.", "Second is instant."),
        )
        val sample = stats.samples("fake|gemini|voice|24000").single()
        assertTrue(
            "first chunk waited for the active message, was ${sample.firstChunkMs}ms",
            sample.firstChunkMs >= 250,
        )
    }
}
