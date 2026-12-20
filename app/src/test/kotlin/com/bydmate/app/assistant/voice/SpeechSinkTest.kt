package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.voice.TtsEngine
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit pins for the production echo-priming seam: [SpeechSink.onSpoken] must report each
 * message's text exactly once, at its audio start, and never for text the driver did not hear
 * (blank, refused by the queue, superseded/stopped before its first frame). The production
 * binding is `echoFilter::noteSpoken` (AssistantModule.provideStageSpeech); the recording
 * lambda here stands in for it, and VoiceControllerBridgePortTest pins the same filter
 * end-to-end through VoiceController routing.
 */
class SpeechSinkTest {

    /** Fake queue: ids advance at endMessage boundaries; a start can fire synchronously inside enqueue. */
    private class FakeQueue(
        var accept: Boolean = true,
        var fireOnEnqueue: Boolean = false,
    ) : TtsEngine.SpeechQueue {
        val enqueued = mutableListOf<String>()
        private var listener: TtsEngine.SpeechQueue.MessageListener? = null
        private var currentId = 0

        override fun enqueue(text: String): Boolean {
            enqueued += text
            if (!accept || text.isBlank()) return false
            if (fireOnEnqueue) listener?.onMessageAudioStart(currentId)
            return true
        }

        override fun endMessage() {
            currentId++
        }

        override fun finish() = Unit

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            this.listener = listener
        }

        fun fireStart(id: Int) = listener?.onMessageAudioStart(id)
    }

    private class RecordingListener(private val events: MutableList<String>) : SpeechEventListener {
        override fun onMessageAudioStart(id: Int) {
            events += "start:$id"
        }

        override fun onMessageAudioEnd(id: Int) {
            events += "end:$id"
        }

        override fun onDrained() {
            events += "drained"
        }
    }

    private fun sink(
        queue: FakeQueue,
        reported: MutableList<String>,
        events: MutableList<String>,
        onSpoken: (String) -> Unit = { text ->
            reported += text
            events += "spoken:$text"
        },
        ttsEnabled: () -> Boolean = { true },
    ): SpeechSink {
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { startQueue() } returns queue
        }
        return SpeechSink(tts, ttsEnabled = ttsEnabled, onSpoken = onSpoken)
    }

    @Test
    fun `onSpoken reports joined chunks once at audio start and advances ids at message boundaries`() {
        val queue = FakeQueue()
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        val handle = sink(queue, reported, events).start(RecordingListener(events))!!

        assertTrue(handle.enqueue("The windows"))
        assertTrue(handle.enqueue("are closed"))
        handle.endMessage()
        assertTrue(handle.enqueue("Second message"))
        assertEquals("nothing reported before any audio starts", emptyList<String>(), reported)

        queue.fireStart(0)
        assertEquals(listOf("The windows are closed"), reported)

        // A duplicate start for the same id must not report (or prime) twice.
        queue.fireStart(0)
        assertEquals(listOf("The windows are closed"), reported)

        queue.fireStart(1)
        assertEquals(listOf("The windows are closed", "Second message"), reported)
        // Priming precedes the Stage listener for every message.
        assertEquals(
            listOf("spoken:The windows are closed", "start:0", "start:0", "spoken:Second message", "start:1"),
            events,
        )
    }

    @Test
    fun `synchronous audio start inside enqueue still reports the recorded text`() {
        val queue = FakeQueue(fireOnEnqueue = true)
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        val handle = sink(queue, reported, events).start(RecordingListener(events))!!

        assertTrue(handle.enqueue("Hello there"))

        assertEquals(listOf("Hello there"), reported)
        assertEquals(listOf("spoken:Hello there", "start:0"), events)
    }

    @Test
    fun `queue refusing the text never reports it`() {
        val queue = FakeQueue(accept = false)
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        val handle = sink(queue, reported, events).start(RecordingListener(events))!!

        assertFalse(handle.enqueue("Never heard"))
        queue.fireStart(0)

        assertEquals(emptyList<String>(), reported)
        // Listener forwarding is independent of the (dropped) priming entry.
        assertEquals(listOf("start:0"), events)
    }

    @Test
    fun `blank enqueue never reports`() {
        val queue = FakeQueue()
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        val handle = sink(queue, reported, events).start(RecordingListener(events))!!

        assertFalse(handle.enqueue("   "))
        queue.fireStart(0)

        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `throwing onSpoken does not break listener forwarding`() {
        val queue = FakeQueue()
        val events = mutableListOf<String>()
        val handle = sink(queue, mutableListOf(), events, onSpoken = { throw IllegalStateException("boom") })
            .start(RecordingListener(events))!!

        assertTrue(handle.enqueue("Still forwards"))
        queue.fireStart(0)

        assertEquals(listOf("start:0"), events)
    }

    @Test
    fun `tts disabled from the start returns null starts no queue and reports nothing spoken`() {
        val queue = FakeQueue()
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { startQueue() } returns queue
        }
        val speech = SpeechSink(tts, ttsEnabled = { false }, onSpoken = { reported += it })

        val handle = speech.start(RecordingListener(events))

        assertNull("TTS off must enter the Stage displayed-text path", handle)
        verify(exactly = 0) { tts.startQueue() }
        assertEquals(emptyList<String>(), reported)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `disabling tts mid-speech stops the active handle and re-enabling starts a fresh queue`() {
        val firstQueue = FakeQueue()
        val secondQueue = FakeQueue()
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        var starts = 0
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { startQueue() } answers {
                starts++
                if (starts == 1) firstQueue else secondQueue
            }
        }
        var enabled = true
        val speech = SpeechSink(tts, ttsEnabled = { enabled }, onSpoken = { reported += it })
        val firstHandle = speech.start(RecordingListener(events))!!
        assertTrue(firstHandle.enqueue("First message"))
        firstQueue.fireStart(0)
        assertEquals(listOf("First message"), reported)

        enabled = false
        assertNull(speech.start(RecordingListener(events)))
        assertEquals("no new queue may start while TTS is off", 1, starts)
        verify(atLeast = 1) { tts.stop() }
        assertFalse("the previously active handle is detached by the disabled start", firstHandle.enqueue("After off"))
        firstQueue.fireStart(0)
        assertEquals(listOf("First message"), reported)

        enabled = true
        val secondHandle = speech.start(RecordingListener(events))!!
        assertEquals(2, starts)
        assertTrue(secondHandle.enqueue("Back on"))
        secondQueue.fireStart(0)
        assertEquals(listOf("First message", "Back on"), reported)
    }

    @Test
    fun `stopped sink refuses enqueue and drops every further event`() {
        val queue = FakeQueue()
        val reported = mutableListOf<String>()
        val events = mutableListOf<String>()
        val speech = sink(queue, reported, events)
        val handle = speech.start(RecordingListener(events))!!

        speech.stop()

        assertFalse(handle.enqueue("After stop"))
        queue.fireStart(0)

        assertEquals(emptyList<String>(), reported)
        assertEquals(emptyList<String>(), events)
    }
}
