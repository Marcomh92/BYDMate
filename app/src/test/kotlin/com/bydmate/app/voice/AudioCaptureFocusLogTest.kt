package com.bydmate.app.voice

import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * [AudioCapture.requestTransientMediaFocus] denial logging.
 *
 * Adversary angle: the coordinator re-reconciles often, so an unchanged denial must not spam
 * the car log once per reconcile — but a grant resets the streak, and a different denial
 * result is a new fact worth one line. The streak state is process-wide in the shipped code:
 * it is cleared only by a grant, never by a session boundary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AudioCaptureFocusLogTest {

    private var focusResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED

    private fun capture(): AudioCapture {
        val audioManager = mockk<AudioManager>()
        every {
            audioManager.requestAudioFocus(
                any<AudioManager.OnAudioFocusChangeListener>(),
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        } answers { focusResult }
        every { audioManager.abandonAudioFocus(any<AudioManager.OnAudioFocusChangeListener>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return AudioCapture(audioManager, fakeSplitSharedPrefs(mutableMapOf()))
    }

    @Before fun clearLog() {
        ShadowLog.clear()
    }

    private fun denialLines(): List<String> =
        ShadowLog.getLogsForTag("AudioCapture")
            .map { it.msg }
            .filter { it.contains("transient media focus not granted") }

    @Test fun `denied focus logs once per streak and again after a grant`() {
        val capture = capture()

        // One streak: repeated denials with the same result produce a single log line.
        repeat(3) { assertFalse(capture.requestTransientMediaFocus()) }
        assertEquals(1, denialLines().size)

        // A grant clears the streak marker.
        focusResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        assertTrue(capture.requestTransientMediaFocus())
        capture.abandonTransientMediaFocus()

        // The next denial is a new streak and logs again.
        focusResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        assertFalse(capture.requestTransientMediaFocus())
        assertEquals(2, denialLines().size)
    }

    // With the speech focus a media focus would put speech back on the media volume; the null
    // listener is shared, so an abandon without a request would drop another holder's focus.
    @Test fun `a capture session takes and abandons its own focus only without the speech focus`() = runTest {
        for (isSpeechFocusUsed in listOf(false, true)) {
            val audioManager = mockk<AudioManager>(relaxed = true)
            val capture = AudioCapture(
                audioManager, fakeSplitSharedPrefs(mutableMapOf()),
                isSpeechFocusUsed = { isSpeechFocusUsed },
            )

            capture.captureSession(maxMs = 0) { it }.toList()

            val times = if (isSpeechFocusUsed) 0 else 1
            verify(exactly = times) {
                audioManager.requestAudioFocus(
                    null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                )
            }
            verify(exactly = times) { audioManager.abandonAudioFocus(null) }
        }
    }

    @Test fun `a different denial result logs again within a streak`() {
        val capture = capture()

        assertFalse(capture.requestTransientMediaFocus())
        assertEquals(1, denialLines().size)

        // AudioManager has no second denied constant; DELAYED is a distinct non-granted
        // result, which is all the streak comparison (lastDenied != result) keys on.
        focusResult = AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        assertFalse(capture.requestTransientMediaFocus())
        assertEquals(2, denialLines().size)

        // But the new result is now the streak marker: repeating it stays silent.
        assertFalse(capture.requestTransientMediaFocus())
        assertEquals(2, denialLines().size)
    }
}
