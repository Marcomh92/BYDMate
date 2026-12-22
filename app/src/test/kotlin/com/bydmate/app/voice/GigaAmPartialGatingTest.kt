package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * U3/U5 engine partial gating: interim [ContinuousAsrEvent.Partial] events are emitted only
 * for a local CTC session with the live-transcription toggle on - never for cloud sessions,
 * Whisper, Canary or transducer (Parakeet) specs, and never with the toggle off.
 */
class GigaAmPartialGatingTest {

    private class SegmentVad(private val segmentAtFrame: Int = 16) : VadHandle {
        var frame = 0
        var closed = false
        private var pending = false
        override fun acceptWaveform(samples: FloatArray) {
            frame++
            pending = frame >= segmentAtFrame
        }
        override fun isSpeechDetected(): Boolean = true
        override fun empty(): Boolean = !pending
        override fun front(): FloatArray = FloatArray(segmentAtFrame * 1600) { 0.25f }
        override fun pop() { pending = false }
        override fun close() { closed = true }
    }

    private class SizeAwareRecognizer : RecognizerHandle {
        val decodedSizes = mutableListOf<Int>()
        override fun decode(samples: FloatArray): String {
            decodedSizes += samples.size
            return if (samples.size >= 16 * 1600) "final text" else "partial-${samples.size / 1600}"
        }
        override fun close() = Unit
    }

