package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Suppress("LargeClass") // one router harness; audio-start callback scenarios sit beside the routing ones
class TtsRouterTest {

    /** Records every call so tests can assert on what the router delegated. */
    private class FakeTtsEngine(private val ready: Boolean = true) : TtsEngine {
        val speakCalls = mutableListOf<String>()
        val playPcmCalls: MutableList<Pair<FloatArray, Int>> = Collections.synchronizedList(mutableListOf())
        val playStreamCalls: MutableList<Pair<List<Float>, Int>> = Collections.synchronizedList(mutableListOf())
        val queueEnqueued = mutableListOf<String>()
        var queueFinished = false
        var stopCalls = 0
        var warmUpCalls = 0
        var playPcmResult = true
        /** When true, the 3-arg stream reports cumulative frames per chunk like the real engine. */
        @Volatile var reportStreamProgress = false
        /** When true, the fake offline queue fires its speech-start listener on enqueue. */
        @Volatile var fireQueueListenerOnEnqueue = false
        @Volatile var queueListenersInstalled = 0
        @Volatile var lastQueue: FakeQueue? = null
        /** Released once playPcmStream has taken its first chunk: the player is really playing. */
        val streamChunkTaken = CountDownLatch(1)
        /** When set, the first playPcmStream call parks on it after the first chunk (bounded),
         *  so a test can prove work happening while clause playback is still unfinished. */
        @Volatile var streamPlaybackGate: CountDownLatch? = null

        override fun isReady() = ready
        override fun speak(text: String): Boolean {
            speakCalls += text
            return true
        }
        override fun stop() { stopCalls++ }
        override fun warmUp() { warmUpCalls++ }
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
            playPcmCalls += samples to sampleRate
            return playPcmResult
        }
        // Takes chunks until the end marker (or a 5 s gap), like the engine's pump.
        // An empty stream reports false, like the real engine: played needs at least one
        // frame written (SherpaTtsEngine.StreamPumpResult.played).
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean =
            playPcmStream(chunks, sampleRate, null)

        override fun playPcmStream(
            chunks: BlockingQueue<FloatArray>,
            sampleRate: Int,
            progress: com.bydmate.app.voice.StreamProgress?,
        ): Boolean {
            val got = mutableListOf<Float>()
            var chunk = chunks.poll(5, TimeUnit.SECONDS)
            var gateWaited = false
            while (chunk != null && chunk.isNotEmpty()) {
                got += chunk.toList()
                streamChunkTaken.countDown()
                if (reportStreamProgress) progress?.onFramesWritten(got.size.toLong())
                if (!gateWaited) {
                    gateWaited = true
                    streamPlaybackGate?.await(10, TimeUnit.SECONDS)
                }
                chunk = chunks.poll(5, TimeUnit.SECONDS)
            }
            playStreamCalls += got to sampleRate
            progress?.onPlaybackSettled(0L)
            return got.isNotEmpty()
        }

        inner class FakeQueue : TtsEngine.SpeechQueue {
            @Volatile var listener: (() -> Unit)? = null
            override fun enqueue(text: String): Boolean {
                queueEnqueued += text
                if (fireQueueListenerOnEnqueue) listener?.invoke()
                return true
            }
            override fun finish() { queueFinished = true }
            override fun setSpeechStartListener(listener: (() -> Unit)?) {
                this.listener = listener
                queueListenersInstalled++
            }
        }

