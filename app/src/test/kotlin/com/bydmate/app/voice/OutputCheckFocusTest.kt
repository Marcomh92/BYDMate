package com.bydmate.app.voice

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The output check never lets the focus of one method overlap the next one or outlive the check. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OutputCheckFocusTest {

    private var answer = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    private val held = mutableListOf<AudioFocusRequest>()
    private val audioManager = mockk<AudioManager>(relaxed = true) {
        every { mode } returns AudioManager.MODE_NORMAL
        every { isMusicActive } returns false
        every { getStreamVolume(any()) } returns 10
        every { getStreamMaxVolume(any()) } returns 39
        every { requestAudioFocus(any<AudioFocusRequest>()) } answers {
            if (answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) held += firstArg<AudioFocusRequest>()
            answer
        }
        every { abandonAudioFocusRequest(any()) } answers {
            held -= firstArg<AudioFocusRequest>()
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }
    private val prefs = fakeSplitSharedPrefs(mutableMapOf())
    private val target = OutputCheckTarget()

    /** Focus requests held while each method spoke. */
    private val heard = mutableListOf<Pair<AssistantOutputMethod, Int>>()
    private var onPlay: suspend () -> Unit = {}

    private fun TestScope.check(): OutputCheck {
        val context = mockk<Context> {
            every { getSharedPreferences(any(), any()) } returns prefs
            every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        }
        val focus = SpeechAudioFocus(context, { false }, backgroundScope)
        val engine = object : TtsEngine {
            override val speaking = MutableStateFlow(false)
            override fun isReady() = true
            override fun speak(text: String) = true
            override fun stop() = Unit
            override fun startQueue() = object : TtsEngine.SpeechQueue {
                override fun enqueue(text: String) = true
                override fun finish() = Unit
                override suspend fun awaitPlayed() {
                    // As the real engine does with every write; this sound never ends by itself.
                    focus.sync(target.method) { true }
                    target.openedTrack = OpenedTrack(target.method!!.candidate, null, null)
                    heard += target.method!! to held.size
                    onPlay()
                }
            }
        }
        val duck = AutoVoiceDuck(
            setActive = { AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_APPLIED, "ok") },
            prefs = prefs,
            scope = duckScope(),
            offRetryDelaysMs = emptyList(),
        )
        val helper = mockk<HelperClient> { coEvery { readAudioDiag() } returns null }
        return OutputCheck(
            context, { engine }, target, AudioCapture(audioManager, prefs), duck, helper,
            speechFocus = focus,
        )
    }

    private fun focusLines() = OutputCheck.lastReport(prefs)!!.lines().filter { it.startsWith("focus:") }

    @Test fun `each focus method holds its own focus only and the report names the result`() = runTest {
        val check = check()

        check.run(AssistantOutputRoute.VOICE) {}

        val expected = AssistantOutputMethod.forRoute(AssistantOutputRoute.VOICE)
            .map { it to if (it.usesFocus) 1 else 0 }
        assertEquals(expected, heard)
        assertEquals(0, held.size)
        assertEquals(listOf("focus: granted"), focusLines())
    }

    @Test fun `a refused focus still plays the method and is reported`() = runTest {
        answer = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        val check = check()

        check.run(AssistantOutputRoute.NAVIGATION) {}

        assertTrue(AssistantOutputMethod.FOCUS_STREAM_15 in check.playedMethods)
        assertEquals(listOf("focus: refused"), focusLines())
    }

    @Test fun `abort and cancel during a focus method leave no focus behind`() {
        val stops = listOf<Pair<String, (OutputCheck, () -> Unit) -> Unit>>(
            "abort" to { check, _ -> check.abort() },
            "cancel" to { _, cancel -> cancel() },
        )
        for ((name, stop) in stops) {
            runTest {
                heard.clear()
                val check = check()
                onPlay = { if (target.method!!.usesFocus) CompletableDeferred<Unit>().await() }
                val run = async { check.run(AssistantOutputRoute.VOICE) {} }
                // Not advanceUntilIdle: that would also run the blocked method into its play timeout.
                runCurrent()
                while (heard.lastOrNull()?.first?.usesFocus != true) {
                    advanceTimeBy(100)
                    runCurrent()
                }
                assertEquals(name, 1, held.size)

                stop(check) { run.cancel() }
                runCurrent()

                assertEquals(name, 0, held.size)
                run.cancel()
            }
        }
    }
}
