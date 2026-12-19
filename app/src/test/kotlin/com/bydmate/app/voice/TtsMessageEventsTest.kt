package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * P2-U1: message-level events of the shared [SpeechMessageEvents] delivery and of the offline
 * local queue ([SherpaTtsEngine]).
 *
 * Adversary angles: duplicate starts, an end without a start, events after drained, events
 * after cancel (stop), a throwing listener, a listener installed late, an `isCurrent` that
 * flips between the decision and the delivery, and the local queue's drained-without-audio path.
 */
class TtsMessageEventsTest {

    private class RecordingListener(private val throwOn: String? = null) : TtsEngine.SpeechQueue.MessageListener {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun onMessageAudioStart(id: Int) {
            events += "start$id"
            if (throwOn == "start$id") error("listener boom")
        }

        override fun onMessageAudioEnd(id: Int) {
            events += "end$id"
            if (throwOn == "end$id") error("listener boom")
        }

        override fun onDrained() {
            events += "drained"
            if (throwOn == "drained") error("listener boom")
        }
    }

    @Test
    fun `events arrive once per message in order and nothing follows drained`() {
        val events = SpeechMessageEvents()
        val listener = RecordingListener()
        events.setListener(listener)

        events.messageStarted(0)
        events.messageStarted(0) // duplicate start must not redeliver
        events.messageEnded(0)
        events.messageEnded(0) // duplicate end must not redeliver
        events.messageStarted(1)
        events.messageEnded(1)
        events.drained()
        events.drained() // second drained must not redeliver
        events.messageStarted(2) // after drained: suppressed

        assertEquals(listOf("start0", "end0", "start1", "end1", "drained"), listener.events.toList())
    }

    @Test
    fun `an end without a delivered start is suppressed`() {
        val events = SpeechMessageEvents()
        val listener = RecordingListener()
        events.setListener(listener)

        events.messageEnded(0)
        events.messageStarted(0)
        events.messageEnded(0)

        assertEquals(listOf("start0", "end0"), listener.events.toList())
    }

    @Test
    fun `cancel silences every further event`() {
        val events = SpeechMessageEvents()
        val listener = RecordingListener()
        events.setListener(listener)

        events.messageStarted(0)
        events.cancel()
        events.messageEnded(0)
        events.messageStarted(1)
        events.drained()

        assertEquals(listOf("start0"), listener.events.toList())
    }

    @Test
    fun `a throwing listener never breaks delivery of the following events`() {
        val events = SpeechMessageEvents()
        val listener = RecordingListener(throwOn = "start0")
        events.setListener(listener)

        events.messageStarted(0) // throws inside the listener: must be swallowed
        events.messageEnded(0)
        events.drained()

        assertEquals(listOf("start0", "end0", "drained"), listener.events.toList())
    }

    @Test
    fun `listeners throwing on end and on drained are swallowed the same way`() {
        val events = SpeechMessageEvents()
        val listener = RecordingListener(throwOn = "end0")
        events.setListener(listener)

        events.messageStarted(0)
        events.messageEnded(0) // throws inside the listener: must be swallowed
        events.drained()

        assertEquals(listOf("start0", "end0", "drained"), listener.events.toList())

        val drainedEvents = SpeechMessageEvents()
        val drainedListener = RecordingListener(throwOn = "drained")
        drainedEvents.setListener(drainedListener)

        drainedEvents.messageStarted(0)
        drainedEvents.messageEnded(0)
        drainedEvents.drained() // throws inside the listener: must be swallowed

        assertEquals(listOf("start0", "end0", "drained"), drainedListener.events.toList())
    }

    @Test
    fun `a listener installed late never receives an end for a start it missed`() {
        val events = SpeechMessageEvents()

        events.messageStarted(0) // no listener installed: the start is not recorded
        val listener = RecordingListener()
        events.setListener(listener)
        events.messageEnded(0) // must be suppressed: no start was delivered to this listener
        events.messageStarted(0) // a fresh start for the same id delivers now
        events.messageEnded(0)

        assertEquals(listOf("start0", "end0"), listener.events.toList())
    }

    @Test
    fun `drained sends its once-only mark even without a listener`() {
        val events = SpeechMessageEvents()

        events.drained() // no listener: the drained mark is still consumed
        val listener = RecordingListener()
        events.setListener(listener)
        events.messageStarted(0)
        events.drained()

        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun `a not-current decision delivers nothing and records nothing`() {
        val events = SpeechMessageEvents()
        val listener = RecordingListener()
        events.setListener(listener)

        events.messageStarted(0) { false }
        events.messageEnded(0) // suppressed: the start above was never recorded
        events.messageStarted(0)
        events.messageEnded(0) { false } // not current at decision time: end is held back
        events.messageEnded(0)

        assertEquals(listOf("start0", "end0"), listener.events.toList())
    }

    // --- Offline local queue (SherpaTtsEngine on the JVM: createTts fails, no audio) ---

    // Note: this relies on sherpa-onnx JNI staying unloadable on the test JVM, so
    // createTts() fails and the local queue runs without audio. If a JVM stub ever
    // ships, these cases must be reworked to drive MessageAudioTimeline directly
    // (see LocalMessageTimelineTest for that seam).
    private fun readyEngine(): SherpaTtsEngine {
        val mm = mockk<TtsModelManager>(relaxed = true) { every { isReady(any()) } returns true }
        return SherpaTtsEngine(mm)
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
        assertTrue("condition not met", condition())
    }

    @Test
    fun `local queue drains exactly once when finished without audio`() {
        val engine = readyEngine()
        val queue = engine.startQueue()!!
        val listener = RecordingListener()
        queue.setMessageListener(listener)

        assertTrue(queue.enqueue("First message plays now."))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message plays next."))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }

        // On the JVM no audio is synthesized, so no start/end can be claimed; the queue must
        // still drain exactly once and never invent a start for a message that made no sound.
        awaitTrue { listener.events.contains("drained") }
        assertEquals(1, listener.events.count { it == "drained" })
        assertTrue(
            "no start without audio, was: ${listener.events}",
            listener.events.none { it.startsWith("start") },
        )
        assertTrue(listener.events.none { it.startsWith("end") })
    }

    @Test
    fun `local queue stop emits nothing further`() {
        val engine = readyEngine()
        val queue = engine.startQueue()!!
        val listener = RecordingListener()
        queue.setMessageListener(listener)

        assertTrue(queue.enqueue("First message plays now."))
        queue.endMessage()
        queue.finish()
        engine.stop()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }

        // awaitPlayed is the queue's quiescence point: the single worker has drained
        // everything it will ever emit for this generation. A short fail-fast poll
        // then proves no late emission trickles in afterwards.
        val afterStop = listener.events.toList()
        val deadline = System.currentTimeMillis() + 500
        while (System.currentTimeMillis() < deadline) {
            assertEquals("event after stop, was: ${listener.events}", afterStop, listener.events.toList())
            Thread.sleep(25)
        }
        assertFalse(engine.speaking.value)
    }
}
