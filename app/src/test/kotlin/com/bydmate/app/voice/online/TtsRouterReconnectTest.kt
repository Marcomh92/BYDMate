package com.bydmate.app.voice.online

import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceJournal
import com.bydmate.app.voice.TtsEngine
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Whole-message successors of the old reconnect scenarios: a hung stream, a pending retry
 *  backoff and a superseded reply all stop cleanly and resurrect nothing, a long stream is
 *  never cut, queue backpressure plays every chunk, and heard state never leaks between
 *  messages (each stream gets a fresh progress observer). */
@Suppress("TooManyFunctions") // one test per surviving whole-message scenario
class TtsRouterReconnectTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    private val scheduler = TestCoroutineScheduler()
    private val virtualErrors: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val virtualScope = CoroutineScope(
        SupervisorJob() + StandardTestDispatcher(scheduler) +
            CoroutineExceptionHandler { _, t -> virtualErrors += t },
    )

    @After
    fun tearDown() {
        Trace.install(null)
        scopes.forEach { it.cancel() }
        virtualScope.cancel()
        assertTrue("router coroutines failed: $virtualErrors", virtualErrors.isEmpty())
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        scope: CoroutineScope = ioTestScope(),
    ): TtsRouter {
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            scope = scope,
            onOnlineFailure = { failures += it },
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
    fun `stop during a hung stream before any chunk cancels everything and resurrects nothing`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { _, _ -> awaitCancellation() }
        val router = router(delegate, backend)
        val queue = queueOf(router, "A stream that hangs before producing anything.")
        awaitTrue { backend.streamRequests.isNotEmpty() }
        router.stop()
        awaitPlayed(queue)
        awaitIdle(scopes.last())
        assertEquals(1, backend.streamCalls)
        assertTrue(delegate.streamCalls.isEmpty())
        assertTrue(delegate.createdQueues.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `stop during the retry backoff cancels the pending retry`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("first attempt fails") }
        val router = router(delegate, backend, scope = virtualScope)
        assertTrue(router.speak("Single utterance with a pending retry."))
        scheduler.runCurrent()
        assertEquals(1, backend.synthesizeCalls)
        router.stop()
        scheduler.advanceUntilIdle()
        assertEquals("the retry never ran", 1, backend.synthesizeCalls)
        assertTrue(delegate.playPcmCalls.isEmpty())
        assertTrue(delegate.speakTexts.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a playback refusal drops the prefetched next message without playing it`() {
        val delegate = RecordingTtsEngine()
        delegate.streamResult = false
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(
                SpeechChunk(
                    request.messageId, 0,
                    floatArrayOf((request.messageId + 1).toFloat()), 24_000,
                ),
            )
        }
        val router = router(delegate, backend)
        awaitPlayed(
            queueOf(router, "First message the device refuses.", "Prefetched second message."),
        )
        assertEquals(1, delegate.streamCalls.size)
        assertEquals(listOf(1f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
        assertTrue(delegate.createdQueues.isEmpty())
    }

    @Test
    fun `a newer reply cancels the previous online speech and reports nothing`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            val sample = if (request.text.startsWith("Old")) 1f else 9f
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(sample), 24_000))
        }
        val router = router(delegate, backend)
        val old = queueOf(router, "Old reply still playing.")
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        val fresh = queueOf(router, "Fresh reply replaces it.")
        delegate.streamGate?.countDown()
        awaitPlayed(fresh)
        awaitPlayed(old)
        assertTrue(delegate.stopCalls.get() >= 1)
        assertTrue(
            delegate.streamCalls.any { it.first == listOf(9f) },
        )
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a stream longer than the queue buffer plays every chunk through backpressure`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = FakeOnlineTtsBackend()
        val attempted = AtomicInteger(0)
        backend.streamBehavior = { request, sink ->
            repeat(70) { index ->
                attempted.incrementAndGet()
                sink.onChunk(SpeechChunk(request.messageId, index, floatArrayOf(index.toFloat()), 24_000))
            }
        }
        val router = router(delegate, backend)
        val queue = queueOf(router, "A long stream that fills the whole chunk buffer.")
        awaitTrue { attempted.get() >= 65 }
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        val played = delegate.streamCalls.single().first
        assertEquals(70, played.size)
        assertEquals(69f, played.last())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `heard state never leaks from one message stream into the next`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(
                SpeechChunk(
                    request.messageId, 0,
                    floatArrayOf((request.messageId + 1).toFloat()), 24_000,
                ),
            )
        }
        val router = router(delegate, backend)
        val queue = queueOf(router, "First message is heard online.", "Second message pump stalls.")
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        delegate.reportProgress = false
        delegate.streamGate?.countDown()
        awaitPlayed(queue)
        assertEquals(
            "second message retried then handed local, first never repeated",
            listOf("Second message pump stalls."),
            delegate.createdQueues.single().enqueued.toList(),
        )
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
    }

    @Test
    fun `a failed stream records first_audio_ms in the trace`() {
        val dir = tempFolder.newFolder()
        val journal = TraceJournal(File(dir, "trace.log"), Dispatchers.IO)
        Trace.install(journal)
        try {
            val delegate = RecordingTtsEngine()
            val backend = FakeOnlineTtsBackend()
            backend.streamBehavior = { request, sink ->
                sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
                delay(50)
                throw IOException("connection reset after first chunk")
            }
            val router = router(delegate, backend)
            awaitPlayed(queueOf(router, "Traced message cut after its first chunk."))
            awaitTrue {
                runBlocking { journal.lines() }.any {
                    it.contains(" tts ") && it.contains("first_audio_ms=")
                }
            }
            val lines = runBlocking { journal.lines() }
            val ttsLines = lines.filter { it.contains(" tts ") && it.contains("first_audio_ms=") }
            assertTrue("expected a tts trace line with first_audio_ms, got: $lines", ttsLines.isNotEmpty())
            ttsLines.forEach { line ->
                val firstAudioMs = traceField(line, "first_audio_ms")
                val totalMs = traceField(line, "ms")
                assertTrue("line has no first_audio_ms value: $line", firstAudioMs != null)
                assertTrue("line has no ms value: $line", totalMs != null)
                assertTrue("first audio can never be later than the attempt: $line", firstAudioMs!! <= totalMs!!)
                assertTrue("the traced attempt failed: $line", line.contains("ok=false"))
            }
        } finally {
            Trace.install(null)
            journal.close()
        }
    }

    private fun traceField(line: String, key: String): Long? =
        line.split(' ').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
            ?.trimEnd { !it.isDigit() && it != '-' }?.toLongOrNull()
}
