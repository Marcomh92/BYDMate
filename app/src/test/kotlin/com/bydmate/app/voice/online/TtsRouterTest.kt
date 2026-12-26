package com.bydmate.app.voice.online

import com.bydmate.app.voice.StreamProgress
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue

/** Core [TtsRouter] routing: offline delegation, online unary/streamed single speaks, readiness,
 *  lifecycle forwards, the v5 short-phrase cache (memory, disk, precache) and stop semantics. */
@Suppress("LargeClass", "TooManyFunctions") // one routing scenario per entry point of the contract
class TtsRouterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    private val scheduler = TestCoroutineScheduler()
    private val virtualErrors: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val virtualScope = CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + StandardTestDispatcher(scheduler) +
            CoroutineExceptionHandler { _, t -> virtualErrors += t },
    )

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        virtualScope.cancel()
        assertTrue("router coroutines failed: $virtualErrors", virtualErrors.isEmpty())
    }

    @Suppress("LongParameterList") // test factory mirroring the router constructor seams
    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend? = null,
        source: String = backend?.id ?: TtsRouter.OFFLINE,
        scope: CoroutineScope = ioTestScope(),
        gender: () -> TtsGender = { TtsGender.MALE },
        phrases: () -> List<String> = { emptyList() },
        phraseDir: java.io.File? = null,
    ): TtsRouter {
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOfNotNull(backend),
            selectedSource = { source },
            selectedGender = gender,
            precachePhrases = phrases,
            scope = scope,
            phraseDir = phraseDir,
            onOnlineFailure = { failures += it },
        )
    }

    private fun awaitPlayed(queue: TtsEngine.SpeechQueue) {
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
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
    fun `speak on the offline source delegates directly with no backend involved`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate)
        assertTrue(router.speak("Offline spoken sentence."))
        assertEquals(listOf("Offline spoken sentence."), delegate.speakTexts.toList())
    }

    @Test
    fun `speak is a no-op on blank text`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate)
        assertFalse(router.speak("   "))
        assertTrue(delegate.speakTexts.isEmpty())
    }

    @Test
    fun `offline speak forwards the audio-started callback to the delegate`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate)
        var calls = 0
        assertTrue(router.speak("Callback sentence.") { calls++ })
        assertEquals(1, calls)
    }

    @Test
    fun `online unary speak fires the callback when the synthesized PCM plays`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        val callbacks = Collections.synchronizedList(mutableListOf<Unit>())
        assertTrue(router.speak("Online unary sentence.") { callbacks += Unit })
        awaitTrue { delegate.playPcmCalls.isNotEmpty() }
        awaitTrue { callbacks.isNotEmpty() }
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(1, callbacks.size)
        assertEquals(1, backend.bindGenders.size)
    }

    @Test
    fun `online speak stays silent when the delegate refuses the synthesized PCM`() {
        val delegate = RecordingTtsEngine()
        delegate.playPcmResult = false
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        assertTrue(router.speak("Refused unary sentence."))
        awaitTrue { delegate.playPcmCalls.isNotEmpty() }
        awaitIdle(scopes.last())
        assertEquals(1, backend.synthesizeCalls)
        assertTrue("playback refusal never falls back or reports", failures.isEmpty())
        assertTrue(delegate.createdQueues.isEmpty())
        assertTrue(delegate.speakTexts.isEmpty())
    }

    @Test
    fun `an unresolved online source id falls back to offline speak directly`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate, backend = null, source = "no-such-provider")
        assertTrue(router.speak("Direct offline sentence."))
        assertEquals(listOf("Direct offline sentence."), delegate.speakTexts.toList())
    }

    @Test
    fun `isReady on the offline source follows the delegate`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate)
        delegate.ready = true
        assertTrue(router.isReady())
        delegate.ready = false
        assertFalse(router.isReady())
    }

    @Test
    fun `isReady for an online source requires only the backend configured state`() {
        val delegate = RecordingTtsEngine()
        delegate.ready = false
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend)
        backend.configuredValue = true
        assertTrue(router.isReady())
        backend.configuredValue = false
        assertFalse(router.isReady())
    }

    @Test
    fun `speaking audible drained and PCM entry points forward to the delegate`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate)
        assertSame(delegate.speaking, router.speaking)
        assertEquals(delegate.audible(), router.audible())
        router.awaitPlaybackDrained()
        assertEquals(1, delegate.drainedCalls.get())
        val callbackCalls = mutableListOf<Unit>()
        assertTrue(router.playPcm(floatArrayOf(1f), 24_000) { callbackCalls += Unit })
        assertEquals(1, callbackCalls.size)
        delegate.playPcmResult = false
        assertFalse(router.playPcm(floatArrayOf(1f), 24_000) { callbackCalls += Unit })
        assertEquals("refused playback fires no callback", 1, callbackCalls.size)
    }

    @Test
    fun `playPcmStream forwards chunks rate and progress to the delegate`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate)
        val chunks = LinkedBlockingQueue<FloatArray>()
        chunks.put(floatArrayOf(1f, 2f))
        chunks.put(FloatArray(0))
        val written = mutableListOf<Long>()
        val settled = mutableListOf<Long>()
        val progress = object : StreamProgress {
            override fun onFramesWritten(frames: Long) {
                written += frames
            }

            override fun onPlaybackSettled(frames: Long) {
                settled += frames
            }
        }
        assertTrue(router.playPcmStream(chunks, 24_000, progress))
        assertEquals(listOf(1f, 2f), delegate.streamCalls.single().first)
        assertEquals(listOf(2L), written)
        assertEquals(1, settled.size)
    }

    @Test
    fun `warmUp on the offline source loads the local model`() {
        val delegate = RecordingTtsEngine()
        router(delegate).warmUp()
        assertEquals(1, delegate.warmUpCalls.get())
        assertEquals(0, delegate.releaseWhenIdleCalls.get())
    }

    @Test
    fun `warmUp on an online source precaches the phrases without loading the local model`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val phrases = listOf("Ready phrase one.", "Ready phrase two.")
        val router = router(delegate, backend, phrases = { phrases })
        router.warmUp()
        awaitTrue { backend.synthTexts.size == 2 }
        assertEquals(0, delegate.warmUpCalls.get())
        assertEquals("a model left from an offline choice is due for release", 1, delegate.releaseWhenIdleCalls.get())
        awaitPlayed(queueOf(router, phrases.first()))
        assertEquals("precached phrase replayed without a new synthesis", 2, backend.synthesizeCalls)
        assertEquals(1, delegate.playPcmCalls.size)
    }

    @Test
    fun `precache stops at the first failed phrase`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (backend.synthTexts.size == 2) throw IOException("precache broke")
            TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val scope = ioTestScope()
        val router = router(
            delegate,
            backend,
            scope = scope,
            phrases = { listOf("Phrase one ok.", "Phrase two fails.", "Phrase three never.") },
        )
        router.warmUp()
        awaitTrue { backend.synthTexts.size == 2 }
        awaitIdle(scope)
        assertEquals(2, backend.synthesizeCalls)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `precache stops at the first phrase that comes back without audio`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (backend.synthTexts.size == 2) TtsPcm(FloatArray(0), 24_000) else TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val scope = ioTestScope()
        val router = router(
            delegate,
            backend,
            scope = scope,
            phrases = { listOf("Audio phrase one.", "Silent phrase two.", "Later phrase three.") },
        )
        router.warmUp()
        awaitTrue { backend.synthTexts.size == 2 }
        awaitIdle(scope)
        assertEquals(2, backend.synthesizeCalls)
    }

    @Test
    fun `prewarmNetwork reaches only the selected or named backend`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val other = FakeOnlineTtsBackend(id = "elevenlabs")
        val scope = ioTestScope()
        scopes += scope
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend, other),
            selectedSource = { backend.id },
            scope = scope,
        )
        router.prewarmNetwork()
        assertEquals("switching to online releases the idle local model", 1, delegate.releaseWhenIdleCalls.get())
        awaitTrue { backend.prewarmCalls >= 1 }
        val before = backend.prewarmCalls
        router.prewarmNetwork("elevenlabs")
        awaitTrue { other.prewarmCalls >= 1 }
        router.prewarmNetwork(TtsRouter.OFFLINE)
        router.prewarmNetwork("unknown-provider")
        awaitIdle(scope)
        assertEquals(before, backend.prewarmCalls)
        assertEquals(1, other.prewarmCalls)
    }

    @Test
    fun `a short phrase is synthesized once and replayed from the memory cache`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Short reply."))
        awaitPlayed(queueOf(router, "Short reply."))
        assertEquals(1, backend.synthesizeCalls)
        assertEquals(2, delegate.playPcmCalls.size)
        assertEquals(1, router.phraseCacheSizeForTest())
    }

    @Test
    fun `a long reply is never cached`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        val text = "This reply is far longer than the forty character cache cap allows."
        awaitPlayed(queueOf(router, text))
        awaitPlayed(queueOf(router, text))
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(0, router.phraseCacheSizeForTest())
    }

    @Test
    fun `a gender switch misses the cache so the old voice is never replayed`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        var gender = TtsGender.MALE
        val router = router(delegate, backend, gender = { gender })
        awaitPlayed(queueOf(router, "Same short text."))
        gender = TtsGender.FEMALE
        awaitPlayed(queueOf(router, "Same short text."))
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(listOf(TtsGender.MALE, TtsGender.FEMALE), backend.bindGenders.toList())
    }

    @Test
    fun `empty synthesized audio is a failure and is never cached`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { TtsPcm(FloatArray(0), 24_000) }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Short."))
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(0, router.phraseCacheSizeForTest())
        assertEquals(1, delegate.createdQueues.size)
    }

    @Test
    fun `a phrase persisted by one router plays in a new router with no backend call`() {
        val dir = tempFolder.newFolder()
        val firstDelegate = RecordingTtsEngine()
        val firstBackend = FakeOnlineTtsBackend(capabilities = null)
        val firstRouter = router(firstDelegate, firstBackend, phraseDir = dir)
        awaitPlayed(queueOf(firstRouter, "Persisted phrase."))
        awaitTrue { dir.listFiles()?.any { it.name.endsWith(".pcm") } == true }
        val secondDelegate = RecordingTtsEngine()
        val secondBackend = FakeOnlineTtsBackend(capabilities = null)
        val secondRouter = router(secondDelegate, secondBackend, phraseDir = dir)
        awaitPlayed(queueOf(secondRouter, "Persisted phrase."))
        assertEquals(0, secondBackend.synthesizeCalls)
        assertEquals(1, secondDelegate.playPcmCalls.size)
    }

    @Test
    fun `a corrupt persisted phrase is dropped and synthesized again`() {
        val dir = tempFolder.newFolder()
        val firstDelegate = RecordingTtsEngine()
        val firstBackend = FakeOnlineTtsBackend(capabilities = null)
        val firstRouter = router(firstDelegate, firstBackend, phraseDir = dir)
        awaitPlayed(queueOf(firstRouter, "Corruptible phrase."))
        awaitTrue { dir.listFiles()?.any { it.name.endsWith(".pcm") } == true }
        dir.listFiles()!!.single { it.name.endsWith(".pcm") }.writeBytes(byteArrayOf(1, 2, 3))
        val secondDelegate = RecordingTtsEngine()
        val secondBackend = FakeOnlineTtsBackend(capabilities = null)
        val secondRouter = router(secondDelegate, secondBackend, phraseDir = dir)
        awaitPlayed(queueOf(secondRouter, "Corruptible phrase."))
        assertEquals(1, secondBackend.synthesizeCalls)
        assertEquals(1, secondDelegate.playPcmCalls.size)
    }

    @Test
    fun `a backend that cannot describe its voice is never persisted to disk`() {
        val dir = tempFolder.newFolder()
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null, identity = null)
        val router = router(delegate, backend, phraseDir = dir)
        awaitPlayed(queueOf(router, "Memory only phrase."))
        awaitPlayed(queueOf(router, "Memory only phrase."))
        assertEquals(1, backend.synthesizeCalls)
        assertEquals("memory cache kept it", 1, router.phraseCacheSizeForTest())
        awaitIdle(scopes.last())
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun `queue awaitPlayed returns only after the last message played`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            delay(150)
            TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val router = router(delegate, backend)
        val queue = queueOf(router, "First queued message here.", "Second queued message here.")
        awaitPlayed(queue)
        assertEquals(2, delegate.playPcmCalls.size)
        assertEquals(
            listOf("First queued message here.", "Second queued message here."),
            backend.synthTexts.toList(),
        )
    }

    @Test
    fun `stop cancels an in-flight online speak before it can play`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = {
            delay(1_000)
            TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val router = router(delegate, backend, scope = virtualScope)
        assertTrue(router.speak("Never played because of the stop."))
        scheduler.runCurrent()
        router.stop()
        scheduler.advanceUntilIdle()
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertTrue(failures.isEmpty())
    }
}
