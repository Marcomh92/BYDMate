package com.bydmate.app.voice

import android.media.AudioTrack
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the 3-arg [SherpaTtsEngine.playPcmStream] progress contract through the real worker
 *  path with a scripted track: cumulative onFramesWritten, exactly-once stream-relative
 *  settle, supersession settlement, and a throwing observer never aborting a healthy pump.
 *  The track is primed via [SherpaTtsEngine.primeAudibleStateForTest] and its rate is stubbed
 *  to the requested one, so the engine reuses it and no AudioTrack/JNI is ever constructed
 *  on the JVM (same seam pattern as [SherpaTtsEngineTest]).
 *
 *  U4 audio-started callback: covered here for `playPcm` (first-write notify, zero-write /
 *  stale-generation silence). The queued-speech inter-message-pause notify path is bound to
 *  the JNI synthesis worker (createTts fails on the JVM), so it is covered only by the router
 *  once-per-clause guard tests and device validation. */
class SherpaTtsEngineStreamProgressTest {

    /** A track whose writes land instantly and advance the head in lockstep. */
    private class ScriptedTrack(sampleRate: Int) {
        var headFrames = 0L
        /** Caps the frames a single write reports, to script a short write. */
        var writeLimit = Int.MAX_VALUE
        /** Extra head advance per write, to script a head that ran ahead of this stream. */
        var headExtraPerWrite = 0
        /** Runs inside every write, before the frame count lands (e.g. a mid-write stop()). */
        var onWrite: (() -> Unit)? = null
        val track: AudioTrack = mockk(relaxed = true)

        init {
            // Explicit `track.` receiver on every stub: the `sampleRate` constructor
            // parameter would otherwise shadow the mock's own member inside an
            // `every { }` block (outer declarations win over implicit receivers),
            // leaving the block with no recorded mock call.
            every { track.sampleRate } returns sampleRate
            every { track.playState } returns AudioTrack.PLAYSTATE_STOPPED
            every { track.write(any<FloatArray>(), any(), any(), any()) } answers {
                onWrite?.invoke()
                val size = thirdArg<Int>()
                val n = minOf(size, writeLimit)
                headFrames += n + headExtraPerWrite
                n
            }
            every { track.playbackHeadPosition } answers { headFrames.toInt() }
        }
    }

    private fun engineWithTrack(script: ScriptedTrack): SherpaTtsEngine {
        val engine = SherpaTtsEngine(mockk(relaxed = true))
        engine.primeAudibleStateForTest(track = script.track, speaking = false, pendingTargetFrames = -1L)
        return engine
    }

    private class RecordingProgress : StreamProgress {
        val written = mutableListOf<Long>()
        val settled = mutableListOf<Long>()
        var calls = 0
        override fun onFramesWritten(frames: Long) {
            calls++
            written += frames
        }

        override fun onPlaybackSettled(frames: Long) {
            calls++
            settled += frames
        }
    }

    private fun chunk(frames: Int, value: Float = 0.1f) = FloatArray(frames) { value }

    /** Three 3000-frame chunks at 8 kHz clear the 2400-frame preroll and drain instantly. */
    private fun fullStream(): LinkedBlockingQueue<FloatArray> =
        LinkedBlockingQueue<FloatArray>().apply {
            repeat(3) { add(chunk(3000, 0.1f + it)) }
            add(FloatArray(0))
        }

    @Test
    fun `progress sees cumulative frames and settles exactly once`() {
        val engine = engineWithTrack(ScriptedTrack(8000))
        val progress = RecordingProgress()
        assertTrue(engine.playPcmStream(fullStream(), 8000, progress))
        // One write per chunk once playing: the observer sees the running total each time.
        assertEquals(listOf(3000L, 6000L, 9000L), progress.written.toList())
        // Exactly one settlement, stream-relative: the whole call rendered.
        assertEquals(listOf(9000L), progress.settled.toList())
        // One callback per write plus exactly one settle: no duplicates from the exception
        // guards re-firing, no missing write.
        assertEquals(4, progress.calls)
    }

    @Test
    fun `the two-arg overload plays without a progress observer`() {
        assertTrue(engineWithTrack(ScriptedTrack(8000)).playPcmStream(fullStream(), 8000))
    }

    // U4: the first audible write of a playPcm call fires the audio-started callback
    // exactly once; a short/zero write and a throwing callback must not fire or break it.
    @Test
    fun `playPcm fires the audio-started callback once on the first written frames`() {
        val engine = engineWithTrack(ScriptedTrack(8000))
        var calls = 0

        assertTrue(engine.playPcm(chunk(8000), 8000) { calls++ })
        assertEquals(1, calls)
    }

    @Test
    fun `playPcm does not fire the callback when the track writes zero frames`() {
        val script = ScriptedTrack(8000).apply { writeLimit = 0 }
        val engine = engineWithTrack(script)
        var calls = 0

        assertFalse(engine.playPcm(chunk(8000), 8000) { calls++ })
        assertEquals(0, calls)
    }

