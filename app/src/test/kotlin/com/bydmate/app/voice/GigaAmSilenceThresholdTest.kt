package com.bydmate.app.voice

import com.bydmate.app.diagnostics.TraceRecorder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.Executor

/**
 * Voice-speed U1 engine wiring: the road-noise quiet tail derived from the configured silence
 * threshold, and the warm-spare VAD rebuild when that threshold changes between sessions.
 * Driven entirely through fake RecognizerHandle/VadHandle seams -- the sherpa-onnx JNI
 * classes are never touched (mirrors GigaAmSegmenterTest).
 */
class GigaAmSilenceThresholdTest {

    @get:Rule val trace = TraceRecorder()

    private fun readyModelManager(): GigaAmModelManager =
        mockk<GigaAmModelManager>(relaxed = true).also { every { it.isReady() } returns true }

    // Silence forever, no queued segment -- enough for tests that only care which VAD
    // instances are built, reused or closed.
    private class FakeVadHandle(override val minSilenceMs: Int) : VadHandle {
        var closed = false

        override fun acceptWaveform(samples: FloatArray) = Unit
        override fun isSpeechDetected(): Boolean = false
        override fun empty(): Boolean = true
        override fun front(): FloatArray = FloatArray(0)
        override fun pop() = Unit
        override fun close() { closed = true }
    }

    private class FakeRecognizerHandle : RecognizerHandle {
        override fun decode(samples: FloatArray): String = ""
        override fun close() = Unit
    }

    /** Holds the background spare builds until the test runs them. */
    private class ManualExecutor : Executor {
        val pending = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { pending += command }
        fun runAll() {
            val jobs = pending.toList()
            pending.clear()
            jobs.forEach { it.run() }
        }
    }

    @Test
    fun `noise quiet tail clamps the configured threshold into 300 to 2000 ms`() {
        val cases = mapOf(
            -1 to 300L,
            0 to 300L,
            299 to 300L,
            300 to 300L,
            800 to 800L,
            2000 to 2000L,
            2001 to 2000L,
            10_000 to 2000L,
        )
        for ((threshold, expected) in cases) {
            assertEquals(
                "threshold $threshold",
                expected,
                GigaAmAsrEngine.noiseQuietTailMs(threshold),
            )
        }
    }

    private fun pcmFrame(rms: Short, size: Int = 1600): ShortArray =
        ShortArray(size) { if (it % 2 == 0) rms else (-rms).toShort() }

    /** Noisy-cabin VAD fake (mirrors YuanPlusFieldBugsTest 1b): stays in speech on road
     *  noise, records the frame index of every flush() so the quiet tail that triggers
     *  it is observable, and queues one segment per flush for the decode path. */
    private class FlushCountingVad : VadHandle {
        private val queued = ArrayDeque<FloatArray>()
        var frame = 0
        var flushCalls = 0
        var flushedAtFrame = -1
        var resetCalls = 0
        private var triggered = false

        override fun acceptWaveform(samples: FloatArray) {
            frame++
            if (frame >= 11) triggered = true
        }

        override fun isSpeechDetected(): Boolean = triggered
        override fun empty(): Boolean = queued.isEmpty()
        override fun front(): FloatArray = queued.first()
        override fun pop() { queued.removeFirst() }
        override fun flush() {
            flushCalls++
            flushedAtFrame = frame
            queued.addLast(FloatArray(1600) { 0.1f })
        }

        override fun reset() {
            resetCalls++
            triggered = false
        }

        override fun close() = Unit
    }

    private class HelloRecognizerHandle : RecognizerHandle {
        override fun decode(samples: FloatArray): String = if (samples.isEmpty()) "" else "hello"
        override fun close() = Unit
    }

