package com.bydmate.app.voice.online

import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.diagnostics.TraceJournal
import com.bydmate.app.voice.StreamProgress
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins the live chunk streaming contract (A1, A2, A5, A6, A9): no whole-stream wall clock,
 * same-provider resume inside the clause bound, bounded retries before the local remainder,
 * instant stop/barge-in, per-stream progress, first-audio tracing, local fallback without a
 * key, and phrase identity.
 */
class TtsRouterReconnectTest {

    @get:Rule val tmp = TemporaryFolder()

    /** Drains one engine stream call, settles it with exactly what this call rendered. */
    private inner class ReconnectFakeEngine : TtsEngine {
        val streamCalls: MutableList<Pair<List<Float>, Int>> = Collections.synchronizedList(mutableListOf())
        val streamProgress: MutableList<StreamProgress?> = Collections.synchronizedList(mutableListOf())
        val playPcmCalls: MutableList<Pair<FloatArray, Int>> = Collections.synchronizedList(mutableListOf())
        val offlineEnqueued: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var offlineFinished = false
        @Volatile var stopCalls = 0
        @Volatile var streamPlayable = true
        /** Pins the settled-vs-delivered distinction: when set, the fake reports these
         *  settled frames instead of the delivered count, like a track head that lags
         *  buffered-but-unplayed chunks. */
        @Volatile var settleOverride: Long? = null
        /** Immediate device refusal: report the stream as not played without draining it,
         *  like a dead audio route. Still settles exactly once, with nothing rendered. */
        @Volatile var refuseImmediately = false
        @Volatile private var released = false
        override fun isReady() = true
        override fun speak(text: String) = true
        override fun stop() {
            stopCalls++
            released = true
        }
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
            playPcmCalls += samples to sampleRate
            return true
        }
        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean =
            throw AssertionError("streaming must carry a progress observer")

