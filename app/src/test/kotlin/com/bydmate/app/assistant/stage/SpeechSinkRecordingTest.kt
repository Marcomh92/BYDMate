package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.voice.SpeechSink
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceRecording
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** C-5: the Stage's recording reaches the speech queue through [SpeechSink], and back. */
class SpeechSinkRecordingTest {

    private val installed = slot<TtsEngine.SpeechQueue.MessageListener>()
    private val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true) {
        every { setMessageListener(capture(installed)) } returns Unit
        every { setMessageListener(null) } returns Unit
        every { enqueueRecording(any()) } returns true
    }
    private val tts = mockk<TtsEngine>(relaxed = true) { every { startReadOutQueue(any()) } returns queue }
    private val spoken = ArrayList<String>()
    private val events = ArrayList<String>()
    private val sink = SpeechSink(tts, ttsEnabled = { true }, onSpoken = { spoken += it })
    private val recording = VoiceRecording(byteArrayOf(1), "audio/ogg")

    private val listener = object : SpeechEventListener {
        override fun onMessageAudioStart(id: Int) {
            events += "start $id"
        }
        override fun onMessageAudioEnd(id: Int) {
            events += "end $id"
        }
        override fun onMessageAudioFailed(id: Int) {
            events += "failed $id"
        }
        override fun onDrained() {
            events += "drained"
        }
    }

    @Test
    fun `a recording is forwarded and primes nothing for the self-echo filter`() {
        val handle = requireNotNull(sink.startReadOut(listener, false))

        assertTrue(handle.enqueueRecording(recording))
        installed.captured.onMessageAudioStart(0)
        installed.captured.onMessageAudioFailed(0)

        verify(exactly = 1) { queue.enqueueRecording(recording) }
        assertEquals(listOf("start 0", "failed 0"), events)
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun `a stopped handle takes no recording and passes no failure on`() {
        val handle = requireNotNull(sink.startReadOut(listener, false))
        val queueListener = installed.captured
        sink.stop()

        assertFalse(handle.enqueueRecording(recording))
        queueListener.onMessageAudioFailed(0)

        verify(exactly = 0) { queue.enqueueRecording(any()) }
        assertTrue(events.isEmpty())
    }
}
