package com.bydmate.app.voice

import android.media.AudioAttributes
import android.media.ToneGenerator
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
}
