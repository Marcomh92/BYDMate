package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** In-flight supersession on virtual time: singles run FIFO and never overlap, a queue or
 *  preview supersedes everything, stop cancels all, and every offline branch cancels online
 *  work first. The backend is unary with a virtual delay, so runCurrent enters the synthesis
 *  and advanceUntilIdle plays out everything still scheduled. */
@Suppress("TooManyFunctions") // one test per supersession trigger
class TtsRouterInFlightTest {

    private val scheduler = TestCoroutineScheduler()
    private val errors: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val scope = CoroutineScope(
        SupervisorJob() + StandardTestDispatcher(scheduler) +
            CoroutineExceptionHandler { _, t -> errors += t },
    )
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scope.cancel()
        assertTrue("router coroutines failed: $errors", errors.isEmpty())
        assertTrue("cancellation and supersession never report failures: $failures", failures.isEmpty())
    }

    private fun slowBackend(): FakeOnlineTtsBackend {
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            delay(1_000)
            TtsPcm(floatArrayOf(0.1f, 0.2f), 24_000)
        }
        return backend
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        source: () -> String = { backend.id },
    ): TtsRouter = TtsRouter(
        delegate = delegate,
        backends = listOf(backend),
        selectedSource = source,
        scope = scope,
        onOnlineFailure = { failures += it },
    )

    private fun sealedQueue(router: TtsRouter, text: String): TtsEngine.SpeechQueue {
        val queue = router.startQueue()!!
        queue.enqueue(text)
        queue.endMessage()
        return queue
    }

    @Test
    fun `a new speak drops a reply queue still awaiting synthesis`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        sealedQueue(router, "Old reply still synthesizing.")
        scheduler.runCurrent()
        assertTrue(router.speak("New single utterance."))
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals("New single utterance.", backend.synthTexts.last())
    }

    @Test
    fun `consecutive single speaks play FIFO without overlapping`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("First single utterance."))
        scheduler.runCurrent()
        assertTrue(router.speak("Second single utterance."))
        scheduler.advanceUntilIdle()
        assertEquals(2, delegate.playPcmCalls.size)
        assertEquals(
            listOf("First single utterance.", "Second single utterance."),
            backend.synthTexts.toList(),
        )
    }

    @Test
    fun `a new queue drops the previous queue still awaiting synthesis`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        val old = sealedQueue(router, "Old queued answer in flight.")
        scheduler.runCurrent()
        val fresh = router.startQueue()!!
        fresh.enqueue("New queued answer instead.")
        fresh.endMessage()
        fresh.finish()
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals("New queued answer instead.", backend.synthTexts.last())
        assertFalse(old.enqueue("More old text."))
    }

    @Test
    fun `stop cancels every single speak still in flight`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("First pending utterance."))
        assertTrue(router.speak("Second pending utterance."))
        scheduler.runCurrent()
        router.stop()
        scheduler.advanceUntilIdle()
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, delegate.stopCalls.get())
    }

    @Test
    fun `a new queue cancels every single speak still in flight`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("First pending utterance."))
        assertTrue(router.speak("Second pending utterance."))
        scheduler.runCurrent()
        val queue = router.startQueue()!!
        queue.enqueue("The queued reply plays once.")
        queue.endMessage()
        queue.finish()
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals("The queued reply plays once.", backend.synthTexts.last())
    }

    @Test
    fun `a preview supersedes a queued reply still awaiting synthesis`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        val queue = sealedQueue(router, "Queued reply awaiting synthesis.")
        scheduler.runCurrent()
        assertTrue(router.speakPreview("Latest preview text."))
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals("Latest preview text.", backend.synthTexts.last())
        assertFalse(queue.enqueue("Too late."))
    }

    @Test
    fun `a preview supersedes a pending single speak`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("Pending single utterance."))
        scheduler.runCurrent()
        assertTrue(router.speakPreview("Latest preview text."))
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals("Latest preview text.", backend.synthTexts.last())
    }

    @Test
    fun `speakOffline cancels the online single and speaks the raw text locally`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("Online utterance in flight."))
        scheduler.runCurrent()
        assertTrue(router.speakOffline("**Raw** local preview."))
        scheduler.advanceUntilIdle()
        assertEquals(listOf("**Raw** local preview."), delegate.speakTexts.toList())
        assertTrue(delegate.playPcmCalls.isEmpty())
    }

    @Test
    fun `an offline speak branch cancels online work before delegating`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        var source = backend.id
        val router = router(delegate, backend, source = { source })
        assertTrue(router.speak("Online utterance in flight."))
        scheduler.runCurrent()
        source = TtsRouter.OFFLINE
        assertTrue(router.speak("Now spoken offline instead."))
        scheduler.advanceUntilIdle()
        assertEquals(listOf("Now spoken offline instead."), delegate.speakTexts.toList())
        assertTrue(delegate.playPcmCalls.isEmpty())
    }

    @Test
    fun `an offline preview branch cancels online work before delegating`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        var source = backend.id
        val router = router(delegate, backend, source = { source })
        assertTrue(router.speak("Online utterance in flight."))
        scheduler.runCurrent()
        source = TtsRouter.OFFLINE
        assertTrue(router.speakPreview("Offline preview instead."))
        scheduler.advanceUntilIdle()
        assertEquals(listOf("Offline preview instead."), delegate.speakTexts.toList())
        assertTrue(delegate.playPcmCalls.isEmpty())
    }

    @Test
    fun `an offline startQueue branch cancels online work and delegates the queue`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        var source = backend.id
        val router = router(delegate, backend, source = { source })
        assertTrue(router.speak("Online utterance in flight."))
        scheduler.runCurrent()
        source = TtsRouter.OFFLINE
        val queue = router.startQueue()!!
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.createdQueues.size)
        assertEquals(delegate.createdQueues.single(), queue)
        assertTrue(delegate.playPcmCalls.isEmpty())
    }

    @Test
    fun `reload cancels online work and reloads the delegate`() {
        val delegate = RecordingTtsEngine()
        val backend = slowBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("Online utterance in flight."))
        scheduler.runCurrent()
        router.reload()
        scheduler.advanceUntilIdle()
        assertEquals(1, delegate.reloadCalls.get())
        assertTrue(delegate.playPcmCalls.isEmpty())
    }
}