    private fun manager(spec: AsrModelSpec): GigaAmModelManager =
        mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.spec } returns spec
            every { it.isReady() } returns true
            every { it.isVadReady() } returns true
        }

    private fun pcmFrames(count: Int = 16) = flow {
        repeat(count) {
            emit(ShortArray(1600) { 1000 })
            yield()
        }
    }

    private suspend fun localEvents(
        spec: AsrModelSpec,
        partialsEnabled: () -> Boolean,
    ): Pair<List<ContinuousAsrEvent>, SizeAwareRecognizer> {
        val recognizer = SizeAwareRecognizer()
        val engine = GigaAmAsrEngine(
            modelManager = manager(spec),
            recognizerFactory = { recognizer },
            vadFactory = { SegmentVad() },
            preRollMs = 0,
            partialsEnabled = partialsEnabled,
        )
        return engine.transcribe(pcmFrames()).let { flow ->
            val events = mutableListOf<ContinuousAsrEvent>()
            flow.collect { events += it }
            events to recognizer
        }
    }

    @Test
    fun `local CTC session with live transcription on emits partials before the final utterance`() = runTest {
        val (events, recognizer) = localEvents(AsrModelSpec.GIGAAM_V4_RU_EN) { true }

        val partials = events.filterIsInstance<ContinuousAsrEvent.Partial>()
        assertTrue("expected at least one Partial, got $events", partials.isNotEmpty())
        assertEquals(listOf(ContinuousAsrEvent.Utterance("final text")), events.filterIsInstance<ContinuousAsrEvent.Utterance>())
        val partialIndex = events.indexOfFirst { it is ContinuousAsrEvent.Partial }
        val utteranceIndex = events.indexOfFirst { it is ContinuousAsrEvent.Utterance }
        assertTrue("partial must precede the final utterance", partialIndex in 0 until utteranceIndex)
        // Interim decodes ran on growing snapshots, then the final whole-segment decode.
        assertTrue(recognizer.decodedSizes.size >= 2)
        assertEquals(16 * 1600, recognizer.decodedSizes.last())
    }

    @Test
    fun `local CTC session with live transcription off emits no partials`() = runTest {
        val (events, recognizer) = localEvents(AsrModelSpec.GIGAAM_V4_RU_EN) { false }
        assertTrue(events.none { it is ContinuousAsrEvent.Partial })
        assertEquals(listOf(ContinuousAsrEvent.Utterance("final text")), events.filterIsInstance<ContinuousAsrEvent.Utterance>())
        assertEquals(listOf(16 * 1600), recognizer.decodedSizes)
    }

    @Test
    fun `whisper session never emits partials even with the toggle on`() = runTest {
        val (events, _) = localEvents(AsrModelSpec.WHISPER_TINY) { true }
        assertTrue(events.none { it is ContinuousAsrEvent.Partial })
        assertTrue(events.filterIsInstance<ContinuousAsrEvent.Utterance>().isNotEmpty())
    }

    @Test
    fun `canary session never emits partials even with the toggle on`() = runTest {
        val (events, _) = localEvents(AsrModelSpec.CANARY_ES) { true }
        assertTrue(events.none { it is ContinuousAsrEvent.Partial })
        assertTrue(events.filterIsInstance<ContinuousAsrEvent.Utterance>().isNotEmpty())
    }

    @Test
    fun `transducer session never emits partials even with the toggle on`() = runTest {
        val (events, _) = localEvents(AsrModelSpec.PARAKEET_TDT_V3) { true }
        assertTrue(events.none { it is ContinuousAsrEvent.Partial })
        assertTrue(events.filterIsInstance<ContinuousAsrEvent.Utterance>().isNotEmpty())
    }

    @Test
    fun `cloud session never emits partials even for a CTC spec with the toggle on`() = runTest {
        val recognizer = SizeAwareRecognizer()
        var cloudCalls = 0
        val engine = GigaAmAsrEngine(
            modelManager = manager(AsrModelSpec.GIGAAM_V4_RU_EN),
            recognizerFactory = { recognizer },
            vadFactory = { SegmentVad() },
            preRollMs = 0,
            cloudDecode = { cloudCalls++; Result.success("cloud final") },
            partialsEnabled = { true },
        )
        val events = mutableListOf<ContinuousAsrEvent>()
        engine.transcribe(pcmFrames()).collect { events += it }

        assertTrue(events.none { it is ContinuousAsrEvent.Partial })
        assertEquals(listOf(ContinuousAsrEvent.Utterance("cloud final")), events.filterIsInstance<ContinuousAsrEvent.Utterance>())
        assertEquals(1, cloudCalls)
        assertTrue("cloud mode must not run local decodes", recognizer.decodedSizes.isEmpty())
    }

    @Test
    fun `blank final segment clears partials instead of emitting an utterance`() = runTest {
        val recognizer = object : RecognizerHandle {
            override fun decode(samples: FloatArray): String =
                if (samples.size >= 16 * 1600) "" else "partial-${samples.size / 1600}"
            override fun close() = Unit
        }
        val engine = GigaAmAsrEngine(
            modelManager = manager(AsrModelSpec.GIGAAM_V4_RU_EN),
            recognizerFactory = { recognizer },
            vadFactory = { SegmentVad() },
            preRollMs = 0,
            partialsEnabled = { true },
        )
        val events = engine.transcribe(pcmFrames()).let { flow ->
            val collected = mutableListOf<ContinuousAsrEvent>()
            flow.collect { collected += it }
            collected
        }
        assertTrue(events.filterIsInstance<ContinuousAsrEvent.Partial>().isNotEmpty())
        assertTrue(events.none { it is ContinuousAsrEvent.Utterance })
        assertTrue(events.contains(ContinuousAsrEvent.PartialCleared))
    }

    @Test
    fun `final utterance is emitted while a partial decode is still gated and the stale partial is discarded`() = runBlocking {
        // The partial decode blocks on a latch (the recognizer seam is non-suspending, so a
        // real dispatcher thread is needed); the final decode must not wait for it.
        val partialStarted = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val recognizer = object : RecognizerHandle {
            override fun decode(samples: FloatArray): String {
                if (samples.size >= 16 * 1600) return "final text"
                partialStarted.countDown()
                gate.await(10, TimeUnit.SECONDS)
                return "stale partial text"
            }
            override fun close() = Unit
        }
        val engine = GigaAmAsrEngine(
            modelManager = manager(AsrModelSpec.GIGAAM_V4_RU_EN),
            recognizerFactory = { recognizer },
            vadFactory = { SegmentVad() },
            preRollMs = 0,
            partialsEnabled = { true },
        )
        val events = Channel<ContinuousAsrEvent>(Channel.UNLIMITED)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val job = scope.launch { engine.transcribe(pcmFrames()).collect { events.send(it) } }
        try {
            assertTrue("partial decode must start", partialStarted.await(5, TimeUnit.SECONDS))
            val beforeFinal = mutableListOf<ContinuousAsrEvent>()
            val utterance = withTimeout(5_000) {
                var found: ContinuousAsrEvent.Utterance? = null
                while (found == null) {
                    val event = events.receive()
                    if (event is ContinuousAsrEvent.Utterance) found = event else beforeFinal += event
                }
                found
            }
            assertEquals(ContinuousAsrEvent.Utterance("final text"), utterance)
            assertTrue("no partial may arrive while its decode is gated: $beforeFinal", beforeFinal.none { it is ContinuousAsrEvent.Partial })

            gate.countDown()
            withTimeout(5_000) { job.join() }
            val rest = buildList { while (true) add(events.tryReceive().getOrNull() ?: break) }
            assertTrue("the discarded stale partial must not arrive late: $rest", rest.none { it is ContinuousAsrEvent.Partial })
        } finally {
            gate.countDown()
            scope.cancel()
        }
    }
}
