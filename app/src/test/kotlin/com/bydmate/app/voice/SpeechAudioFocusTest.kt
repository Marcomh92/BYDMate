package com.bydmate.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Focus only while a sound of a focus method plays, never around a call, never left behind. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SpeechAudioFocusTest {

    private var mode = AudioManager.MODE_NORMAL
    private var isCall = false
    private var answer = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    private val requests = mutableListOf<AudioFocusRequest>()
    private val held = mutableListOf<AudioFocusRequest>()

    private val audioManager = mockk<AudioManager> {
        every { mode } answers { this@SpeechAudioFocusTest.mode }
        every { requestAudioFocus(any<AudioFocusRequest>()) } answers {
            requests += firstArg<AudioFocusRequest>()
            if (answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) held += firstArg<AudioFocusRequest>()
            answer
        }
        every { abandonAudioFocusRequest(any()) } answers {
            held -= firstArg<AudioFocusRequest>()
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun TestScope.focus(): SpeechAudioFocus {
        val context = mockk<Context> { every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager }
        return SpeechAudioFocus(context, { isCall }, backgroundScope)
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test fun `the focus carries the attributes of the method's channel and is transient`() = runTest {
        val focus = focus()
        for (method in listOf(AssistantOutputMethod.FOCUS_STREAM_17, AssistantOutputMethod.FOCUS_STREAM_15)) {
            focus.sync(method) { true }

            val request = held.single()
            val expected: AudioAttributes = method.candidate.toAudioAttributes()
            assertEquals(method.name, expected, request.audioAttributes)
            assertEquals(method.name, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, request.focusGain)
            assertEquals(method.name, "granted", focus.lastResult)
        }
        assertEquals("one request per method", 2, requests.size)
    }

    @Test fun `overlapping sounds and a clause gap share one focus, released after the last tail`() = runTest {
        val focus = focus()
        var isSpeaking = true
        var isBeeping = true
        val method = AssistantOutputMethod.FOCUS_STREAM_17

        focus.sync(method) { isSpeaking }
        focus.sync(method) { isBeeping }
        isBeeping = false
        pass(3_000)
        assertEquals("speech still sounds", 1, held.size)

        isSpeaking = false
        pass(800)
        assertEquals("clause gap", 1, held.size)
        isSpeaking = true
        focus.sync(method) { isSpeaking }
        pass(3_000)
        isSpeaking = false
        pass(800)
        assertEquals("the tail starts again after the last sound", 1, held.size)
        pass(500)

        assertEquals(0, held.size)
        assertEquals(1, requests.size)
    }

    @Test fun `nothing is requested while a call rings or runs`() = runTest {
        val focus = focus()
        val calls = listOf<Pair<String, () -> Unit>>(
            "call probe" to { isCall = true },
            "ringtone mode" to { mode = AudioManager.MODE_RINGTONE },
            "in-call mode" to { mode = AudioManager.MODE_IN_CALL },
        )
        for ((name, start) in calls) {
            isCall = false
            mode = AudioManager.MODE_NORMAL
            start()

            focus.sync(AssistantOutputMethod.FOCUS_STREAM_17) { true }

            assertEquals(name, 0, requests.size)
            assertEquals(name, "not requested: call", focus.lastResult)
        }
    }

    @Test fun `a call that starts takes the focus back while the sound still plays`() = runTest {
        val focus = focus()
        focus.sync(AssistantOutputMethod.FOCUS_STREAM_17) { true }

        isCall = true
        pass(150)

        assertEquals(0, held.size)
    }

    @Test fun `a refusal or a failing request holds nothing and the next sound asks again`() = runTest {
        val focus = focus()
        answer = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        focus.sync(AssistantOutputMethod.FOCUS_STREAM_17) { true }
        assertEquals("refused", focus.lastResult)

        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } throws SecurityException("no")
        focus.sync(AssistantOutputMethod.FOCUS_STREAM_17) { true }
        assertEquals("refused", focus.lastResult)

        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } answers {
            held += firstArg<AudioFocusRequest>()
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        focus.sync(AssistantOutputMethod.FOCUS_STREAM_17) { true }

        assertEquals(1, held.size)
        assertEquals("granted", focus.lastResult)
    }

    @Test fun `a change to a method without focus, or to none, gives the focus back`() = runTest {
        val focus = focus()
        val others = AssistantOutputMethod.entries.filterNot { it.usesFocus } + null
        for (other in others) {
            focus.sync(AssistantOutputMethod.FOCUS_STREAM_17) { true }
            assertEquals("$other", 1, held.size)

            focus.sync(other) { true }

            assertEquals("$other", 0, held.size)
        }
        assertEquals("only the focus method ever asked", others.size, requests.size)
    }

    @Test fun `release gives the focus back at once and forgets the result`() = runTest {
        val focus = focus()
        focus.sync(AssistantOutputMethod.FOCUS_STREAM_15) { true }

        focus.release()

        assertEquals(0, held.size)
        assertNull(focus.lastResult)
    }
}