        override fun playPcmStream(
            chunks: BlockingQueue<FloatArray>,
            sampleRate: Int,
            progress: StreamProgress?,
        ): Boolean {
            streamProgress += progress
            if (refuseImmediately) {
                streamCalls += emptyList<Float>() to sampleRate
                progress?.onPlaybackSettled(0)
                return false
            }
            val got = mutableListOf<Float>()
            // No break/continue: the loop condition alone ends the drain, so a resurrected
            // chunk after stop() cannot slip past a jump.
            var done = released // the drain starts open; stop() closes it via released
            while (!done) {
                val chunk = chunks.poll(250, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    if (chunk.isEmpty()) done = true else got += chunk.toList()
                }
                done = done || released
            }
            streamCalls += got to sampleRate
            // The real engine settles what the track head rendered, which lags the delivered
            // chunks; tests pin the distinction by settling less than delivered.
            progress?.onPlaybackSettled(settleOverride ?: got.size.toLong())
            return streamPlayable && got.isNotEmpty()
        }
        override fun startQueue(): TtsEngine.SpeechQueue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String): Boolean {
                offlineEnqueued += text
                return true
            }
            override fun finish() { offlineFinished = true }
            override suspend fun awaitPlayed() = Unit
        }
    }

    /** Scripted streaming backend: every clause request runs [behavior] with its call index.
     *  [unary] scripts the whole-sentence path (used by single speaks); unset it throws, like an
     *  unscripted transport. */
    private class ScriptBackend(
        val capabilities: StreamCapabilities? = StreamCapabilities(24_000, wordAlignment = false),
        val unary: (suspend (String) -> TtsPcm)? = null,
        val behavior: suspend (callIndex: Int, request: SpeechRequest, sink: SpeechChunkSink) -> Unit = { _, _, _ -> },
    ) : OnlineTtsBackend {
        override val id = "gemini"
        val requests: MutableList<SpeechRequest> = Collections.synchronizedList(mutableListOf())
        val calls = AtomicInteger(0)
        val unaryCalls = AtomicInteger(0)
        @Volatile var configuredValue = true
        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            unaryCalls.incrementAndGet()
            return unary?.invoke(text) ?: throw IOException("unary not scripted")
        }
        override suspend fun configured() = configuredValue
        override suspend fun streamCapabilities(): StreamCapabilities? = capabilities
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            requests += request
            behavior(calls.getAndIncrement(), request, sink)
        }
    }

    private fun chunk(value: Int, size: Int = 240) = FloatArray(size) { value.toFloat() }

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    private fun router(
        delegate: TtsEngine,
        backend: OnlineTtsBackend,
        scope: CoroutineScope,
        synthTimeoutMs: Long = TtsTimeouts.UNARY_MS,
        phraseDir: File? = null,
    ) = TtsRouter(
        delegate = delegate,
        backends = listOf(backend),
        selectedSource = { backend.id },
        scope = scope,
        synthTimeoutMs = synthTimeoutMs,
        phraseDir = phraseDir,
        onOnlineFailure = { failures += it },
    )

    private fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
        throw AssertionError("awaitTrue timed out after ${deadlineMs}ms")
    }

    private fun awaitIdle(scope: CoroutineScope) = runBlocking {
        withTimeout(15_000) { scope.coroutineContext.job.children.toList().joinAll() }
    }

    private fun playReply(r: TtsRouter, vararg texts: String) {
        val queue = r.startQueue()!!
        texts.forEach { queue.enqueue(it) }
        queue.finish()
        runBlocking { withTimeout(15_000) { queue.awaitPlayed() } }
    }

    /** Numeric trace field on a `area what key=value ...` line, or null when absent. */
    private fun traceField(line: String, key: String): Long? =
        line.split(' ').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.toLongOrNull()

    @After fun tearDown() {
        Trace.install(null)
    }

    // 1 — A1: the streaming path never consults the unary wall-clock cap.
    @Test
    fun `a multi-chunk stream slower than the unary cap is never cut`() {
        val delegate = ReconnectFakeEngine()
        val backend = ScriptBackend { _, request, sink ->
            repeat(4) { i ->
                delay(100)
                sink.onChunk(SpeechChunk(request.clauseId, i, chunk(i), 24_000))
            }
        }
        val scope = testScope()
        // 400 ms of audio per clause against a 150 ms unary budget: a wall clock would cut it.
        playReply(
            router(delegate, backend, scope, synthTimeoutMs = 150),
            "Eerste lange zin voor de test. Tweede lange zin voor de test. Derde lange zin voor de test.",
        )
        awaitIdle(scope)
        assertEquals(3, backend.calls.get())
        assertEquals("no chunk may be dropped", 12, delegate.streamCalls.sumOf { it.first.size / 240 })
        assertTrue(failures.isEmpty())
        delegate.streamCalls.forEach { assertEquals(24_000, it.second) }
    }

    // 2 — A5: a mid-stream disconnect resumes on the same provider; nothing is skipped and at
    // most one clause repeats.
    @Test
    fun `a disconnect mid-stream resumes on the same provider inside the clause bound`() {
        val delegate = ReconnectFakeEngine()
        val backend = ScriptBackend { call, request, sink ->
            if (call == 0) {
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(0), 24_000))
                sink.onChunk(SpeechChunk(request.clauseId, 1, chunk(1), 24_000))
                throw IOException("connection reset")
            }
            repeat(5) { i -> sink.onChunk(SpeechChunk(request.clauseId, i, chunk(i), 24_000)) }
        }
        val scope = testScope()
        playReply(router(delegate, backend, scope), "Eerste lange zin voor de test.")
        awaitIdle(scope)
        assertEquals("same provider re-issues the clause", 2, backend.calls.get())
        assertEquals(backend.requests[0].text, backend.requests[1].text)
        assertEquals(backend.requests[0].clauseId, backend.requests[1].clauseId)
        assertEquals("playback continues on the engine stream", 2, delegate.streamCalls.size)
        delegate.streamCalls.forEach { assertEquals(24_000, it.second) }
        val played = delegate.streamCalls.flatMap { it.first }
        val firstPart = List(240) { 0f } + List(240) { 1f }
        val resumed = (0..4).flatMap { i -> List(240) { i.toFloat() } }
        assertEquals(firstPart + resumed, played)
        assertTrue("a successful resume reports no online failure", failures.isEmpty())
    }

    // 2b — contract check: with word timings and settled frames the resume should narrow to
    // the first unheard word instead of repeating the whole clause.
    @Test
    fun `a heard disconnect with word timings resumes from the first unheard word`() {
        // Regression test for fixed BUG-005 (see known_issues/fixed/): settled frames
        // plus word timings narrow the resume to the first unheard word.
        val delegate = ReconnectFakeEngine()
        val clause = "Eerste lange zin voor de test."
        val timings = listOf(
            WordTiming(charIndex = 0, startMs = 0, endMs = 10),
            WordTiming(charIndex = 7, startMs = 10, endMs = 30),
            WordTiming(charIndex = 13, startMs = 30, endMs = 50),
        )
        val backend = ScriptBackend { call, request, sink ->
            if (call == 0) {
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(0), 24_000, timings))
                throw IOException("connection reset")
            }
            sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(1), 24_000, timings))
        }
        val scope = testScope()
        playReply(router(delegate, backend, scope), clause)
        awaitIdle(scope)
        assertEquals(2, backend.calls.get())
        // 240 frames at 24 kHz sounded before the cut: only word 0 (0-10 ms) was
        // heard; the resume narrows to the first unheard word, "lange ...".
        assertEquals(clause.substring(7), backend.requests[1].text)
    }

    // 2c — the settled-vs-delivered distinction: buffered-but-unplayed frames must not
    // move the resume point past the first unheard word.
    @Test
    fun `a resume uses settled frames, not delivered frames, with word timings`() {
        val delegate = ReconnectFakeEngine().apply { settleOverride = 240L }
        val clause = "Eerste lange zin voor de test."
        val timings = listOf(
            WordTiming(charIndex = 0, startMs = 0, endMs = 10),
            WordTiming(charIndex = 7, startMs = 10, endMs = 30),
            WordTiming(charIndex = 13, startMs = 30, endMs = 50),
        )
        val backend = ScriptBackend { call, request, sink ->
            if (call == 0) {
                // Two chunks delivered (480 frames, 20 ms) but only the first settled
                // (240 frames, 10 ms): the second chunk is still buffered in the track.
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(0), 24_000, timings))
                sink.onChunk(SpeechChunk(request.clauseId, 1, chunk(1), 24_000, timings))
                throw IOException("connection reset")
            }
            sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(2), 24_000, timings))
        }
        val scope = testScope()
        playReply(router(delegate, backend, scope), clause)
        awaitIdle(scope)
        assertEquals(2, backend.calls.get())
        // Settled 240 frames = 10 ms: only word 0 was heard, so the resume starts at the
        // first unheard word. Delivered 480 frames = 20 ms would wrongly skip to word 2.
        assertEquals(clause.substring(7), backend.requests[1].text)
        assertTrue(backend.requests[1].text.startsWith("lange"))
    }

    // 3 — A5: two reconnects per clause and three per reply, then the exact remainder goes local.
    @Test
    fun `a clause that keeps failing after audio goes local after its second reconnect`() {
        val delegate = ReconnectFakeEngine()
        val backend = ScriptBackend { _, request, sink ->
            sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(9), 24_000))
            throw IOException("connection reset")
        }
        val scope = testScope()
        playReply(
            router(delegate, backend, scope),
            "Eerste lange zin voor de test. Tweede lange zin voor de test.",
        )
        awaitIdle(scope)
        // The failing clause is re-issued exactly three times (initial try plus two
        // reconnects); the next clause is prefetched at most once and never replayed.
        assertEquals("two reconnects, then local", 3, backend.requests.count { it.text.startsWith("Eerste") })
        assertTrue(
            "the next clause is prefetched at most once",
            backend.requests.count { it.text.startsWith("Tweede") } <= 1,
        )
        assertEquals(
            listOf("Eerste lange zin voor de test.", "Tweede lange zin voor de test."),
            delegate.offlineEnqueued.toList(),
        )
        assertTrue(delegate.offlineFinished)
        assertEquals(1, failures.size)
        assertTrue(failures[0].spokenOffline)
        assertEquals(3, delegate.streamCalls.size)
    }

    // 4 — A5: the prefetch hands its claimed clause to the local queue after the bounds.
    @Test
    fun `a prefetched clause is handed to local speech instead of being dropped`() {
        val delegate = ReconnectFakeEngine()
        val prefetchGate = CompletableDeferred<Unit>()
        // The first clause sounds audio before every cut, so each failure is heard and the
        // retry budget runs to LOCAL; the prefetched second clause stays gated until the
        // handoff cancels it.
        val backend = ScriptBackend { _, request, sink ->
            if (request.text.startsWith("Eerste")) {
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(9), 24_000))
                throw IOException("connection reset")
            }
            prefetchGate.await()
            sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(3), 24_000))
        }
        val scope = testScope()
        playReply(
            router(delegate, backend, scope),
            "Eerste lange zin voor de test. Tweede lange zin voor de test.",
        )
        awaitIdle(scope)
        // The first clause exhausted its budget (free retry + two reconnects); the prefetched
        // second clause must still be spoken exactly once, locally.
        assertEquals(
            listOf("Eerste lange zin voor de test.", "Tweede lange zin voor de test."),
            delegate.offlineEnqueued.toList(),
        )
        assertEquals(1, failures.size)
    }

    // 5 — A6: stop() cancels an in-flight stream and its reconnect instantly; nothing resurrects.
    @Test
    fun `stop during a hung stream cancels everything and resurrects nothing`() {
        val delegate = ReconnectFakeEngine()
        val gate = CompletableDeferred<Unit>()
        var backendCancelled = false
        val backend = ScriptBackend { _, _, _ ->
            try {
                gate.await()
            } catch (e: Exception) {
                backendCancelled = true
                throw e
            }
        }
        val scope = testScope()
        val r = router(delegate, backend, scope)
        val queue = r.startQueue()!!
        queue.enqueue("Eerste lange stilstaande zin.")
        queue.finish()
        awaitTrue { backend.calls.get() == 1 }
        r.stop()
        awaitTrue { delegate.stopCalls >= 1 }
        // The late backend answer must not play after the stop.
        gate.complete(Unit)
        Thread.sleep(500)
        assertTrue("backend stream was cancelled", backendCancelled)
        assertTrue("no offline fallback after a user stop", delegate.offlineEnqueued.isEmpty())
        assertTrue("no online failure for a user stop", failures.isEmpty())
        assertFalse(queue.enqueue("nog een zin"))
    }

    // 5c — A6: stop() while a retry is pending cancels the reconnect; nothing resurrects.
    @Test
    fun `stop during a pending retry cancels the reconnect and resurrects nothing`() {
        val delegate = ReconnectFakeEngine()
        val gate = CompletableDeferred<Unit>()
        val backend = ScriptBackend { call, request, sink ->
            if (call == 0) {
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(3), 24_000))
                throw IOException("connection reset")
            }
            // The retry hangs here: stop() must cancel it even though the backend never answers.
            gate.await()
            sink.onChunk(SpeechChunk(request.clauseId, 1, chunk(4), 24_000))
        }
        val scope = testScope()
        val r = router(delegate, backend, scope)
        val queue = r.startQueue()!!
        queue.enqueue("Eerste lange stilstaande zin.")
        queue.finish()
        awaitTrue { backend.calls.get() == 1 }
        r.stop()
        // The late backend answer must not play after the stop.
        gate.complete(Unit)
        Thread.sleep(500)
        val streamCallsAfterStop = delegate.streamCalls.size
        Thread.sleep(500)
        assertTrue("no new playback after the stop", delegate.streamCalls.size == streamCallsAfterStop)
        assertTrue("no offline fallback after a user stop", delegate.offlineEnqueued.isEmpty())
        assertTrue("no online failure for a user stop", failures.isEmpty())
        assertTrue(delegate.stopCalls >= 1)
        assertFalse(queue.enqueue("nog een zin"))
    }

    // P1: the device refused playback while synthesis was still running — the router
    // cancels the clause job instead of waiting for it to finish into a dead track.
    @Test
    fun `a playback refusal while synthesis is still running cancels the clause and ends the reply`() {
        val delegate = ReconnectFakeEngine().apply { refuseImmediately = true }
        val gate = CompletableDeferred<Unit>() // synthesis never finishes on its own
        val synthesisCancelled = AtomicInteger(0)
        val backend = ScriptBackend { _, request, sink ->
            try {
                gate.await()
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(3), 24_000))
            } catch (e: CancellationException) {
                synthesisCancelled.incrementAndGet()
                throw e
            }
        }
        val scope = testScope()
        // Without the in-flight cancel the reply would hang on the gate past the timeout.
        playReply(router(delegate, backend, scope), "Eerste lange stilstaande zin.")
        awaitIdle(scope)
        // The cancel may land while synthesis is parked in the backend (counted above) or
        // before the lazy clause job first runs (nothing in flight to count: the backend was
        // never contacted). Either way the clause job is stopped and the reply ends instead
        // of hanging on the gate — a forgotten cancel would still fail via the playReply
        // timeout, and the pins below still hold in both interleavings.
        assertTrue(
            "the in-flight synthesis was stopped",
            synthesisCancelled.get() >= 1 || backend.calls.get() == 0,
        )
        assertEquals("a refused stream is attempted once, never retried", 1, delegate.streamCalls.size)
        // A device refusal is not a synthesis failure: nothing goes local and no online
        // failure is reported — the reply simply ends.
        assertTrue("no offline fallback on a device refusal", delegate.offlineEnqueued.isEmpty())
        assertTrue("no online failure on a device refusal", failures.isEmpty())
    }

    // 5b — A6: a newer reply supersedes the previous online speech; speak semantics hold.
    @Test
    fun `a newer reply cancels the previous online speech and speak semantics hold`() {
        val delegate = ReconnectFakeEngine()
        val firstGate = CompletableDeferred<Unit>()
        val cancelled = Collections.synchronizedList(mutableListOf<Int>())
        val backend = ScriptBackend(
            behavior = { _, request, sink ->
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(1), 24_000))
            },
            // Single speaks use the whole-sentence path: hold the first synthesis open so the
            // queued reply below must supersede it mid-flight.
            unary = {
                try {
                    firstGate.await()
                } catch (e: Exception) {
                    cancelled += 0
                    throw e
                }
                TtsPcm(floatArrayOf(0.1f), 24_000)
            },
        )
        val scope = testScope()
        val r = router(delegate, backend, scope)
        assertFalse(r.speak("   "))
        assertSame(delegate.speaking, r.speaking)
        assertTrue(r.speak("Eerste lange zin voor de test."))
        awaitTrue { backend.unaryCalls.get() == 1 }
        playReply(r, "Tweede lange zin voor de test.")
        awaitIdle(scope)
        assertEquals(listOf(0), cancelled.toList())
        assertEquals("the superseded single never played", 1, delegate.streamCalls.size)
        assertEquals(1, backend.calls.get())
        r.stop()
        assertTrue(delegate.stopCalls >= 1)
    }

    // 6 — A5: every engine stream call carries its own progress, so settled frames stay
    // stream-relative and cannot accumulate across clauses.
    @Test
    fun `every engine stream gets a fresh progress observer`() {
        val delegate = ReconnectFakeEngine()
        val backend = ScriptBackend { _, request, sink ->
            sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(0), 24_000))
        }
        val scope = testScope()
        playReply(
            router(delegate, backend, scope),
            "Eerste lange zin voor de test. Tweede lange zin voor de test.",
        )
        awaitIdle(scope)
        assertEquals(2, delegate.streamCalls.size)
        assertEquals(2, delegate.streamProgress.size)
        delegate.streamProgress.forEach { assertTrue("streaming must carry a progress", it != null) }
        assertNotSame(delegate.streamProgress[0], delegate.streamProgress[1])
    }

    // 7 — A2: a failed stream records first_audio_ms in Trace.
    @Test
    fun `a failed stream records first_audio_ms in the trace`() {
        val dir = tmp.newFolder()
        val journal = TraceJournal(File(dir, "trace.log"), Dispatchers.IO)
        Trace.install(journal)
        val delegate = ReconnectFakeEngine()
        // Audio sounds before every cut, so each failure is heard: the reply runs the full
        // retry budget to LOCAL, which records the failure and the first-audio trace.
        val backend = ScriptBackend { _, request, sink ->
            sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(9), 24_000))
            throw IOException("connection reset")
        }
        val scope = testScope()
        try {
            playReply(router(delegate, backend, scope), "Eerste lange zin voor de test.")
            awaitIdle(scope)
        } finally {
            assertTrue(journal.flushBlocking(5_000))
        }
        val lines = File(dir, "trace.log").readLines()
        // Stored lines carry an epoch-millis prefix before the padded area column, so match
        // the structured ` <area> tts ` infix instead of a line start: unrelated lines merely
        // mentioning tts must not satisfy this pin.
        val tts = lines.filter { it.contains(" ${TraceArea.NET.label} tts ") }
        assertTrue("expected a tts trace line, got: $lines", tts.isNotEmpty())
        tts.forEach { line ->
            val audioMs = traceField(line, "first_audio_ms")
            val totalMs = traceField(line, "ms")
            assertTrue("line has no first_audio_ms value: $line", audioMs != null)
            assertTrue("line has no ms value: $line", totalMs != null)
            // The failure cut a stream whose first chunk already sounded: first audio is
            // recorded, and it can never be later than the failed attempt itself. An
            // end-time recorded as first audio (audioMs == totalMs on a slow attempt)
            // would pass a presence check but fail this bound.
            assertTrue(
                "first_audio_ms=$audioMs after ms=$totalMs: $line",
                audioMs!! >= 0 && audioMs <= totalMs!!,
            )
            assertTrue("expected ok=false for the failed stream: $line", " ok=false" in line)
        }
        assertTrue(failures.isNotEmpty())
    }

    // 8 — A5: an unusable provider speaks the whole reply locally and reports once.
    // Intent: the same-provider budget (free retry + MAX_RECONNECTS_PER_CLAUSE within
    // MAX_TOTAL_RECONNECTS per reply) applies even when the provider is unusable, so the
    // offline hand-off waits for the full budget instead of short-circuiting. That is the
    // D-TTS-2 "local only after bounded retries" reading; if the owner ever wants an
    // unavailable provider to go local immediately, this 4-attempt pin is the test to change.
    @Test
    fun `an unconfigured streaming provider speaks the whole reply locally`() {
        val delegate = ReconnectFakeEngine()
        val synthCalls = AtomicInteger(0)
        val backend = object : OnlineTtsBackend {
            override val id = "gemini"
            override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
                synthCalls.incrementAndGet()
                throw IOException("Gemini TTS: connection not configured")
            }
            override suspend fun configured() = false
            override suspend fun streamCapabilities(): StreamCapabilities? = null
        }
        val scope = testScope()
        playReply(
            router(delegate, backend, scope),
            "Eerste lange zin voor de test. Tweede lange zin voor de test.",
        )
        awaitIdle(scope)
        assertEquals(
            listOf("Eerste lange zin voor de test.", "Tweede lange zin voor de test."),
            delegate.offlineEnqueued.toList(),
        )
        assertEquals("free retry plus the full reconnect budget", 4, synthCalls.get())
        assertEquals(1, failures.size)
        assertTrue(failures[0].spokenOffline)
        assertTrue(delegate.streamCalls.isEmpty())
    }

    // 9 — A9: phrase identity carries transport, locale, model, voice and format; a restarted
    // build reuses the current format instead of replaying stale audio.
    @Test
    fun `a stable voice caches the phrase and a restarted build reuses it`() {
        val dir = tmp.newFolder()
        val delegate = ReconnectFakeEngine()
        var identity = "elevenlabs|http|eleven_flash_v2_5|voice-a|pcm24000|nl"
        val backend = object : OnlineTtsBackend {
            override val id = "elevenlabs"
            val streams = AtomicInteger(0)
            override suspend fun synthesize(text: String, gender: TtsGender) =
                TtsPcm(floatArrayOf(0.1f), 24_000)
            override suspend fun configured() = true
            override suspend fun voiceIdentity(gender: TtsGender) = identity
            override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
            override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
                streams.incrementAndGet()
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(5), 24_000))
            }
        }
        val scope = testScope()
        val r = router(delegate, backend, scope, phraseDir = dir)
        // First speak fills the phrase cache tiers (memory and disk): one synthesis.
        playReply(r, "Klaar.")
        awaitIdle(scope)
        assertEquals(1, backend.streams.get())
        assertEquals(1, delegate.streamCalls.size)
        assertTrue("the first take populates the memory tier", r.phraseCacheSizeForTest() > 0)
        // A restart (fresh router and delegate, same disk) reuses the persisted take: a
        // stale format would be ignored and re-synthesized instead.
        val delegate2 = ReconnectFakeEngine()
        val scope2 = testScope()
        playReply(router(delegate2, backend, scope2, phraseDir = dir), "Klaar.")
        awaitIdle(scope2)
        assertEquals("a restarted build reuses the disk take", 1, backend.streams.get())
        assertEquals(1, delegate2.streamCalls.size)
        // The disk copy is wiped: a speak on the original router can only hit its memory tier.
        dir.listFiles()?.forEach { it.deleteRecursively() }
        playReply(r, "Klaar.")
        awaitIdle(scope)
        assertEquals("the memory tier serves the take without synthesis", 1, backend.streams.get())
        assertEquals(2, delegate.streamCalls.size)
        // A voice change re-synthesizes instead of replaying the old voice.
        identity = "elevenlabs|http|eleven_flash_v2_5|voice-b|pcm24000|nl"
        val delegate3 = ReconnectFakeEngine()
        val scope3 = testScope()
        playReply(router(delegate3, backend, scope3, phraseDir = dir), "Klaar.")
        awaitIdle(scope3)
        assertEquals(2, backend.streams.get())
        assertEquals(1, delegate3.streamCalls.size)
    }

    // 10 — A9: only a stable key is cached; a mid-stream voice flip still plays once uncached.
    @Test
    fun `a voice flipped mid-stream still plays once but is never cached`() {
        val dir = tmp.newFolder()
        val gate = CompletableDeferred<Unit>()
        var identity = "elevenlabs|http|eleven_flash_v2_5|voice-a|pcm24000|nl"
        val backend = object : OnlineTtsBackend {
            override val id = "elevenlabs"
            val streams = AtomicInteger(0)
            override suspend fun synthesize(text: String, gender: TtsGender) =
                TtsPcm(floatArrayOf(0.1f), 24_000)
            override suspend fun configured() = true
            override suspend fun voiceIdentity(gender: TtsGender) = identity
            override suspend fun streamCapabilities() = StreamCapabilities(24_000, wordAlignment = false)
            override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
                streams.incrementAndGet()
                sink.onChunk(SpeechChunk(request.clauseId, 0, chunk(6), 24_000))
                gate.await()
                sink.onChunk(SpeechChunk(request.clauseId, 1, chunk(7), 24_000))
            }
        }
        val delegate = ReconnectFakeEngine()
        val scope = testScope()
        val r = router(delegate, backend, scope, phraseDir = dir)
        val queue = r.startQueue()!!
        queue.enqueue("Klaar.")
        queue.finish()
        awaitTrue { backend.streams.get() == 1 }
        identity = "elevenlabs|http|eleven_flash_v2_5|voice-b|pcm24000|nl"
        gate.complete(Unit)
        runBlocking { withTimeout(15_000) { queue.awaitPlayed() } }
        awaitIdle(scope)
        assertEquals("the streamed audio still plays once", 1, delegate.streamCalls.size)
        assertTrue("nothing may be cached under either voice key", (dir.listFiles() ?: emptyArray()).isEmpty())
        assertEquals(0, r.phraseCacheSizeForTest())
        // And the next speak re-synthesizes instead of replaying the flipped take.
        playReply(r, "Klaar.")
        awaitIdle(scope)
        assertEquals(2, backend.streams.get())
    }
}
