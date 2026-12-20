package com.bydmate.app.voice.online

import com.bydmate.app.voice.StreamProgress
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Settings preview routing ([TtsRouter.speakPreview]), [TtsRouter.prewarmNetwork] by source id and
 * the first-chunk deadline split between whole-clause and streaming backends. All on virtual time.
 */
@kotlinx.coroutines.ExperimentalCoroutinesApi
class TtsRouterPreviewTest {

    private val scheduler = TestCoroutineScheduler()
    private val errors: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val drainJobs: MutableList<Job> = Collections.synchronizedList(mutableListOf())
    private val scope = CoroutineScope(
        SupervisorJob() + StandardTestDispatcher(scheduler) + CoroutineExceptionHandler { _, t -> errors += t },
    )
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After fun tearDown() {
        scope.cancel()
        assertTrue("router coroutines failed: $errors", errors.isEmpty())
    }

    private inner class FakeEngine : TtsEngine {
        val spoken: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val streamed: MutableList<List<Float>> = Collections.synchronizedList(mutableListOf())
        val playPcmCalls: MutableList<FloatArray> = Collections.synchronizedList(mutableListOf())
        val offlineEnqueued: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile private var released = false
        override fun isReady() = true
        override fun speak(text: String): Boolean { spoken += text; return true }
        override fun stop() { released = true }
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean { playPcmCalls += samples; return true }
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean =
            throw AssertionError("streaming must carry a progress observer")
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int, progress: StreamProgress?): Boolean {
            drainJobs += scope.launch {
                val got = mutableListOf<Float>()
                var done = released
                while (!done) {
                    val chunk = chunks.poll()
                    if (chunk != null) {
                        if (chunk.isEmpty()) done = true else got += chunk.toList()
                    } else {
                        delay(1)
                    }
                    done = done || released
                }
                streamed += got
                progress?.onPlaybackSettled(got.size.toLong())
            }
            return true
        }
        override fun startQueue(): TtsEngine.SpeechQueue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String): Boolean { offlineEnqueued += text; return true }
            override fun finish() = Unit
            override suspend fun awaitPlayed() = Unit
        }
    }

    private class Backend(
        val capabilities: StreamCapabilities?,
        val streamDelayMs: Long = 0,
        val gate: CompletableDeferred<Unit>? = null,
        val failWith: Throwable? = null,
    ) : OnlineTtsBackend {
        override val id = "gemini"
        val streamCalls = AtomicInteger(0)
        val delivered = AtomicInteger(0)
        val unaryCalls = AtomicInteger(0)
        val prewarms = AtomicInteger(0)
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            unaryCalls.incrementAndGet()
            return TtsPcm(floatArrayOf(0.1f, 0.2f), 16_000)
        }
        override suspend fun configured() = true
        override suspend fun prewarm() { prewarms.incrementAndGet() }
        override suspend fun streamCapabilities(): StreamCapabilities? = capabilities
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            streamCalls.incrementAndGet()
            failWith?.let { throw it }
            gate?.await()
            if (streamDelayMs > 0) delay(streamDelayMs)
            sink.onChunk(SpeechChunk(request.clauseId, 0, FloatArray(240) { 0.5f }, 24_000))
            delivered.incrementAndGet()
        }
    }

    private fun router(delegate: TtsEngine, backend: OnlineTtsBackend, source: String = backend.id) = TtsRouter(
        delegate = delegate,
        backends = listOf(backend),
        selectedSource = { source },
        scope = scope,
        onOnlineFailure = { failures += it },
    )

    private fun advanceUntil(what: String, budgetMs: Long = 60_000, condition: () -> Boolean) {
        var advanced = 0L
        while (true) {
            scheduler.runCurrent()
            if (condition()) return
            if (advanced >= budgetMs) fail("timed out after ${budgetMs}ms (virtual) waiting for $what")
            scheduler.advanceTimeBy(50)
            advanced += 50
        }
    }

    private fun settled() = drainJobs.isNotEmpty() && drainJobs.all { it.isCompleted }

    @Test
    fun `preview on a streaming backend uses the streamed clause path, not unary synthesis`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false))
        assertTrue(router(delegate, backend).speakPreview("Hello there."))
        advanceUntil("streamed audio") { settled() }
        assertEquals(1, backend.streamCalls.get())
        assertEquals(0, backend.unaryCalls.get())
        assertEquals(1, delegate.streamed.size)
        assertEquals(240, delegate.streamed[0].size)
    }

    @Test
    fun `preview on a backend without streaming keeps the unary path`() {
        val delegate = FakeEngine()
        val backend = Backend(capabilities = null)
        assertTrue(router(delegate, backend).speakPreview("Hello there."))
        advanceUntil("unary audio") { delegate.playPcmCalls.isNotEmpty() }
        assertEquals(1, backend.unaryCalls.get())
        assertEquals(0, backend.streamCalls.get())
        assertTrue(delegate.streamed.isEmpty())
    }

    @Test
    fun `preview with no online source is spoken by the delegate`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false))
        assertTrue(router(delegate, backend, source = "offline").speakPreview("Hello there."))
        scheduler.runCurrent()
        assertEquals(listOf("Hello there."), delegate.spoken)
        assertEquals(0, backend.streamCalls.get())
    }

    @Test
    fun `a blank preview is refused without touching any backend`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false))
        assertFalse(router(delegate, backend).speakPreview("   "))
        scheduler.runCurrent()
        assertEquals(0, backend.streamCalls.get() + backend.unaryCalls.get())
        assertTrue(delegate.spoken.isEmpty())
    }

    @Test
    fun `stop cancels a streamed preview still synthesizing`() {
        val delegate = FakeEngine()
        val gate = CompletableDeferred<Unit>()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false), gate = gate)
        val router = router(delegate, backend)
        router.speakPreview("Hello there.")
        scheduler.runCurrent()
        router.stop()
        gate.complete(Unit)
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()
        assertTrue("stopped preview must not play", delegate.streamed.all { it.isEmpty() })
        assertTrue(delegate.playPcmCalls.isEmpty())
    }

    @Test
    fun `stop between clauses of a preview plays nothing more`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false), streamDelayMs = 1_000)
        val router = router(delegate, backend)
        router.speakPreview("The first clause is here. The second clause follows it. The third clause ends it.")
        scheduler.advanceTimeBy(1_100)
        scheduler.runCurrent()
        val callsAtStop = backend.streamCalls.get()
        val deliveredAtStop = backend.delivered.get()
        router.stop()
        scheduler.advanceTimeBy(30_000)
        scheduler.runCurrent()
        assertEquals("no clause requested after stop", callsAtStop, backend.streamCalls.get())
        assertEquals("no audio delivered after stop", deliveredAtStop, backend.delivered.get())
        assertTrue("nothing beyond what was delivered at stop plays", delegate.streamed.sumOf { it.size } <= deliveredAtStop * 240)
        assertTrue(failures.isEmpty())
    }