    @Test
    fun `playPcm contains a throwing audio-started callback`() {
        val engine = engineWithTrack(ScriptedTrack(8000))

        assertTrue(engine.playPcm(chunk(8000), 8000) { error("listener boom") })
    }

    @Test
    fun `playPcm with empty samples fires no callback and returns false`() {
        val engine = engineWithTrack(ScriptedTrack(8000))
        var calls = 0

        assertFalse(engine.playPcm(FloatArray(0), 8000) { calls++ })
        assertEquals(0, calls)
    }

    // A stop() landing during the write supersedes the generation: the interrupted outcome
    // is still a deliberate-interruption success, but the stale write must not notify.
    @Test
    fun `playPcm does not fire the callback when superseded during the write`() {
        val script = ScriptedTrack(8000)
        val engine = engineWithTrack(script)
        script.onWrite = { engine.stop() }
        var calls = 0

        assertTrue(engine.playPcm(chunk(8000), 8000) { calls++ })
        assertEquals(0, calls)
    }

    @Test
    fun `a throwing progress observer does not abort a healthy pump`() {
        val engine = engineWithTrack(ScriptedTrack(8000))
        var calls = 0
        val progress = object : StreamProgress {
            override fun onFramesWritten(frames: Long) {
                calls++
                error("boom")
            }

            override fun onPlaybackSettled(frames: Long) {
                calls++
                error("boom")
            }
        }
        assertTrue("the pump must survive its observer", engine.playPcmStream(fullStream(), 8000, progress))
        assertTrue("writes kept flowing despite the throws", calls >= 2)
    }

    @Test
    fun `an early supersession settles the first stream exactly once`() {
        val script = ScriptedTrack(8000)
        val engine = engineWithTrack(script)
        val firstQueue = LinkedBlockingQueue<FloatArray>()
        firstQueue += chunk(1000) // below the 2400-frame preroll: buffered, never written
        val first = RecordingProgress()
        var firstResult: Boolean? = null
        val firstThread = thread { firstResult = engine.playPcmStream(firstQueue, 8000, first) }
        Thread.sleep(300) // let the worker block in its queue poll
        // Nothing was written before the bump: the head is still at the stream start.
        assertEquals(0L, script.headFrames)
        // The second stream bumps the generation: the first pump must end on its next poll.
        val second = RecordingProgress()
        assertTrue(engine.playPcmStream(fullStream(), 8000, second))
        firstThread.join(10_000)
        assertFalse("the superseded stream must return", firstThread.isAlive)
        assertEquals(true, firstResult)
        assertTrue("nothing was written before the bump", first.written.isEmpty())
        assertEquals(listOf(0L), first.settled.toList())
        // The winner settles its own rendered frames: one settle per stream call.
        assertEquals(listOf(9000L), second.settled.toList())
        assertEquals(4, second.calls)
    }

    @Test
    fun `a short write fails the stream but still settles exactly once`() {
        val engine = engineWithTrack(ScriptedTrack(8000).apply { writeLimit = 100 })
        val progress = RecordingProgress()
        // The first 3000-frame write reports 100: the pump stops and the call is a failure.
        assertFalse(engine.playPcmStream(fullStream(), 8000, progress))
        assertEquals(listOf(100L), progress.written.toList())
        // The settle reports what the head rendered (100), not what was requested.
        assertEquals(listOf(100L), progress.settled.toList())
        assertEquals(2, progress.calls)
    }

    @Test
    fun `a head that ran ahead of the writes is clamped to the written frames`() {
        // Models a shared track whose head moved for another reason: each write advances
        // the head 1000 frames past what this stream wrote.
        val engine = engineWithTrack(ScriptedTrack(8000).apply { headExtraPerWrite = 1000 })
        val progress = RecordingProgress()
        assertTrue(engine.playPcmStream(fullStream(), 8000, progress))
        assertEquals(listOf(3000L, 6000L, 9000L), progress.written.toList())
        // The head ran 3000 frames ahead, but the settle never exceeds what was written.
        assertEquals(listOf(9000L), progress.settled.toList())
    }

    @Test
    fun `speaking is true while a stream is blocked and false after it ends`() {
        val engine = engineWithTrack(ScriptedTrack(8000))
        val queue = LinkedBlockingQueue<FloatArray>()
        queue += chunk(3000) // clears the 2400-frame preroll, then the pump blocks on poll
        var result: Boolean? = null
        val t = thread { result = engine.playPcmStream(queue, 8000) }
        val deadline = System.currentTimeMillis() + 10_000
        while (!engine.speaking.value && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("speaking while the stream is blocked", engine.speaking.value)
        queue += FloatArray(0) // end marker: the pump drains and the flag clears
        t.join(10_000)
        assertFalse("the stream must return", t.isAlive)
        assertEquals(true, result)
        assertFalse("speaking clears after the stream ends", engine.speaking.value)
    }
}
