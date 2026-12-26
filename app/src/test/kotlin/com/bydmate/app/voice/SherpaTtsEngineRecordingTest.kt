package com.bydmate.app.voice

import android.media.AudioTrack
import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * C-5 (plan section 3.3): a voice message through [SherpaTtsEngine], directly and in a speech
 * queue, with a scripted decoder and track.
 *
 * Adversary angles: audio lost or reordered, "played" for audio that broke off or was taken
 * over, a decoder stream left open, a speaking flag left set (the microphone would stay shut),
 * a voice model needed for a recording, and a worker wedged by a broken one.
 */
class SherpaTtsEngineRecordingTest {

    private class FakeStream(
        vararg chunkValues: Float,
        override val isFailed: Boolean = false,
    ) : RecordingStream {
        override val sampleRate = RATE
        override val chunks: BlockingQueue<FloatArray> = LinkedBlockingQueue<FloatArray>().apply {
            chunkValues.forEach { value -> add(FloatArray(CHUNK) { value }) }
            add(FloatArray(0))
        }
        val closes = AtomicInteger()
        override fun close() {
            closes.incrementAndGet()
        }
    }

    /** A track whose writes land at once and move the head in lockstep. */
    private class ScriptedTrack {
        @Volatile private var head = 0L
        var writeLimit = Int.MAX_VALUE
        var onWrite: (() -> Unit)? = null
        val written: MutableList<Float> = Collections.synchronizedList(mutableListOf<Float>())
        val track: AudioTrack = mockk(relaxed = true)

        init {
            every { track.sampleRate } returns RATE
            every { track.playState } returns AudioTrack.PLAYSTATE_STOPPED
            every { track.write(any<FloatArray>(), any(), any(), any()) } answers {
                onWrite?.invoke()
                val count = minOf(thirdArg<Int>(), writeLimit)
                written.addAll(firstArg<FloatArray>().take(count))
                head += count
                count
            }
            every { track.playbackHeadPosition } answers { head.toInt() }
        }
    }

    private val script = ScriptedTrack()
    private val recording = VoiceRecording(byteArrayOf(1, 2, 3), "audio/ogg")

    @Before
    fun setUp() {
        // The stub clock stands still; the engine waits for earlier audio on it.
        val now = AtomicLong()
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { now.addAndGet(CLOCK_STEP_MS) }
    }

    @After
    fun tearDown() {
        unmockkStatic(SystemClock::class)
    }

    /** An engine with no voice model at all: a strict model manager fails on any use. */
    private fun engine(
        modelManager: TtsModelManager = mockk(),
        decoder: (VoiceRecording) -> RecordingStream?,
    ): SherpaTtsEngine {
        val engine = SherpaTtsEngine(modelManager, recordingDecoder = RecordingDecoder { decoder(it) })
        engine.primeAudibleStateForTest(track = script.track, speaking = false, pendingTargetFrames = -1L)
        return engine
    }

    private fun queueModels(): TtsModelManager = mockk(relaxed = true) {
        every { isReady(any()) } returns true
    }

    private fun expected(vararg values: Float): List<Float> = values.flatMap { value -> List(CHUNK) { value } }

    // --- playRecording ---

    @Test
    fun `the whole recording is played in order without a voice model and closed`() {
        val stream = FakeStream(0.1f, 0.2f, 0.3f)
        val engine = engine { stream }
        var starts = 0

        val result = engine.playRecording(recording) { starts++ }

        // Before anything else touches the worker: the caller may open the microphone now.
        assertFalse("released when playRecording returns", engine.speaking.value)
        assertEquals(RecordingPlayback.PLAYED, result)
        assertEquals(expected(0.1f, 0.2f, 0.3f), script.written.toList())
        assertEquals(1, starts)
        assertEquals(1, stream.closes.get())
        engine.awaitPlaybackDrained()
        assertFalse(engine.speaking.value)
        assertFalse(engine.audible())
    }