@Test
    fun `a second preview cancels the first`() {
        val delegate = FakeEngine()
        val gate = CompletableDeferred<Unit>()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false), gate = gate)
        val router = router(delegate, backend)
        router.speakPreview("First preview.")
        scheduler.runCurrent()
        router.speakPreview("Second preview.")
        scheduler.runCurrent()
        gate.complete(Unit)
        advanceUntil("second preview played") { delegate.streamed.isNotEmpty() }
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()
        assertEquals("only the newer preview plays", 1, delegate.streamed.count { it.isNotEmpty() })
    }

    @Test
    fun `a Google setup failure is not retried and reaches the failure hook once`() {
        val delegate = FakeEngine()
        val backend = Backend(
            StreamCapabilities(24_000, wordAlignment = false, wholeClausePerChunk = true),
            failWith = GoogleSetupException(GoogleSetupReason.ACCESS_TOKEN_TYPE_UNSUPPORTED, 401),
        )
        val queue = router(delegate, backend).startQueue()!!
        queue.enqueue("Hello there.")
        queue.finish()
        val done = scope.async { queue.awaitPlayed() }
        advanceUntil("failure") { done.isCompleted && failures.isNotEmpty() }
        scheduler.advanceTimeBy(60_000)
        scheduler.runCurrent()
        assertEquals("exactly one request, no retry", 1, backend.streamCalls.get())
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureKind.GOOGLE_KEY_TYPE_UNSUPPORTED, failures[0].kind())
    }

    @Test
    fun `prewarmNetwork by id prewarms that backend and ignores offline and unknown ids`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false))
        // Selected source is offline: the id argument, not the selection, decides.
        val router = router(delegate, backend, source = "offline")
        router.prewarmNetwork("gemini")
        scheduler.runCurrent()
        assertEquals(1, backend.prewarms.get())
        router.prewarmNetwork("offline")
        router.prewarmNetwork("nonexistent")
        scheduler.runCurrent()
        assertEquals(1, backend.prewarms.get())
    }

    // Chirp-like: one whole-clause REST call per chunk, answering after the 3.5 s streaming
    // deadline but inside the whole-clause budget.
    @Test
    fun `a whole-clause backend answering after 5 s still plays`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false, wholeClausePerChunk = true), streamDelayMs = 5_000)
        val queue = router(delegate, backend).startQueue()!!
        queue.enqueue("Hello there.")
        queue.finish()
        val done = scope.async { queue.awaitPlayed() }
        advanceUntil("whole clause played") { done.isCompleted && settled() }
        assertEquals(1, backend.streamCalls.get())
        assertTrue("no failure reported: $failures", failures.isEmpty())
        assertEquals(1, delegate.streamed.size)
        assertEquals(240, delegate.streamed[0].size)
        assertTrue(delegate.offlineEnqueued.isEmpty())
    }

    @Test
    fun `a whole-clause backend is still cut at the 10 s whole-clause deadline`() {
        val delegate = FakeEngine()
        val backend = Backend(
            StreamCapabilities(24_000, wordAlignment = false, wholeClausePerChunk = true),
            streamDelayMs = TtsTimeouts.WHOLE_CLAUSE_FIRST_CHUNK_MS + 1_000,
        )
        val queue = router(delegate, backend).startQueue()!!
        queue.enqueue("Hello there.")
        queue.finish()
        val done = scope.async { queue.awaitPlayed() }
        advanceUntil("failure after deadline") { done.isCompleted && failures.isNotEmpty() }
        assertTrue(delegate.streamed.all { it.isEmpty() })
    }

    @Test
    fun `a streaming backend that is not whole-clause is still cut at 3_5 s`() {
        val delegate = FakeEngine()
        val backend = Backend(StreamCapabilities(24_000, wordAlignment = false), streamDelayMs = 5_000)
        val queue = router(delegate, backend).startQueue()!!
        queue.enqueue("Hello there.")
        queue.finish()
        val done = scope.async { queue.awaitPlayed() }
        advanceUntil("failure after deadline") { done.isCompleted && failures.isNotEmpty() }
        assertTrue("slow stream must never play", delegate.streamed.all { it.isEmpty() })
        assertTrue("clause was retried after the cut", backend.streamCalls.get() >= 2)
    }
}