        override fun startQueue(): TtsEngine.SpeechQueue = FakeQueue().also { lastQueue = it }
    }

    private class FakeBackend(
        override val id: String = "gemini",
        private val delayMs: Long = 0,
        private val fail: Boolean = false,
        private val configuredValue: Boolean = true,
    ) : OnlineTtsBackend {
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            if (delayMs > 0) delay(delayMs)
            if (fail) throw RuntimeException("synthesis failed")
            return TtsPcm(floatArrayOf(0.1f, 0.2f), 16_000)
        }
        override suspend fun configured(): Boolean = configuredValue
    }

    /** Counts synth and prewarm calls; synthesis always succeeds. */
    private class CountingBackend(
        override val id: String = "minimax",
        private val identity: String? = null,
    ) : OnlineTtsBackend {
        val synthesized = java.util.Collections.synchronizedList(mutableListOf<Pair<String, TtsGender>>())
        @Volatile var prewarmCalls = 0
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            synthesized += text to gender
            return TtsPcm(floatArrayOf(0.1f, 0.2f), 24_000)
        }
        override suspend fun configured(): Boolean = true
        override suspend fun prewarm() { prewarmCalls++ }
        override suspend fun voiceIdentity(gender: TtsGender): String? = identity
    }

    /** Polls [condition] on a real clock -- the router dispatches online work onto a real
     *  background dispatcher (Dispatchers.IO by default), so tests wait for it the same way
     *  SherpaTtsEngineTest waits for its own worker thread, instead of a virtual-time TestScope
     *  (which would install a global uncaught-coroutine-exception collector that -- unrelated to
     *  this router -- also snags a pre-existing leaked exception from VoiceControllerTest's
     *  scheduleClear coroutine and fails whichever test happens to run next). */
    private fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
    }

    /** Joins everything the router launched on [scope] -- proof the work finished, so negative
     *  assertions after it cannot miss a late action. */
    private fun awaitIdle(scope: CoroutineScope) = runBlocking {
        withTimeout(5_000) { scope.coroutineContext.job.children.toList().joinAll() }
    }

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Virtual time for the tests that used to sleep past a backend delay or a timeout: runCurrent()
    // lets a launched job enter its delay, advanceUntilIdle() plays out everything still scheduled
    // (nothing in the router loops on a timer). Errors from those coroutines must stay empty.
    private val scheduler = TestCoroutineScheduler()
    private val virtualErrors: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val virtualScope = CoroutineScope(
        SupervisorJob() + StandardTestDispatcher(scheduler) + CoroutineExceptionHandler { _, t -> virtualErrors += t })

    @After
    fun tearDown() {
        virtualScope.cancel()
        assertTrue("router coroutines failed: $virtualErrors", virtualErrors.isEmpty())
    }

    // --- speak(): offline source delegates straight through ---

    @Test
    fun `speak on offline source delegates directly, no backend involved`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        assertTrue(router.speak("привет"))
        assertEquals(listOf("привет"), delegate.speakCalls)
    }

    @Test
    fun `speak is a no-op on blank text`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        assertFalse(router.speak("   "))
        assertTrue(delegate.speakCalls.isEmpty())
    }

    // --- U4: audio-started callbacks travel through every router route exactly once ---

    @Test
    fun `offline speak forwards the audio-started callback to the delegate`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        var calls = 0

        assertTrue(router.speak("привет") { calls++ })
        assertEquals(listOf("привет"), delegate.speakCalls)
        assertEquals(1, calls)
    }

    @Test
    fun `online speak fires the callback when the synthesized PCM plays`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(FakeBackend()), selectedSource = { "gemini" })
        val calls = Collections.synchronizedList(mutableListOf<Unit>())

        assertTrue(router.speak("hello") { calls += Unit })
        awaitTrue { calls.isNotEmpty() }
        assertEquals(1, calls.size)
        assertEquals(1, delegate.playPcmCalls.size)
    }

    @Test
    fun `online speak forwards the callback to the offline fallback when synthesis fails`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(FakeBackend(fail = true)),
            selectedSource = { "gemini" },
        )
        val calls = Collections.synchronizedList(mutableListOf<Unit>())

        assertTrue(router.speak("hello") { calls += Unit })
        awaitTrue { delegate.speakCalls.isNotEmpty() }
        awaitTrue { calls.isNotEmpty() }
        assertEquals(listOf("hello"), delegate.speakCalls)
        assertEquals(1, calls.size)
    }

    @Test
    fun `playPcm forwards the audio-started callback to the delegate`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        var calls = 0

        assertTrue(router.playPcm(floatArrayOf(0.1f), 16_000) { calls++ })
        assertEquals(1, calls)
        assertEquals(1, delegate.playPcmCalls.size)
    }

    @Test
    fun `playPcm does not fire the callback when the delegate refuses playback`() {
        val delegate = FakeTtsEngine().apply { playPcmResult = false }
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        var calls = 0

        assertFalse(router.playPcm(floatArrayOf(0.1f), 16_000) { calls++ })
        assertEquals(0, calls)
    }

    // --- speak(): online source success plays PCM through the delegate ---

    @Test
    fun `speak on online source plays the synthesized PCM through the delegate`() {
        val backend = FakeBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        assertTrue(router.speak("hello"))
        awaitTrue { delegate.playPcmCalls.isNotEmpty() }
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(delegate.speakCalls.isEmpty()) // no offline fallback needed
    }

    // --- speak(): playback failure stays silent (online synthesis failures: TtsRouterOfflineFallbackTest) ---

    @Test
    fun `speak on online source stays silent when playPcm reports it did not play (no fallback)`() {
        val backend = FakeBackend()
        val delegate = FakeTtsEngine().apply { playPcmResult = false }
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        router.speak("привет")
        awaitTrue { delegate.playPcmCalls.isNotEmpty() }
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(delegate.speakCalls.isEmpty()) // no fallback speak after playPcm=false
    }

    @Test
    fun `unresolved online source id falls back to offline speak directly`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = emptyList(), selectedSource = { "gemini" })
        router.speak("привет")
        assertEquals(listOf("привет"), delegate.speakCalls) // no backend matches -> same call, no async hop
    }

    // --- startQueue(): sequential synthesis, first failure switches the whole remainder ---

    @Test
    fun `queue plays every sentence online when all succeed`() {
        val backend = FakeBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        // One streamed reply carries both clauses: the terminator plus space splits them, while a
        // terminator at the end of a feed waits for the next text (see the segmenter contract).
        assertTrue(queue.enqueue("The first test sentence plays now. The second test sentence plays next."))
        queue.finish()
        awaitTrue { delegate.playPcmCalls.size == 2 }
        assertEquals(2, delegate.playPcmCalls.size)
        assertTrue(delegate.queueEnqueued.isEmpty()) // offline queue never started
    }

    // The voice session's close waits on this, not on speaking: the delegate reports speaking
    // per sentence, so a slow second sentence leaves a false dip in the middle of the reply.
    @Test
    fun `queue awaitPlayed returns only after the last sentence was played`() {
        val backend = FakeBackend(delayMs = 300)
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        queue.enqueue("The first test sentence plays now. The second test sentence plays next.")
        queue.finish()
        runBlocking { withTimeout(5_000) { queue.awaitPlayed() } }
        assertEquals(2, delegate.playPcmCalls.size)
    }

    @Test
    fun `queue on offline source delegates straight to the offline queue`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        val queue = router.startQueue()!!
        queue.enqueue("Текст.")
        queue.finish()
        assertEquals(listOf("Текст."), delegate.queueEnqueued)
        assertTrue(delegate.queueFinished)
    }

    // --- stop(): barge-in cancels in-flight online work, not just the offline delegate ---

    @Test
    fun `stop cancels an in-flight online speak before it can play`() {
        val backend = FakeBackend(delayMs = 1_000)
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" }, scope = virtualScope)
        router.speak("привет")
        scheduler.runCurrent() // let the coroutine actually enter backend.synthesize()'s delay
        router.stop()
        // If cancellation failed, the 1s delay would elapse within this run and playPcm would
        // fire; it must not, because stop() tore the coroutine down inside the delay.
        scheduler.advanceUntilIdle()
        assertTrue(delegate.playPcmCalls.isEmpty())
        // A structural cancellation must not fall through to the offline voice either -- that
        // would speak the interrupted reply right after the user tried to interrupt it.
        assertTrue(delegate.speakCalls.isEmpty())
        assertTrue(delegate.queueEnqueued.isEmpty())
        assertEquals(1, delegate.stopCalls)
    }

    @Test
    fun `stop cancels an in-flight online queue before the next sentence plays`() {
        val backend = FakeBackend(delayMs = 1_000)
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" }, scope = virtualScope)
        val queue = router.startQueue()!!
        // The trailing space closes the first clause without finish(), so synthesis is already
        // in flight when stop() lands.
        queue.enqueue("The first test sentence plays now. ")
        scheduler.runCurrent()
        router.stop()
        scheduler.advanceUntilIdle()
        assertTrue(delegate.playPcmCalls.isEmpty())
        // A structural cancellation must not fall through to the offline voice either -- the
        // interrupted sentence must not resurface via a speak() call or a freshly started
        // offline queue.
        assertTrue(delegate.speakCalls.isEmpty())
        assertTrue(delegate.queueEnqueued.isEmpty())
        assertFalse(queue.enqueue("The second test sentence never plays. ")) // superseded
    }

    // --- queue prefetch: sentence N+1 is synthesized while sentence N plays ---

    @Test
    fun `queue prefetches next sentence and plays both in strict enqueue order`() {
        // Distinct samples per text let us verify that playback order matches enqueue order.
        val first = "The first test sentence plays now."
        val second = "The second test sentence plays next."
        val backend = object : OnlineTtsBackend {
            override val id = "gemini"
            override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
                delay(100) // simulate network latency
                return if (text == first) TtsPcm(floatArrayOf(1.0f), 16_000)
                else TtsPcm(floatArrayOf(2.0f), 16_000)
            }
            override suspend fun configured() = true
        }
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        val queue = router.startQueue()!!
        queue.enqueue("$first $second")
        queue.finish()
        awaitTrue(deadlineMs = 4_000) { delegate.playPcmCalls.size == 2 }
        assertEquals(2, delegate.playPcmCalls.size)
        // Playback order strictly matches enqueue order even with prefetch parallelism.
        assertEquals(1.0f, delegate.playPcmCalls[0].first[0])
        assertEquals(2.0f, delegate.playPcmCalls[1].first[0])
    }

    // Chirp-shaped backend: streaming-capable but delivers exactly one chunk per clause.
    // Clause N+1 must be synthesized while clause N is still playing (playback gate shut).
    @Test
    fun `single-chunk streaming backend prefetches clause N+1 before clause N playback finishes`() {
        val first = "The first test sentence plays now."
        val second = "The second test sentence plays next."
        val backend = StreamingBackend(mapOf(first to listOf(f(1f)), second to listOf(f(2f))))
        val gate = CountDownLatch(1)
        val delegate = FakeTtsEngine().apply { streamPlaybackGate = gate }
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        queue.enqueue("$first $second")
        queue.finish()
        try {
            awaitTrue(deadlineMs = 8_000) { backend.streamed.size == 2 }
            assertEquals(listOf(first, second), backend.streamed.toList())
            assertTrue(
                "clause N playback must have started while N+1 synthesizes",
                delegate.streamChunkTaken.await(5, TimeUnit.SECONDS),
            )
            assertTrue(
                "clause N playback must still be unfinished while N+1 synthesizes",
                delegate.playStreamCalls.isEmpty(),
            )
        } finally {
            gate.countDown()
        }
        awaitTrue { delegate.playStreamCalls.size == 2 }
        assertEquals(
            listOf(listOf(1f) to 24_000, listOf(2f) to 24_000),
            delegate.playStreamCalls.toList(),
        )
    }

    // --- TTFA: exactly one latency sample per reply, on both paths ---

    @Test
    fun `streamed reply records exactly one ttfa sample for its identity`() {
        val first = "The first test sentence plays now."
        val second = "The second test sentence plays next."
        val identity = "test-stream|voice-a"
        val stats = TtsLatencyStats()
        val backend = StreamingBackend(
            mapOf(first to listOf(f(1f), f(2f)), second to listOf(f(3f))),
            identity = identity,
        )
        val delegate = FakeTtsEngine().apply { reportStreamProgress = true }
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { "minimax" },
            latencyStats = stats,
        )
        val queue = router.startQueue()!!
        queue.enqueue("$first $second")
        queue.finish()

        awaitTrue { delegate.playStreamCalls.size == 2 }
        awaitTrue { stats.count(identity) == 1 }
        // Both clauses fired speech-start progress; the per-reply CAS must keep one sample.
        assertEquals(1, stats.count(identity))
        val sample = stats.samples(identity).single()
        assertTrue(sample.replyTtfaMs >= sample.firstChunkMs)
        assertTrue(sample.firstChunkMs >= 0)
    }

    @Test
    fun `unary whole-clause reply records exactly one ttfa sample for its identity`() {
        val identity = "test-unary|voice-a"
        val stats = TtsLatencyStats()
        val backend = CountingBackend(identity = identity)
        val delegate = FakeTtsEngine()
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { "minimax" },
            latencyStats = stats,
        )
        val queue = router.startQueue()!!
        queue.enqueue("Первое предложение здесь. Второе предложение здесь.")
        queue.finish()

        awaitTrue { delegate.playPcmCalls.size == 2 }
        awaitTrue { stats.count(identity) == 1 }
        assertEquals(1, stats.count(identity))
        val sample = stats.samples(identity).single()
        assertTrue(sample.replyTtfaMs >= sample.firstChunkMs)
    }

    @Test
    fun `cached first clause plays but records no new ttfa sample`() {
        val phrase = "Готово."
        val identity = "test-cached|voice-a"
        val stats = TtsLatencyStats()
        val backend = StreamingBackend(mapOf(phrase to listOf(f(1f))), identity = identity)
        val delegate = FakeTtsEngine().apply { reportStreamProgress = true }
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { "minimax" },
            latencyStats = stats,
        )
        router.speak(phrase) // seed the phrase cache through the live unary path
        awaitTrue { delegate.playPcmCalls.size == 1 }
        Thread.sleep(150) // bounded settle so the seed reply's own sample (if any) has landed
        val seedCount = stats.count(identity)

        val queue = router.startQueue()!!
        queue.enqueue(phrase)
        queue.finish()
        awaitTrue { delegate.playStreamCalls.size == 1 }

        // The replay came from the phrase cache, so the backend was never streamed and the
        // reply must not add a sample to the live-provider percentiles.
        assertTrue(backend.streamed.isEmpty())
        assertEquals(listOf(listOf(9f) to 24_000), delegate.playStreamCalls.toList())
        assertEquals(seedCount, stats.count(identity))
    }

    @Test
    fun `prefetched cached clause does not stamp ttfa ahead of the gated live first clause`() {
        val first = "The first test sentence plays now."
        val second = "Готово."
        val identity = "test-prefetch-cache|voice-a"
        val stats = TtsLatencyStats()
        val gate = CountDownLatch(1)
        val backend = StreamingBackend(
            mapOf(first to listOf(f(1f)), second to listOf(f(2f))),
            identity = identity,
        ).apply {
            holdText = first
            holdLatch = gate
        }
        val delegate = FakeTtsEngine().apply { reportStreamProgress = true }
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { "minimax" },
            latencyStats = stats,
        )
        router.speak(second) // seed the phrase cache for clause 2
        awaitTrue { delegate.playPcmCalls.size == 1 }
        Thread.sleep(150) // bounded settle, as above
        val seedCount = stats.count(identity)

        val queue = router.startQueue()!!
        queue.enqueue("$first $second")
        queue.finish()
        try {
            awaitTrue { backend.streamed.contains(first) }
            // Window for the prefetch coroutine to emit clause 2's cached chunk while the
            // live clause 1 is still held inside the backend.
            Thread.sleep(250)
        } finally {
            gate.countDown()
        }

        awaitTrue { delegate.playStreamCalls.size == 2 }
        // Exactly one new sample: the live first clause stamps T3. If the prefetched cache
        // chunk stamped it instead, the sample would be excluded and the count would not move.
        awaitTrue { stats.count(identity) == seedCount + 1 }
        assertEquals(seedCount + 1, stats.count(identity))
        val sample = stats.samples(identity).last()
        assertTrue(sample.replyTtfaMs >= sample.firstChunkMs)
    }

    // --- isReady(): online ready requires only backend.configured(), no delegate dependency ---

    @Test
    fun `isReady is true for online source only when backend is configured and offline delegate is ready`() {
        val backend = FakeBackend(configuredValue = true)
        val delegate = FakeTtsEngine(ready = true)
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        assertTrue(router.isReady())
    }

    @Test
    fun `isReady is false for online source when backend is not configured`() {
        val backend = FakeBackend(configuredValue = false)
        val delegate = FakeTtsEngine(ready = true)
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        assertFalse(router.isReady())
    }

    @Test
    fun `isReady for online source requires only backend configured() regardless of delegate readiness`() {
        // No offline fallback => the local model being absent is irrelevant for online.
        val backend = FakeBackend(configuredValue = true)
        val delegate = FakeTtsEngine(ready = false)
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        assertTrue(router.isReady()) // online: backend.configured() alone decides
    }

    @Test
    fun `isReady on offline source follows the delegate directly`() {
        val delegate = FakeTtsEngine(ready = false)
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        assertFalse(router.isReady())
    }

    // --- speakOffline(): always plays through the offline delegate, ignoring the online source ---

    @Test
    fun `speakOffline with online source selected invokes delegate speak and never synthesizes online`() {
        var synthesizeCalled = false
        val backend = object : OnlineTtsBackend {
            override val id: String = "gemini"
            override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
                synthesizeCalled = true
                return TtsPcm(floatArrayOf(0.1f), 16_000)
            }
            override suspend fun configured(): Boolean = true
        }
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "gemini" })
        val result = router.speakOffline("тест превью")
        assertTrue(result)
        assertEquals(listOf("тест превью"), delegate.speakCalls)
        assertFalse("online backend synthesize must NOT be called by speakOffline", synthesizeCalled)
    }

    // --- pure delegation ---

    @Test
    fun `warmUp warms the offline engine even when an online source is selected`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(FakeBackend()),
            selectedSource = { "gemini" },
        )
        router.warmUp()
        // The local model must be warm before the online voice can drop mid-reply onto it.
        assertEquals(1, delegate.warmUpCalls)
    }

    @Test
    fun `warmUp reaches the offline engine when offline is selected`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        router.warmUp()
        assertEquals(1, delegate.warmUpCalls)
    }

    // --- short-phrase cache (voice speed wave 1b) ---

    @Test
    fun `short phrase is synthesized once and replayed from the cache`() {
        val backend = CountingBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        router.speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 1 }
        router.speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 2 }
        assertEquals(2, delegate.playPcmCalls.size)
        assertEquals(1, backend.synthesized.size)
    }

    @Test
    fun `long reply is never cached`() {
        val backend = CountingBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val reply = "Заряд восемьдесят процентов, запаса хватит на триста километров."
        router.speak(reply)
        awaitTrue { delegate.playPcmCalls.size == 1 }
        router.speak(reply)
        awaitTrue { delegate.playPcmCalls.size == 2 }
        assertEquals(2, delegate.playPcmCalls.size)
        assertEquals(2, backend.synthesized.size)
    }

    @Test
    fun `gender switch misses the cache so the old voice is never replayed`() {
        val backend = CountingBackend()
        val delegate = FakeTtsEngine()
        var gender = TtsGender.MALE
        val router = TtsRouter(
            delegate = delegate, backends = listOf(backend),
            selectedSource = { "minimax" }, selectedGender = { gender },
        )
        router.speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 1 }
        gender = TtsGender.FEMALE
        router.speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 2 }
        assertEquals(2, delegate.playPcmCalls.size)
        assertEquals(listOf("Готово." to TtsGender.MALE, "Готово." to TtsGender.FEMALE), backend.synthesized.toList())
    }

    @Test
    fun `warmUp on an online source precaches the phrases, later speech uses them`() {
        val backend = CountingBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(
            delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" },
            precachePhrases = { listOf("Есть.", "Выполнено.") },
        )
        router.warmUp()
        // The cache write lands after the backend returns: wait for the cache, not the backend.
        awaitTrue { router.phraseCacheSizeForTest() == 2 }
        assertEquals(2, router.phraseCacheSizeForTest())
        router.speak("Выполнено.")
        awaitTrue { delegate.playPcmCalls.size == 1 }
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(2, backend.synthesized.size)
        // The offline engine is always warmed first: the online voice may drop mid-reply.
        assertEquals(1, delegate.warmUpCalls)
    }

    @Test
    fun `prewarmNetwork reaches the online backend only`() {
        val backend = CountingBackend()
        TtsRouter(delegate = FakeTtsEngine(), backends = listOf(backend), selectedSource = { "minimax" })
            .prewarmNetwork()
        awaitTrue { backend.prewarmCalls == 1 }
        assertEquals(1, backend.prewarmCalls)

        val offline = CountingBackend()
        TtsRouter(delegate = FakeTtsEngine(), backends = listOf(offline), selectedSource = { TtsRouter.OFFLINE },
            scope = virtualScope).prewarmNetwork()
        scheduler.advanceUntilIdle()
        assertEquals(0, offline.prewarmCalls)
    }

    @Test
    fun `playPcm delegates to the offline engine`() {
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, selectedSource = { TtsRouter.OFFLINE })
        val samples = floatArrayOf(0.1f, 0.2f)
        assertTrue(router.playPcm(samples, 16_000))
        assertEquals(listOf(samples to 16_000), delegate.playPcmCalls)
    }

    @Test
    fun `empty synthesized audio is never cached`() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val backend = object : OnlineTtsBackend {
            override val id = "minimax"
            override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
                calls += text
                return TtsPcm(FloatArray(0), 24_000)
            }
            override suspend fun configured() = true
        }
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        router.speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 1 }
        router.speak("Готово.")
        awaitTrue { calls.size == 2 }
        assertEquals(2, calls.size)
        assertEquals(0, router.phraseCacheSizeForTest())
    }

    @Test
    fun `precache stops at the first failed phrase`() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val backend = object : OnlineTtsBackend {
            override val id = "minimax"
            override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
                calls += text
                if (text == "Есть.") throw IOException("429")
                return TtsPcm(floatArrayOf(0.1f), 24_000)
            }
            override suspend fun configured() = true
        }
        val scope = testScope()
        val router = TtsRouter(
            delegate = FakeTtsEngine(), backends = listOf(backend), selectedSource = { "minimax" },
            precachePhrases = { listOf("Готово.", "Есть.", "Выполнено.") }, scope = scope,
        )
        router.warmUp()
        awaitIdle(scope)
        assertEquals(listOf("Готово.", "Есть."), calls.toList())
        assertEquals(1, router.phraseCacheSizeForTest())
    }

    @Test
    fun `precache stops at the first phrase that comes back without audio`() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val backend = object : OnlineTtsBackend {
            override val id = "minimax"
            override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
                calls += text
                return TtsPcm(if (text == "Есть.") FloatArray(0) else floatArrayOf(0.1f), 24_000)
            }
            override suspend fun configured() = true
        }
        val scope = testScope()
        val router = TtsRouter(
            delegate = FakeTtsEngine(), backends = listOf(backend), selectedSource = { "minimax" },
            precachePhrases = { listOf("Готово.", "Есть.", "Выполнено.") }, scope = scope,
        )
        router.warmUp()
        awaitIdle(scope)
        assertEquals(listOf("Готово.", "Есть."), calls.toList())
        assertEquals(1, router.phraseCacheSizeForTest())
    }

    // --- streamed reply queue (voice speed wave 2) ---

    /** Streams scripted chunks per text at 24 kHz. Texts in [failBefore] throw before any chunk,
     *  in [failAfterFirst] right after the first one, in [hang] after the first one wait until
     *  cancelled. synthesize() (the whole-sentence path) returns [9f]. */
    private class StreamingBackend(
        private val chunks: Map<String, List<FloatArray>>,
        private val failBefore: Set<String> = emptySet(),
        private val failAfterFirst: Set<String> = emptySet(),
        private val hang: Set<String> = emptySet(),
        private val identity: String? = null,
    ) : OnlineTtsBackend {
        /** When set, [synthesizeStream] parks before the first chunk of [holdText] (bounded). */
        @Volatile var holdText: String? = null
        @Volatile var holdLatch: CountDownLatch? = null
        override val id = "minimax"
        override suspend fun voiceIdentity(gender: TtsGender): String? = identity
        val streamed: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val synthesized: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var cancelled = false

        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            synthesized += text
            return TtsPcm(floatArrayOf(9f), 24_000)
        }
        override suspend fun configured() = true
        override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            streamed += request.text
            if (request.text == holdText) holdLatch?.await(10, TimeUnit.SECONDS)
            if (request.text in failBefore) throw IOException("stream refused")
            val list = chunks[request.text].orEmpty()
            list.firstOrNull()?.let { sink.onChunk(SpeechChunk(request.clauseId, 0, it, 24_000)) }
            if (request.text in failAfterFirst) throw IOException("stream broke")
            if (request.text in hang) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            list.drop(1).forEachIndexed { index, samples ->
                sink.onChunk(SpeechChunk(request.clauseId, index + 1, samples, 24_000))
            }
        }
    }

    private fun f(vararg v: Float) = v

    @Test
    fun `streamed queue plays each sentence via playPcmStream with chunks in order`() {
        val first = "The first test sentence plays now."
        val second = "The second test sentence plays next."
        val backend = StreamingBackend(mapOf(first to listOf(f(1f), f(2f)), second to listOf(f(3f))))
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        queue.enqueue("$first $second")
        queue.finish()
        awaitTrue { delegate.playStreamCalls.size == 2 }
        assertEquals(listOf(listOf(1f, 2f) to 24_000, listOf(3f) to 24_000), delegate.playStreamCalls.toList())
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertTrue(backend.synthesized.isEmpty())
    }

    // The streamed clause reports progress per chunk, but the queue listener fires once
    // for the clause's first frames — and a throwing listener never breaks playback.
    @Test
    fun `streamed queue notifies speech start once per clause and contains listener failures`() {
        val first = "The first test sentence plays now."
        val backend = StreamingBackend(mapOf(first to listOf(f(1f), f(2f), f(3f))))
        val delegate = FakeTtsEngine().apply { reportStreamProgress = true }
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        val calls = Collections.synchronizedList(mutableListOf<Unit>())
        queue.setSpeechStartListener {
            calls += Unit
            error("listener boom")
        }
        queue.enqueue(first)
        queue.finish()
        awaitTrue { delegate.playStreamCalls.size == 1 }
        assertEquals(listOf(listOf(1f, 2f, 3f) to 24_000), delegate.playStreamCalls.toList())
        assertEquals(1, calls.size)
    }

    @Test
    fun `whole-synthesis queue notifies speech start when the clause PCM plays`() {
        val backend = CountingBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        val calls = Collections.synchronizedList(mutableListOf<Unit>())
        queue.setSpeechStartListener { calls += Unit }
        queue.enqueue("Первое.")
        queue.finish()
        awaitTrue { delegate.playPcmCalls.size == 1 }
        awaitTrue { calls.isNotEmpty() }
        assertEquals(1, calls.size)
    }

    // When the online stream refuses every attempt, the remainder hands off to the local
    // queue — and the router must install its speech-start forwarder on that local queue
    // before the clauses are enqueued there.
    @Test
    fun `offline handoff installs the speech-start forwarder on the local queue`() {
        val first = "The first test sentence breaks now."
        val second = "The second test sentence plays next."
        val backend = StreamingBackend(
            mapOf(second to listOf(f(3f))),
            failBefore = setOf(first),
        )
        val delegate = FakeTtsEngine().apply { fireQueueListenerOnEnqueue = true }
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        val calls = Collections.synchronizedList(mutableListOf<Unit>())
        queue.setSpeechStartListener { calls += Unit }
        queue.enqueue("$first $second")
        queue.finish()
        awaitTrue { delegate.queueEnqueued.size == 2 }
        // The fake fires the installed forwarder on every local enqueue: exactly one
        // notification per handed-off clause, in clause order — no more, no fewer.
        awaitTrue { calls.size == 2 }
        assertEquals(listOf(first, second), delegate.queueEnqueued.toList())
        assertEquals(1, delegate.queueListenersInstalled)
        assertEquals(2, calls.size)
    }

    // After stop() supersedes the reply queue, a late speech-start from the handed-off
    // local queue must not reach the caller's listener (notifySpeechStart guard).
    @Test
    fun `superseded queue speech start does not forward after stop`() {
        val first = "The first test sentence breaks now."
        val second = "The second test sentence plays next."
        val backend = StreamingBackend(
            mapOf(second to listOf(f(3f))),
            failBefore = setOf(first),
        )
        val delegate = FakeTtsEngine().apply { fireQueueListenerOnEnqueue = true }
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        val calls = Collections.synchronizedList(mutableListOf<Unit>())
        queue.setSpeechStartListener { calls += Unit }
        queue.enqueue("$first $second")
        queue.finish()
        awaitTrue { delegate.queueEnqueued.size == 2 }
        awaitTrue { calls.size == 2 }
        assertEquals(2, calls.size)

        router.stop()
        // Invoke the forwarder the router installed on the local queue, as a late
        // first-audio write from the delegate would.
        val forwarder = delegate.lastQueue?.listener
        assertTrue("handoff must have installed a local-queue forwarder", forwarder != null)
        forwarder?.invoke()

        assertEquals(2, calls.size)
    }

    @Test
    fun `queue uses whole synthesis when the backend cannot stream`() {
        val backend = CountingBackend()
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        queue.enqueue("Первое.")
        queue.finish()
        awaitTrue { delegate.playPcmCalls.size == 1 }
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(delegate.playStreamCalls.isEmpty())
    }

    @Test
    fun `queue replays a cached phrase through the stream without backend calls`() {
        val backend = StreamingBackend(mapOf("Готово." to listOf(f(1f))))
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        router.speak("Готово.") // single phrases stay whole and fill the cache
        awaitTrue { delegate.playPcmCalls.size == 1 }
        val queue = router.startQueue()!!
        queue.enqueue("Готово.")
        queue.finish()
        // The cached take still plays through the streaming path; the backend is never consulted.
        awaitTrue { delegate.playStreamCalls.size == 1 }
        assertEquals(listOf(listOf(9f) to 24_000), delegate.playStreamCalls.toList())
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(backend.streamed.isEmpty())
        assertEquals(1, backend.synthesized.size)
    }

    @Test
    fun `a stream failing before its first chunk is retried on the provider, then the remainder goes offline`() {
        // No whole-synthesis fallback exists for a streaming backend: an unheard clause gets the
        // free retry plus two reconnects on the same provider, and only then does the exact
        // remainder (current clause included) switch to the offline queue.
        val first = "The first test sentence breaks now."
        val second = "The second test sentence plays next."
        val backend = StreamingBackend(
            mapOf(second to listOf(f(3f))),
            failBefore = setOf(first),
        )
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        queue.enqueue("$first $second")
        queue.finish()
        awaitTrue { delegate.queueEnqueued.size == 2 }
        assertEquals(listOf(first, second), delegate.queueEnqueued.toList())
        assertEquals("first-clause attempts", 4, backend.streamed.count { it == first })
        assertEquals("prefetch claims the second clause once", 1, backend.streamed.count { it == second })
        // Every attempt drains the end marker and is recorded; none of them carried
        // audio, and the engine reports each empty stream as not played.
        assertEquals(4, delegate.playStreamCalls.size)
        assertTrue(delegate.playStreamCalls.all { it.first.isEmpty() })
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertTrue(backend.synthesized.isEmpty())
    }

    @Test
    fun `a short streamed phrase lands in the cache`() {
        val backend = StreamingBackend(mapOf("Готово." to listOf(f(1f), f(2f))))
        val delegate = FakeTtsEngine()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" })
        val queue = router.startQueue()!!
        queue.enqueue("Готово.")
        queue.finish()
        awaitTrue { delegate.playStreamCalls.size == 1 }
        router.speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 1 }
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(listOf(1f, 2f), delegate.playPcmCalls[0].first.toList())
        assertEquals(1, backend.streamed.size)
        assertTrue(backend.synthesized.isEmpty())
    }

    @Test
    fun `stop during a stream cancels the backend job and ends playback`() {
        val first = "The first test sentence plays now."
        val backend = StreamingBackend(mapOf(first to listOf(f(1f), f(2f))), hang = setOf(first))
        val delegate = FakeTtsEngine()
        val scope = testScope()
        val router = TtsRouter(delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" }, scope = scope)
        val queue = router.startQueue()!!
        // The trailing space closes the clause without finish(), so the stream is already in
        // flight when stop() lands.
        queue.enqueue("$first ")
        assertTrue(delegate.streamChunkTaken.await(3, TimeUnit.SECONDS))
        router.stop()
        awaitIdle(scope)
        assertTrue(backend.cancelled)
        // The end marker still reaches the player, so it stops at the chunk already delivered.
        assertEquals(listOf(listOf(1f) to 24_000), delegate.playStreamCalls.toList())
        assertEquals(1, delegate.stopCalls)
        assertFalse(queue.enqueue("The second sentence never plays. "))
    }

    // --- persisted phrase cache (disk, second level) ---

    @get:Rule val tmp = TemporaryFolder()

    /** Counts synth calls; describes its voice with [identity] (null = cannot describe it). */
    private class VoicedBackend(
        @Volatile var identity: String? = "voice-a",
        private val samples: FloatArray = floatArrayOf(0.1f, 0.2f),
    ) : OnlineTtsBackend {
        override val id = "minimax"
        val synthesized: MutableList<Pair<String, TtsGender>> = Collections.synchronizedList(mutableListOf())
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            synthesized += text to gender
            return TtsPcm(samples, 24_000)
        }
        override suspend fun configured() = true
        override suspend fun voiceIdentity(gender: TtsGender) = identity
    }

    /** Waits until nothing launched on [scope] is left, including the detached disk writes that
     *  finished jobs launch on their way out. */
    private fun awaitQuiet(scope: CoroutineScope) {
        while (scope.coroutineContext.job.children.any()) awaitIdle(scope)
    }

    private fun phraseFiles(dir: File) = dir.listFiles()?.filter { it.name.endsWith(".pcm") }.orEmpty()

    private fun diskRouter(
        backend: OnlineTtsBackend,
        dir: File,
        delegate: TtsEngine = FakeTtsEngine(),
        phrases: List<String> = emptyList(),
        scope: CoroutineScope = testScope(),
    ) = TtsRouter(
        delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" },
        precachePhrases = { phrases }, scope = scope, phraseDir = dir,
    )

    /** Speaks [text] through a fresh router on [dir] and waits until it and its disk write finished. */
    private fun speakAndSettle(backend: OnlineTtsBackend, dir: File, text: String, gender: TtsGender = TtsGender.MALE) {
        val scope = testScope()
        val delegate = FakeTtsEngine()
        TtsRouter(
            delegate = delegate, backends = listOf(backend), selectedSource = { "minimax" },
            selectedGender = { gender }, scope = scope, phraseDir = dir,
        ).speak(text)
        awaitTrue { delegate.playPcmCalls.size == 1 }
        awaitQuiet(scope)
    }

    @Test
    fun `a phrase persisted by one router plays in a new router with no backend call`() {
        val dir = tmp.newFolder()
        val first = VoicedBackend()
        speakAndSettle(first, dir, "Готово.")
        assertEquals(1, first.synthesized.size)
        assertEquals(1, phraseFiles(dir).size)

        val second = VoicedBackend()
        val delegate = FakeTtsEngine()
        diskRouter(second, dir, delegate).speak("Готово.")
        awaitTrue { delegate.playPcmCalls.size == 1 }
        assertTrue(second.synthesized.isEmpty())
        val (samples, rate) = delegate.playPcmCalls.single()
        assertEquals(24_000, rate)
        assertEquals(0.1f, samples[0], 1e-4f)
        assertEquals(0.2f, samples[1], 1e-4f)
    }

    @Test
    fun `another gender, voice identity or text misses the persisted phrase`() {
        val dir = tmp.newFolder()
        speakAndSettle(VoicedBackend(), dir, "Готово.")

        val female = VoicedBackend()
        speakAndSettle(female, dir, "Готово.", TtsGender.FEMALE)
        assertEquals(listOf("Готово." to TtsGender.FEMALE), female.synthesized.toList())

        val otherVoice = VoicedBackend(identity = "voice-b")
        speakAndSettle(otherVoice, dir, "Готово.")
        assertEquals(1, otherVoice.synthesized.size)

        val otherText = VoicedBackend()
        speakAndSettle(otherText, dir, "Есть.")
        assertEquals(listOf("Есть." to TtsGender.MALE), otherText.synthesized.toList())
        assertEquals(4, phraseFiles(dir).size)
    }

    @Test
    fun `precache on a warm directory makes no backend call, on a partial one only the missing phrases`() {
        val dir = tmp.newFolder()
        val phrases = listOf("Готово.", "Есть.", "Выполнено.")
        val firstScope = testScope()
        diskRouter(VoicedBackend(), dir, phrases = phrases.take(2), scope = firstScope).warmUp()
        awaitTrue { phraseFiles(dir).size == 2 }
        awaitQuiet(firstScope)

        val partial = VoicedBackend()
        val partialScope = testScope()
        diskRouter(partial, dir, phrases = phrases, scope = partialScope).warmUp()
        awaitTrue { phraseFiles(dir).size == 3 }
        awaitQuiet(partialScope)
        assertEquals(listOf("Выполнено." to TtsGender.MALE), partial.synthesized.toList())

        val warm = VoicedBackend()
        val warmScope = testScope()
        val router = diskRouter(warm, dir, phrases = phrases, scope = warmScope)
        router.warmUp()
        awaitQuiet(warmScope)
        assertTrue(warm.synthesized.isEmpty())
        assertEquals(3, router.phraseCacheSizeForTest())
    }

    @Test
    fun `a corrupt phrase file is dropped and the phrase synthesized again`() {
        val dir = tmp.newFolder()
        speakAndSettle(VoicedBackend(), dir, "Готово.")
        val file = phraseFiles(dir).single()
        file.writeBytes(file.readBytes().copyOf(15)) // truncated mid-sample

        val backend = VoicedBackend()
        speakAndSettle(backend, dir, "Готово.")
        assertEquals(1, backend.synthesized.size)
        // Re-synthesized and written again as a complete file (16-byte header: crc32 + magic + rate + count).
        assertEquals(16 + 2 * 2, phraseFiles(dir).single().length().toInt())
    }

    @Test
    fun `the phrase directory stays within its file cap`() {
        val dir = tmp.newFolder()
        val cache = PhraseDiskCache(dir, maxFiles = 3)
        repeat(5) { cache.write("key-$it", TtsPcm(floatArrayOf(0.5f), 24_000)) }
        assertEquals(3, dir.listFiles()!!.size)
        assertTrue(cache.read("key-4") != null)
    }

    @Test
    fun `a backend that cannot describe its voice is never persisted`() {
        val dir = tmp.newFolder()
        val backend = VoicedBackend(identity = null)
        speakAndSettle(backend, dir, "Готово.")
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `empty audio is never written to disk`() {
        val dir = tmp.newFolder()
        speakAndSettle(VoicedBackend(samples = FloatArray(0)), dir, "Готово.")
        PhraseDiskCache(dir).write("key", TtsPcm(FloatArray(0), 24_000))
        assertTrue(dir.listFiles().isNullOrEmpty())
    }
}
