package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/** Offline fallbacks that the failure-policy suite does not pin: silent outcomes when no
 *  local voice can take over, a mid-reply hand-off that never repeats heard audio, and the
 *  lifecycle of an already handed-off local queue under stop and a newer reply. */
@Suppress("TooManyFunctions") // one test per distinct local-takeover branch
class TtsRouterOfflineFallbackTest {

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
        scope: CoroutineScope = ioTestScope(),
        phrases: () -> List<String> = { emptyList() },
    ): TtsRouter {
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            precachePhrases = phrases,
            scope = scope,
            synthTimeoutMs = synthTimeoutMs,
            onOnlineFailure = { failures += it },
        )
    }

    private fun failingBackend(): FakeOnlineTtsBackend {
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("provider down") }
        return backend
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
    fun `single speak with a refusing local delegate reports SILENT`() {
        val delegate = RecordingTtsEngine()
        delegate.speakResult = false
        val backend = failingBackend()
        val router = router(delegate, backend)
        assertTrue(router.speak("A sentence nobody ends up speaking aloud."))
        awaitTrue { failures.isNotEmpty() }
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.SILENT, failures.single().outcome)
        assertFalse(failures.single().spokenOffline)
    }

    @Test
    fun `single speak synthesis timeout is spoken offline and reported once`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            delay(5_000)
            TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val router = router(delegate, backend, synthTimeoutMs = 600)
        val text = "This utterance only finishes through the local voice."
        assertTrue(router.speak(text))
        awaitTrue { delegate.speakTexts.isNotEmpty() }
        awaitTrue { failures.isNotEmpty() }
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(listOf(text), delegate.speakTexts.toList())
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertTrue(failures.single().cause?.message.orEmpty().contains("deadline"))
    }

    @Test
    fun `queue fallback with an unready local voice stays silent and reports SILENT`() {
        val delegate = RecordingTtsEngine()
        delegate.ready = false
        val backend = failingBackend()
        val router = router(delegate, backend)
        awaitPlayed(
            queueOf(router, "First message nobody speaks.", "Second message also silent."),
        )
        assertEquals("only the first message was attempted online", 2, backend.synthesizeCalls)
        assertTrue(delegate.createdQueues.isEmpty())
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.SILENT, failures.single().outcome)
    }

    @Test
    fun `queue fallback when the local queue cannot start reports SILENT`() {
        val delegate = RecordingTtsEngine()
        delegate.queueUnavailable = true
        val backend = failingBackend()
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "A reply with nowhere local to go at all."))
        assertTrue(delegate.createdQueues.isEmpty())
        assertEquals(OnlineTtsFailureOutcome.SILENT, failures.single().outcome)
    }

    @Test
    fun `a message failing after an earlier one played hands only the remainder local`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (text.startsWith("Second")) throw IOException("second message broke")
            TtsPcm(floatArrayOf(0.3f), 24_000)
        }
        val router = router(delegate, backend)
        awaitPlayed(
            queueOf(router, "First message plays online fully.", "Second message must go local now."),
        )
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(
            listOf("Second message must go local now."),
            delegate.createdQueues.single().enqueued.toList(),
        )
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
    }

    @Test
    fun `stop after the queue fell back rejects further sentences`() {
        val delegate = RecordingTtsEngine()
        val backend = failingBackend()
        val router = router(delegate, backend)
        val queue = router.startQueue()!!
        queue.enqueue("Message that falls back to the local voice.")
        queue.endMessage()
        awaitTrue { failures.isNotEmpty() }
        router.stop()
        assertFalse(queue.enqueue("Late sentence after the stop."))
        queue.finish()
        awaitPlayed(queue)
        assertEquals(1, failures.size)
    }

    @Test
    fun `a new reply cuts the offline speech of the reply it replaces`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (text.startsWith("Local")) throw IOException("go local")
            TtsPcm(floatArrayOf(0.3f), 24_000)
        }
        val router = router(delegate, backend)
        val old = router.startQueue()!!
        old.enqueue("Local message one.")
        old.endMessage()
        awaitTrue { delegate.createdQueues.firstOrNull()?.enqueued?.isNotEmpty() == true }
        val fresh = queueOf(router, "Fresh reply plays online.")
        awaitPlayed(fresh)
        assertTrue("superseding a handed-off queue stops the delegate", delegate.stopCalls.get() >= 1)
        assertEquals(1, delegate.playPcmCalls.size)
    }

    @Test
    fun `a failed background precache at warmUp neither notifies nor speaks`() {
        val delegate = RecordingTtsEngine()
        val backend = failingBackend()
        val scope = ioTestScope()
        scopes += scope
        val router = router(delegate, backend, scope = scope, phrases = { listOf("Precached phrase.") })
        router.warmUp()
        awaitTrue { backend.synthTexts.isNotEmpty() }
        awaitIdle(scope)
        assertTrue(failures.isEmpty())
        assertTrue(delegate.speakTexts.isEmpty())
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertEquals(1, delegate.warmUpCalls.get())
    }
}
