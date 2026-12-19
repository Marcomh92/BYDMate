package com.bydmate.app.voice

import com.bydmate.app.voice.MessageAudioTimeline.AudioWrite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-U1 local path: [MessageAudioTimeline] (the `SherpaTtsEngine` offline playback
 * timeline) driven deterministically through its test seam — fake track handle,
 * virtual clock, synchronous `pumpOnce()`/`finish()`, no background watcher.
 *
 * Adversary angles: a `start` claimed at WRITE time instead of first audible frame
 * (INV-410), a `start1` emitted inside the 300 ms inter-message pause frames
 * (INV-409), a stalled playback head never falling back to the wall-clock floors
 * (or falling back before the 250 ms stall threshold), events leaking after stop,
 * and a throwing listener breaking the timeline flush.
 */
class LocalMessageTimelineTest {

    private class FakeTrack(var head: Long = 0L)

    private class RecordingListener(private val throwOnAll: Boolean = false) :
        TtsEngine.SpeechQueue.MessageListener {
        val events: MutableList<String> = ArrayList()

        override fun onMessageAudioStart(id: Int) {
            events += "start$id"
            if (throwOnAll) error("listener boom")
        }

        override fun onMessageAudioEnd(id: Int) {
            events += "end$id"
            if (throwOnAll) error("listener boom")
        }

        override fun onDrained() {
            events += "drained"
            if (throwOnAll) error("listener boom")
        }
    }

    private class Rig(throwOnAll: Boolean = false) {
        val tracker = SpeechMessageEvents()
        val listener = RecordingListener(throwOnAll)
        val track = FakeTrack()
        var now = 0L
        var running = true
        val timeline: MessageAudioTimeline

        init {
            tracker.setListener(listener)
            timeline = MessageAudioTimeline(
                events = tracker,
                isCurrent = { running },
                clockMs = { now },
                trackHead = { (it as FakeTrack).head },
                backgroundWatcher = false,
            )
        }

        /** Frames at 1000/s: message 0 audible [1000, 2000), 300 pause frames, message 1 [2300, 3300). */
        fun writeTwoMessages() {
            timeline.onAudioWritten(0, AudioWrite(track, framesBefore = 1_000, startFloorMs = 1_000, written = 1_000, floorAfterMs = 2_000))
            timeline.onMessageBoundary()
            timeline.onAudioWritten(1, AudioWrite(track, framesBefore = 2_300, startFloorMs = 2_300, written = 1_000, floorAfterMs = 3_300))
        }

        fun pumpAt(head: Long) {
            track.head = head
            timeline.pumpOnce()
        }
    }

    @Test
    fun `head-driven events fire in order at audible frames, never at write time`() {
        val rig = Rig()
        rig.writeTwoMessages()

        // INV-410: frames are written ahead of playback; nothing is audible yet.
        rig.pumpAt(0)
        rig.pumpAt(999)
        assertEquals("no start before the first audible frame", emptyList<String>(), rig.listener.events)

        rig.pumpAt(1_000)
        assertEquals(listOf("start0"), rig.listener.events)

        rig.pumpAt(1_999)
        assertEquals(listOf("start0"), rig.listener.events)

        rig.pumpAt(2_000)
        assertEquals(listOf("start0", "end0"), rig.listener.events)

        // INV-409: head positions 2000..2299 are the 300 ms pause frames; start1 must wait.
        rig.pumpAt(2_299)
        assertEquals("start1 must not fire inside the pause gap", listOf("start0", "end0"), rig.listener.events)

        rig.pumpAt(2_300)
        assertEquals(listOf("start0", "end0", "start1"), rig.listener.events)

        rig.pumpAt(3_299)
        assertEquals(listOf("start0", "end0", "start1"), rig.listener.events)

        rig.pumpAt(3_300)
        // The last window is not finalized until finish(): its end flushes there.
        assertEquals(listOf("start0", "end0", "start1"), rig.listener.events)

        rig.timeline.finish()
        assertEquals(listOf("start0", "end0", "start1", "end1", "drained"), rig.listener.events)
    }

    @Test
    fun `finish flushes every remaining window in order before drained`() {
        val rig = Rig()
        rig.writeTwoMessages()

        rig.timeline.finish()

        assertEquals(listOf("start0", "end0", "start1", "end1", "drained"), rig.listener.events)
    }

    @Test
    fun `stalled head falls back to wall-clock floors only after the 250 ms stall`() {
        val rig = Rig()
        rig.timeline.onAudioWritten(0, AudioWrite(rig.track, framesBefore = 1_000, startFloorMs = 1_000, written = 1_000, floorAfterMs = 2_000))
        rig.timeline.onMessageBoundary()

        // First scan establishes the head baseline at now=1000 with the head stuck at 0.
        rig.now = 1_000
        rig.timeline.pumpOnce()
        assertTrue("no fallback before any stall", rig.listener.events.isEmpty())

        rig.now = 1_249
        rig.timeline.pumpOnce()
        assertTrue("249 ms of stall is not stalled yet", rig.listener.events.isEmpty())

        rig.now = 1_250
        rig.timeline.pumpOnce()
        assertEquals(listOf("start0"), rig.listener.events)

        // End still waits for its own floor even while stalled.
        rig.now = 1_999
        rig.timeline.pumpOnce()
        assertEquals(listOf("start0"), rig.listener.events)

        rig.now = 2_000
        rig.timeline.pumpOnce()
        assertEquals(listOf("start0", "end0"), rig.listener.events)

        rig.timeline.finish()
        assertEquals(listOf("start0", "end0", "drained"), rig.listener.events)
    }

    @Test
    fun `stop suppresses every later event including drained`() {
        val rig = Rig()
        rig.writeTwoMessages()
        rig.pumpAt(2_000)
        assertEquals(listOf("start0", "end0"), rig.listener.events)

        rig.running = false
        rig.now = 60_000
        rig.pumpAt(3_300)
        rig.timeline.finish()

        assertEquals("nothing may be emitted after stop", listOf("start0", "end0"), rig.listener.events)
    }

    @Test
    fun `throwing listener does not break the timeline or later events`() {
        val rig = Rig(throwOnAll = true)
        rig.writeTwoMessages()

        rig.pumpAt(3_300)
        rig.timeline.finish()

        assertEquals(listOf("start0", "end0", "start1", "end1", "drained"), rig.listener.events)
    }
}
