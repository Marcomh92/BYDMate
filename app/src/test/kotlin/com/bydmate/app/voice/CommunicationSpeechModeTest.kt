package com.bydmate.app.voice

import android.content.Context
import android.media.AudioManager
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Communication mode only while speech sounds, given back on every exit, never around a call. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CommunicationSpeechModeTest {

    private var mode = AudioManager.MODE_NORMAL
    private var isSpeakerphone = false
    private var isCall = false
    private var isSounding = true

    private val audioManager = mockk<AudioManager> {
        every { mode } answers { this@CommunicationSpeechModeTest.mode }
        every { mode = any() } answers { this@CommunicationSpeechModeTest.mode = firstArg() }
        every { isSpeakerphoneOn = any() } answers { isSpeakerphone = firstArg() }
    }

    // The own-mode window is process wide: start past the one an earlier test left behind.
    @Before fun setUp() = ShadowSystemClock.advanceBy(Duration.ofSeconds(10))

    private fun TestScope.speechMode(): CommunicationSpeechMode {
        val context = mockk<Context> { every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager }
        return CommunicationSpeechMode(context, { isCall }, backgroundScope)
    }

    private fun TestScope.poll() {
        advanceTimeBy(150)
        runCurrent()
    }

    @Test fun `the mode is taken while sounding and given back when the sound ends`() = runTest {
        val speech = speechMode()

        speech.sync { isSounding }
        poll()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, mode)
        assertTrue(isSpeakerphone)
        assertTrue(CommunicationSpeechMode.isOwnMode(mode))

        isSounding = false
        poll()

        assertEquals(AudioManager.MODE_NORMAL, mode)
        assertFalse(isSpeakerphone)
        // The mode can still read old for a moment; later it belongs to someone else again.
        assertTrue(CommunicationSpeechMode.isOwnMode(AudioManager.MODE_IN_COMMUNICATION))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        assertFalse(CommunicationSpeechMode.isOwnMode(AudioManager.MODE_IN_COMMUNICATION))
    }

    @Test fun `a call that starts takes the mode back while speech still sounds`() = runTest {
        val starts = listOf<Pair<String, () -> Unit>>(
            "call probe" to { isCall = true },
            "ringtone mode" to { mode = AudioManager.MODE_RINGTONE },
            "in-call mode" to { mode = AudioManager.MODE_IN_CALL },
        )
        val speech = speechMode()
        for ((name, start) in starts) {
            isCall = false
            mode = AudioManager.MODE_NORMAL
            speech.sync { true }
            assertTrue(name, isSpeakerphone)

            start()
            poll()

            assertFalse(name, isSpeakerphone)
        }
    }

    @Test fun `never taken during a call, over another mode or in silence`() = runTest {
        val speech = speechMode()

        speech.sync { false }
        isCall = true
        speech.sync { true }
        isCall = false
        for (other in listOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
        )) {
            mode = other
            speech.sync { true }
            assertEquals(other, mode)
        }

        assertFalse(isSpeakerphone)
    }
}
