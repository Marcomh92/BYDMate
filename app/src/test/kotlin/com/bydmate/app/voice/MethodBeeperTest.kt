package com.bydmate.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSystemClock

/** Beeps through a confirmed output method; without one the ToneGenerator path stays. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [FakeAudioTrackShadow::class])
class MethodBeeperTest {

    @Before fun setUp() = FakeAudioTrackShadow.reset()

    @Test fun `no confirmed method leaves the beep to the caller`() = runTest {
        val beeper = MethodBeeper({ null }, { 1f }, mockk(), AutoVoiceDuck.OFF, this)

        assertNull(beeper.play(ToneGenerator.TONE_PROP_ACK, 150))
        assertEquals(0, FakeAudioTrackShadow.constructions.size)
    }

    @Test fun `a confirmed method beeps with its own attributes and the voice mode goes off again`() = runTest {
        val daemon = mutableListOf<Boolean>()
        val duck = AutoVoiceDuck(
            setActive = { on ->
                daemon += on
                AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_APPLIED, "ok")
            },
            prefs = null,
            scope = duckScope(),
            offRetryDelaysMs = emptyList(),
        )
        var method = AssistantOutputMethod.ASSISTANT_USAGE
        val beeper = MethodBeeper({ method }, { 1f }, mockk(), duck, this)

        beeper.play(ToneGenerator.TONE_PROP_ACK, 150)
        advanceUntilIdle()
        assertEquals(AudioAttributes.USAGE_ASSISTANT, FakeAudioTrackShadow.constructions.single().usage)
        assertEquals(emptyList<Boolean>(), daemon)

        method = AssistantOutputMethod.VOICE_MODE_STREAM_17
        beeper.play(ToneGenerator.TONE_PROP_ACK, 150)
        advanceUntilIdle()

        assertEquals(listOf(true, false), daemon)
        assertEquals(2, FakeAudioTrackShadow.releases)
    }

    // The message chime would otherwise stop the radio for far longer than it sounds.
    @Test fun `with a focus method only the message chime takes no focus`() = runTest {
        val focus = mockk<SpeechAudioFocus>(relaxed = true)
        val beeper = MethodBeeper(
            { AssistantOutputMethod.FOCUS_STREAM_17 }, { 1f }, mockk(), AutoVoiceDuck.OFF, this,
            speechFocus = focus,
        )
        val cases = mapOf(
            ToneGenerator.TONE_PROP_PROMPT to 0,
            ToneGenerator.TONE_PROP_ACK to 1,
            ToneGenerator.TONE_PROP_NACK to 2,
            ToneGenerator.TONE_PROP_BEEP2 to 3,
        )

        for ((tone, requestsSoFar) in cases) {
            beeper.play(tone, 150)
            advanceUntilIdle()

            verify(exactly = requestsSoFar) { focus.sync(AssistantOutputMethod.FOCUS_STREAM_17, any()) }
        }
        assertEquals("the chime still plays", cases.size, FakeAudioTrackShadow.releases)
    }

    @Test
    @Config(shadows = [PlayOrderAudioTrackShadow::class])
    fun `a focus method takes focus before the beep starts and gives it back after it`() = runTest {
        val order = mutableListOf<String>()
        PlayOrderAudioTrackShadow.onPlay = { order += "play" }
        val audioManager = mockk<AudioManager> {
            every { mode } returns AudioManager.MODE_NORMAL
            every { requestAudioFocus(any<AudioFocusRequest>()) } answers {
                order += "focus"
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            every { abandonAudioFocusRequest(any()) } answers {
                order += "abandon"
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }
        val context = mockk<Context> { every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager }
        val focus = SpeechAudioFocus(context, { false }, backgroundScope)
        val beeper = MethodBeeper(
            { AssistantOutputMethod.FOCUS_STREAM_17 }, { 1f }, mockk(), AutoVoiceDuck.OFF, this,
            speechFocus = focus,
        )

        beeper.play(ToneGenerator.TONE_PROP_ACK, 150)
        runCurrent()
        assertEquals(listOf("focus", "play"), order)

        // The beep ends on the system clock, the tail runs on the test clock.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(listOf("focus", "play", "abandon"), order)
    }
}

/** [FakeAudioTrackShadow] that also tells when a track starts and when float audio is written. */
@Implements(AudioTrack::class)
class PlayOrderAudioTrackShadow : FakeAudioTrackShadow() {
    @Implementation
    fun play() = onPlay()

    @Suppress("UnusedParameter") // the shadowed signature
    @Implementation
    fun write(samples: FloatArray, offset: Int, size: Int, mode: Int): Int {
        onWrite()
        return size
    }

    companion object {
        var onPlay: () -> Unit = {}
        var onWrite: () -> Unit = {}
    }
}