    @Test
    fun `data that yields no audio or a throwing decoder fails and the engine plays the next one`() {
        val decoders: List<Pair<String, () -> RecordingStream?>> = listOf(
            "no audio" to { null },
            "throwing decoder" to { throw IllegalStateException("broken data") },
        )
        decoders.forEach { (name, broken) ->
            var next: () -> RecordingStream? = broken
            val engine = engine { next() }
            var starts = 0

            assertEquals(name, RecordingPlayback.FAILED, engine.playRecording(recording) { starts++ })
            assertEquals(name, 0, starts)
            assertFalse(name, engine.speaking.value)

            val stream = FakeStream(0.4f)
            next = { stream }
            assertEquals(name, RecordingPlayback.PLAYED, engine.playRecording(recording))
        }
    }

    @Test
    fun `decoding that broke off is not reported as played`() {
        val stream = FakeStream(0.1f, isFailed = true)

        val result = engine { stream }.playRecording(recording)

        assertEquals(RecordingPlayback.FAILED, result)
        assertEquals(1, stream.closes.get())
    }

    @Test
    fun `an output that takes only part of the audio fails and closes the decoder`() {
        script.writeLimit = 100
        val stream = FakeStream(0.1f, 0.2f)

        val result = engine { stream }.playRecording(recording)

        assertEquals(RecordingPlayback.FAILED, result)
        assertEquals(1, stream.closes.get())
    }

    @Test
    fun `a stop during playback ends it as superseded and frees the decoder`() {
        val stream = FakeStream(0.1f, 0.2f, 0.3f)
        val engine = engine { stream }
        script.onWrite = { engine.stop() }

        val result = engine.playRecording(recording)

        assertEquals(RecordingPlayback.SUPERSEDED, result)
        engine.awaitPlaybackDrained()
        assertEquals(1, stream.closes.get())
        assertTrue("the rest is not written", script.written.size < 3 * CHUNK)
        assertFalse(engine.speaking.value)
        assertFalse(engine.audible())
    }

    // --- in a speech queue ---

    private class Events : TtsEngine.SpeechQueue.MessageListener {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        override fun onMessageAudioStart(id: Int) {
            log += "start $id"
        }
        override fun onMessageAudioEnd(id: Int) {
            log += "end $id"
        }
        override fun onMessageAudioFailed(id: Int) {
            log += "failed $id"
        }
        override fun onDrained() {
            log += "drained"
        }
    }

    private fun finishAndAwait(queue: TtsEngine.SpeechQueue) {
        queue.finish()
        runBlocking { withTimeout(AWAIT_MS) { queue.awaitPlayed() } }
    }

    @Test
    fun `a queued recording is heard as its message and releases the speaking flag`() {
        val engine = engine(queueModels()) { FakeStream(0.5f) }
        val queue = requireNotNull(engine.startQueue())
        val events = Events()
        var speechStarts = 0
        queue.setMessageListener(events)
        queue.setSpeechStartListener { speechStarts++ }

        assertTrue(queue.enqueueRecording(recording))
        finishAndAwait(queue)

        assertEquals(listOf("start 0", "end 0", "drained"), events.log.toList())
        assertEquals(1, speechStarts)
        assertEquals(expected(0.5f), script.written.toList())
        assertFalse("the microphone may open", engine.speaking.value)
        assertFalse(engine.audible())
    }

    @Test
    fun `a queued recording without audio is reported failed and the queue still drains`() {
        val engine = engine(queueModels()) { null }
        val queue = requireNotNull(engine.startQueue())
        val events = Events()
        queue.setMessageListener(events)

        queue.enqueueRecording(recording)
        finishAndAwait(queue)

        assertEquals(listOf("failed 0", "drained"), events.log.toList())
        assertFalse(engine.speaking.value)
    }

    @Test
    fun `stopping a queued recording delivers no further events and completes the queue`() {
        val stream = FakeStream(0.1f, 0.2f, 0.3f)
        val engine = engine(queueModels()) { stream }
        val queue = requireNotNull(engine.startQueue())
        val events = Events()
        queue.setMessageListener(events)
        script.onWrite = { engine.stop() }

        queue.enqueueRecording(recording)
        finishAndAwait(queue)

        assertTrue(events.log.toString(), "drained" !in events.log && "end 0" !in events.log)
        assertEquals(1, stream.closes.get())
        assertFalse(engine.speaking.value)
        assertFalse("a stopped queue takes nothing more", queue.enqueueRecording(recording))
    }

    private companion object {
        const val RATE = 8_000
        const val CHUNK = 3_000
        const val CLOCK_STEP_MS = 100L
        const val AWAIT_MS = 30_000L
    }
}