    @Test
    fun `engine noisy cabin flush waits for the configured 1500 ms quiet tail not the 800 ms default`() = runTest {
        val vad = FlushCountingVad()
        val engine = GigaAmAsrEngine(
            modelManager = readyModelManager(),
            recognizerFactory = { HelloRecognizerHandle() },
            vadFactory = { vad },
            silenceThresholdMs = { 1500 },
        )
        // 100 ms frames (1600 samples at 16 kHz), mirroring YuanPlusFieldBugsTest 1b:
        val pcm = flow {
            repeat(12) { emit(pcmFrame(280)) } // noise floor (~280 RMS -> noisy cabin)
            repeat(6) { emit(pcmFrame(700)) } // 600 ms of loud speech (>= 400 ms phrase)
            repeat(15) { emit(pcmFrame(280)) } // back at the floor: quiet tail
        }

        val events = engine.transcribe(pcm).toList()

        // The 800 ms default would flush on tail frame 8 (frame 26); the configured
        // threshold derives a 1500 ms tail, so the flush lands on tail frame 15
        // (frame 12 + 6 + 15 = 33) -- and not one frame earlier at 1400 ms.
        assertEquals(
            "flush must wait for the full 1500 ms configured quiet tail",
            33,
            vad.flushedAtFrame,
        )
        assertEquals(1, vad.flushCalls)
        assertEquals(1, vad.resetCalls)
        assertEquals(
            listOf("hello"),
            events.filterIsInstance<ContinuousAsrEvent.Utterance>().map { it.text },
        )
    }

    @Test
    fun `a vad handle that does not override minSilenceMs reports the 800 ms engine default`() {
        val handle = object : VadHandle {
            override fun acceptWaveform(samples: FloatArray) = Unit
            override fun isSpeechDetected(): Boolean = false
            override fun empty(): Boolean = true
            override fun front(): FloatArray = FloatArray(0)
            override fun pop() = Unit
            override fun close() = Unit
        }

        assertEquals(GigaAmAsrEngine.VAD_MIN_SILENCE_MS, handle.minSilenceMs)
        assertEquals(800, handle.minSilenceMs)
    }

    private fun warmEngine(
        vads: MutableList<FakeVadHandle>,
        background: Executor,
        thresholdMs: () -> Int,
    ) = GigaAmAsrEngine(
        modelManager = readyModelManager(),
        recognizerFactory = { FakeRecognizerHandle() },
        // Mirrors the production seam: a real build stamps the VAD with the threshold
        // configured at construction time.
        vadFactory = { FakeVadHandle(thresholdMs()).also { vads += it } },
        warmVad = true,
        prewarmExecutor = background,
        silenceThresholdMs = thresholdMs,
    )

    @Test
    fun `warm spare built for the configured threshold is reused by the session`() = runTest {
        var thresholdMs = 800
        val vads = mutableListOf<FakeVadHandle>()
        val background = ManualExecutor()
        val engine = warmEngine(vads, background) { thresholdMs }
        engine.warmUp()
        val prebuilt = vads.single()
        assertEquals(800, prebuilt.minSilenceMs)
        assertTrue(engine.isWarm())

        engine.transcribe(flowOf(ShortArray(160))).collect {}

        // The session took the prebuilt VAD (no build on its own path) and closed it;
        // the next spare is only handed to the background.
        assertEquals(1, vads.size)
        assertTrue(prebuilt.closed)
        assertEquals(1, background.pending.size)
    }

    @Test
    fun `stale warm spare is closed and rebuilt when the configured threshold changes`() = runTest {
        var thresholdMs = 800
        val vads = mutableListOf<FakeVadHandle>()
        val engine = warmEngine(vads, ManualExecutor()) { thresholdMs }
        engine.warmUp()
        val stale = vads.single()

        thresholdMs = 1200
        assertFalse("a spare built for another threshold must not report warm", engine.isWarm())

        engine.transcribe(flowOf(ShortArray(160))).collect {}

        assertTrue("the stale spare is closed instead of reused", stale.closed)
        assertEquals(2, vads.size)
        val sessionVad = vads[1]
        assertEquals(1200, sessionVad.minSilenceMs)
        assertTrue("the session VAD is closed when the session ends", sessionVad.closed)
    }

    @Test
    fun `warmUp retires a stale spare and builds a replacement for the new threshold`() = runTest {
        var thresholdMs = 800
        val vads = mutableListOf<FakeVadHandle>()
        val engine = warmEngine(vads, ManualExecutor()) { thresholdMs }
        engine.warmUp()
        val stale = vads.single()

        thresholdMs = 1500
        engine.warmUp()

        assertTrue(stale.closed)
        assertEquals(2, vads.size)
        val replacement = vads[1]
        assertEquals(1500, replacement.minSilenceMs)
        assertFalse(replacement.closed)
        assertTrue(engine.isWarm())

        // The replacement serves the next session without another build.
        engine.transcribe(flowOf(ShortArray(160))).collect {}
        assertEquals(2, vads.size)
        assertTrue(replacement.closed)
    }
}
