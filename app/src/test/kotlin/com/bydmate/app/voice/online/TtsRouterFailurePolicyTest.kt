package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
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

/** D9 whole-message failure policy: one full-text request per message; an unheard failure is
 *  retried once on the same provider (never for a Google setup error) and then handed whole
 *  to the local voice; a heard failure aborts the remainder, reports PARTIAL exactly once and
 *  never retries or falls back; stop/supersede never reports. */
@Suppress("TooManyFunctions") // one test per distinct D9 failure branch
class TtsRouterFailurePolicyTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        source: String = backend.id,
    ): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { source },
            scope = scope,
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
    fun `unary queue sends the full message text in one request and plays it`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        val text = "First sentence of the answer. Second sentence follows here."
        awaitPlayed(queueOf(router, text))
        assertEquals(listOf(text), backend.synthTexts.toList())
        assertEquals(1, delegate.playPcmCalls.size)
        assertEquals(1, backend.bindGenders.size)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `streaming queue sends the full message in one request and plays every chunk`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            sink.onChunk(SpeechChunk(request.messageId, 1, floatArrayOf(2f, 3f), 24_000))
        }
        val router = router(delegate, backend)
        val text = "Streaming answer with two complete sentences inside it."
        awaitPlayed(queueOf(router, text))
        assertEquals(listOf(text), backend.streamRequests.map { it.text })
        assertEquals(listOf(0), backend.streamRequests.map { it.messageId })
        assertEquals(listOf(1f, 2f, 3f), delegate.streamCalls.single().first)
        assertEquals(24_000, delegate.streamCalls.single().second)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `unary unheard failure is retried once on the same provider and can still succeed`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { text ->
            if (backend.synthTexts.size == 1) throw IOException("transient failure")
            TtsPcm(floatArrayOf(0.5f), 24_000)
        }
        val router = router(delegate, backend)
        val text = "Retry me once please, this is a complete reply."
        awaitPlayed(queueOf(router, text))
        assertEquals(listOf(text, text), backend.synthTexts.toList())
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue("no local fallback after a successful retry", delegate.createdQueues.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `unary failure twice hands the whole message to the local queue once`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("provider down") }
        val router = router(delegate, backend)
        val text = "This whole reply must be spoken by the local voice."
        awaitPlayed(queueOf(router, text))
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(1, backend.bindGenders.size)
        val local = delegate.createdQueues.single()
        assertEquals(listOf(text), local.enqueued.toList())
        assertTrue(local.finished)
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertEquals("provider down", failures.single().cause?.message)
    }

    @Test
    fun `google setup failure is never retried and goes straight to local`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw GoogleSetupException(GoogleSetupReason.SERVICE_DISABLED, 403) }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Set up the API first, then this can be spoken online."))
        assertEquals(1, backend.synthesizeCalls)
        assertEquals(1, delegate.createdQueues.size)
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertEquals(OnlineTtsFailureKind.GOOGLE_API_DISABLED, failures.single().kind())
    }

    @Test
    fun `bind failure goes straight to local with no synthesis attempt and no retry`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.bindFailure = IOException("connection not configured")
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "No connection is configured for the online voice here."))
        assertEquals(0, backend.synthesizeCalls)
        assertEquals(0, backend.streamCalls)
        assertEquals(1, delegate.createdQueues.size)
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertEquals("gemini", failures.single().backendId)
    }

    @Test
    fun `streaming failure before any chunk is retried once and can still succeed`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            if (backend.streamRequests.size == 1) throw IOException("stream broke early")
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(4f), 24_000))
        }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "The first stream attempt fails before any audio arrives."))
        assertEquals(2, backend.streamCalls)
        assertEquals(listOf(4f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
        assertTrue(delegate.createdQueues.isEmpty())
    }

    @Test
    fun `streaming failure twice before audio hands the whole message local`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { _, _ -> throw IOException("no audio ever") }
        val router = router(delegate, backend)
        val text = "Nothing online was ever heard of this complete answer."
        awaitPlayed(queueOf(router, text))
        assertEquals(2, backend.streamCalls)
        assertEquals(listOf(text), delegate.createdQueues.single().enqueued.toList())
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
    }

    @Test
    fun `heard mid-stream failure reports PARTIAL once drops buffered audio and skips retry`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        delegate.streamGate = CountDownLatch(1)
        delegate.gateWaitsForQueueEnd = true
        // BUG-041: the producer must not fail until the pump has taken (and reported) the
        // first chunk. Without this latch the stream can die before the first chunk is
        // heard under load, and the router then correctly treats it as an unheard
        // failure and retries — an extra First request that is scheduling, not behavior.
        val firstChunkHeard = CountDownLatch(1)
        backend.streamBehavior = { request, sink ->
            if (request.text.startsWith("First")) {
                sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
                firstChunkHeard.await(10, TimeUnit.SECONDS)
                repeat(5) { index ->
                    sink.onChunk(SpeechChunk(request.messageId, index + 1, floatArrayOf(2f), 24_000))
                }
                throw IOException("stream died mid-answer")
            }
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(9f), 24_000))
        }
        val router = router(delegate, backend)
        val queue = queueOf(
            router,
            "First message is cut in the middle of the answer.",
            "Second message still plays independently online.",
        )
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        firstChunkHeard.countDown()
        awaitPlayed(queue)
        // Settle every launched child before counting requests, so a late retry launched
        // by a still-running pump coroutine cannot arrive after the assertions below
        // and hide a real extra request (BUG-041).
        awaitIdle(scopes.last())
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.PARTIAL, failures.single().outcome)
        assertEquals("stream died mid-answer", failures.single().cause?.message)
        assertEquals("first message streamed once, never retried", 1, backend.streamRequests.count {
            it.text.startsWith("First")
        })
        assertTrue("no local fallback after heard audio", delegate.createdQueues.isEmpty())
        assertTrue("no local single speech after heard audio", delegate.speakTexts.isEmpty())
        assertEquals("buffered chunks behind the heard chunk were dropped", listOf(1f), delegate.streamCalls[0].first)
        assertTrue(
            "the next message still played online",
            delegate.streamCalls.any { call -> call.first == listOf(9f) },
        )
    }

    @Test
    fun `a prefetched session failing before activation is unheard retried then local never partial`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = FakeOnlineTtsBackend()
        val prefetchAttempted = CountDownLatch(1)
        backend.streamBehavior = { request, sink ->
            if (request.messageId == 0) {
                sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            } else {
                prefetchAttempted.countDown()
                throw IOException("prefetch broke")
            }
        }
        val router = router(delegate, backend)
        val queue = queueOf(
            router,
            "First message plays while the second prefetches.",
            "Second message fails during prefetch.",
        )
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        awaitTrue { prefetchAttempted.count == 0L }
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        assertEquals(1, failures.size)
        assertEquals(
            "a prefetch failure is unheard, never PARTIAL",
            OnlineTtsFailureOutcome.LOCAL,
            failures.single().outcome,
        )
        assertEquals(
            "second message: prefetched attempt plus one fresh retry",
            2,
            backend.streamRequests.count { it.messageId == 1 },
        )
        assertEquals(
            listOf("Second message fails during prefetch."),
            delegate.createdQueues.single().enqueued.toList(),
        )
        assertEquals("only the first message and the pause were played", 2, delegate.streamCalls.size)
        assertEquals(listOf(1f), delegate.streamCalls[0].first)
    }

    @Test
    fun `playback refusal after heard frames silences the rest without a report or retry`() {
        val delegate = RecordingTtsEngine()
        delegate.streamResult = false
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend)
        awaitPlayed(
            queueOf(router, "First message the device refuses to finish.", "Second stays silent too."),
        )
        assertEquals("only the refused message was played back", 1, delegate.streamCalls.size)
        assertTrue(delegate.createdQueues.isEmpty())
        assertTrue("a playback refusal is not an online failure", failures.isEmpty())
    }

    @Test
    fun `unary playback refusal silences without a report retry or fallback`() {
        val delegate = RecordingTtsEngine()
        delegate.playPcmResult = false
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Unary answer the output route refuses to play."))
        assertEquals(1, backend.synthesizeCalls)
        assertEquals(1, delegate.playPcmCalls.size)
        assertTrue(delegate.createdQueues.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `pump stall before the first frame is a retryable zero-delivery failure`() {
        val delegate = RecordingTtsEngine()
        delegate.reportProgress = false
        delegate.streamResult = false
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "The pump stalls before writing a single audible frame."))
        assertEquals("one attempt plus one retry", 2, backend.streamCalls)
        assertEquals(1, delegate.createdQueues.size)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertTrue(
            failures.single().cause?.message.orEmpty().contains("playback pump ended"),
        )
    }

    @Test
    fun `a chunk with a wrong message id fails the attempt and falls back after one retry`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId + 99, 0, floatArrayOf(1f), 24_000))
        }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Chunks claim to belong to a different message entirely."))
        assertEquals(2, backend.streamCalls)
        assertEquals(1, delegate.createdQueues.size)
        assertTrue(failures.single().cause?.message.orEmpty().contains("bad chunk header"))
    }

    @Test
    fun `stop during a hung stream cancels upstream and reports nothing`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            awaitCancellation()
        }
        val router = router(delegate, backend)
        val queue = queueOf(router, "A hung stream that the driver barges in on, stop now.")
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        router.stop()
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        awaitTrue { delegate.stopCalls.get() >= 1 }
        assertEquals(1, backend.streamCalls)
        assertTrue("cancellation never reports", failures.isEmpty())
        assertTrue(delegate.createdQueues.isEmpty())
    }

    @Test
    fun `single speak streams online as one request and fires the start callback once`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            sink.onChunk(SpeechChunk(request.messageId, 1, floatArrayOf(2f), 24_000))
        }
        val router = router(delegate, backend)
        val callbacks = Collections.synchronizedList(mutableListOf<Unit>())
        assertTrue(router.speak("Spoken once as one whole streaming message.") { callbacks += Unit })
        awaitTrue { delegate.streamCalls.isNotEmpty() }
        awaitTrue { callbacks.isNotEmpty() }
        assertEquals(1, backend.streamCalls)
        assertEquals(listOf(1f, 2f), delegate.streamCalls.single().first)
        assertEquals(1, callbacks.size)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `single speak failing twice falls back to delegate speak with the whole text`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("single provider down") }
        val router = router(delegate, backend)
        val text = "This single utterance must come from the local voice."
        val callbacks = Collections.synchronizedList(mutableListOf<Unit>())
        assertTrue(router.speak(text) { callbacks += Unit })
        awaitTrue { delegate.speakTexts.isNotEmpty() }
        awaitTrue { failures.isNotEmpty() }
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(listOf(text), delegate.speakTexts.toList())
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertEquals(1, callbacks.size)
    }

    @Test
    fun `preview heard failure reports PARTIAL once and never speaks locally`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        delegate.gateWaitsForQueueEnd = true
        val backend = FakeOnlineTtsBackend()
        val producerGate = CountDownLatch(1)
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(3f), 24_000))
            producerGate.await(10, TimeUnit.SECONDS)
            throw IOException("preview stream cut")
        }
        val router = router(delegate, backend)
        assertTrue(router.speakPreview("Preview text that is cut off midway through it."))
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        producerGate.countDown()
        awaitTrue { failures.isNotEmpty() }
        assertEquals(1, backend.streamCalls)
        assertEquals(OnlineTtsFailureOutcome.PARTIAL, failures.single().outcome)
        assertTrue(delegate.speakTexts.isEmpty())
    }

    @Test
    fun `queue fallback hands every remaining message local and reports exactly once`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("provider down for the reply") }
        val router = router(delegate, backend)
        awaitPlayed(
            queueOf(router, "First message of the failing reply.", "Second message also goes local."),
        )
        assertEquals(1, failures.size)
        val local = delegate.createdQueues.single()
        assertEquals(
            listOf("First message of the failing reply.", "Second message also goes local."),
            local.enqueued.toList(),
        )
        assertEquals("one boundary between the two handed-off messages", 1, local.boundaries.get())
        assertTrue(local.finished)
    }

    @Test
    fun `queue text is sanitized before the online request and before local fallback`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("force the local hand-off") }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "**Urgent** answer with [details](https://example.com) inside."))
        assertEquals("Urgent answer with details inside.", backend.synthTexts.first())
        assertEquals(listOf("Urgent answer with details inside."), delegate.createdQueues.single().enqueued.toList())
    }

    @Test
    fun `speakOffline passes the raw text to the delegate unchanged`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend)
        assertTrue(router.speakOffline("**Raw** markdown stays raw here."))
        assertEquals(listOf("**Raw** markdown stays raw here."), delegate.speakTexts.toList())
        assertEquals(0, backend.streamCalls + backend.synthesizeCalls)
    }

    @Test
    fun `text that sanitizes to blank falls back to the trimmed raw text`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "**"))
        assertEquals(listOf("**"), backend.synthTexts.toList())
    }

    @Test
    fun `selected language reaches the sanitizer unit expansion`() {
        // The unit token below is the kilowatt-hour abbreviation in Cyrillic, written with
        // unicode escapes: only the RU sanitizer path expands it, EN passes it through.
        val input = "Charge is 5 \u043a\u0412\u0442\u00b7\u0447 now."
        val enDelegate = RecordingTtsEngine()
        val enBackend = FakeOnlineTtsBackend(capabilities = null)
        val enScope = ioTestScope()
        scopes += enScope
        val enRouter = TtsRouter(
            delegate = enDelegate,
            backends = listOf(enBackend),
            selectedSource = { enBackend.id },
            selectedLanguage = { VoiceLanguage.EN },
            scope = enScope,
            onOnlineFailure = { failures += it },
        )
        awaitPlayed(queueOf(enRouter, input))
        assertEquals("EN must not expand RU units", listOf(input), enBackend.synthTexts.toList())
        val ruDelegate = RecordingTtsEngine()
        val ruBackend = FakeOnlineTtsBackend(capabilities = null)
        val ruScope = ioTestScope()
        scopes += ruScope
        val ruRouter = TtsRouter(
            delegate = ruDelegate,
            backends = listOf(ruBackend),
            selectedSource = { ruBackend.id },
            selectedLanguage = { VoiceLanguage.RU },
            scope = ruScope,
            onOnlineFailure = { failures += it },
        )
        awaitPlayed(queueOf(ruRouter, input))
        assertEquals(
            "RU expands the unit before synthesis",
            listOf("Charge is 5 \u043a\u0438\u043b\u043e\u0432\u0430\u0442\u0442-\u0447\u0430\u0441\u043e\u0432 now."),
            ruBackend.synthTexts.toList(),
        )
    }
}
