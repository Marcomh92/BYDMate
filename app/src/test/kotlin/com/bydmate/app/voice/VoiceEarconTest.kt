package com.bydmate.app.voice

import android.media.AudioManager
import android.media.ToneGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U2: [VoiceEarcon] gain x volume clamp, stream routing and fail-soft behavior.
 *
 * The custom [FakeToneGeneratorShadow] records every construction (stream, volume) and tone,
 * which the real framework swallows on the JVM. Adversary angles: degenerate gains (NaN,
 * infinite, out of range), a firmware rejecting the assistant stream, and throwing lambdas
 * must never crash the assistant — at worst the beep is skipped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [FakeToneGeneratorShadow::class])
class VoiceEarconTest {

    @Before fun setUp() {
        FakeToneGeneratorShadow.reset()
    }

    @Test fun `ok plays the ack tone on the assistant stream at the default volume`() {
        VoiceEarcon().ok()

        assertEquals(listOf(FakeToneGeneratorShadow.Construction(17, 70)), FakeToneGeneratorShadow.constructions)
        assertEquals(listOf(FakeToneGeneratorShadow.Tone(ToneGenerator.TONE_PROP_ACK, 150)), FakeToneGeneratorShadow.tones)
    }

    @Test fun `start is the ok alias`() {
        VoiceEarcon().start()

        assertEquals(listOf(FakeToneGeneratorShadow.Tone(ToneGenerator.TONE_PROP_ACK, 150)), FakeToneGeneratorShadow.tones)
    }

    @Test fun `fail plays the nack tone`() {
        VoiceEarcon().fail()

        assertEquals(listOf(FakeToneGeneratorShadow.Tone(ToneGenerator.TONE_PROP_NACK, 250)), FakeToneGeneratorShadow.tones)
    }

    @Test fun `busy plays the short double-beep`() {
        VoiceEarcon().busy()

        assertEquals(listOf(FakeToneGeneratorShadow.Tone(ToneGenerator.TONE_PROP_BEEP2, 80)), FakeToneGeneratorShadow.tones)
    }

    @Test fun `off plays a tone distinct from ok`() {
        VoiceEarcon().off()

        assertEquals(listOf(FakeToneGeneratorShadow.Tone(ToneGenerator.TONE_PROP_BEEP, 150)), FakeToneGeneratorShadow.tones)
    }

    @Test fun `gain scales the base volume`() {
        VoiceEarcon(volumePercent = { 70 }, gain = { 0.5f }).ok()

        assertEquals(listOf(FakeToneGeneratorShadow.Construction(17, 35)), FakeToneGeneratorShadow.constructions)
    }

    @Test fun `volume clamps to the 0 to 100 range after gain scaling`() {
        VoiceEarcon(volumePercent = { 200 }, gain = { 1f }).ok()
        assertEquals(100, FakeToneGeneratorShadow.constructions.single().volume)

        FakeToneGeneratorShadow.reset()
        VoiceEarcon(volumePercent = { -5 }, gain = { 1f }).ok()
        assertEquals(0, FakeToneGeneratorShadow.constructions.single().volume)
    }

    @Test fun `gain scales before the clamp so over-scale headroom survives`() {
        // (200 * 0.5) = 100: a "clamp before scaling" regression would yield 50 instead.
        VoiceEarcon(volumePercent = { 200 }, gain = { 0.5f }).ok()

        assertEquals(FakeToneGeneratorShadow.Construction(17, 100), FakeToneGeneratorShadow.constructions.single())
    }

    @Test fun `gain clamps to the 0f to 1f range`() {
        VoiceEarcon(volumePercent = { 70 }, gain = { 2f }).ok()
        assertEquals(70, FakeToneGeneratorShadow.constructions.single().volume)

        FakeToneGeneratorShadow.reset()
        VoiceEarcon(volumePercent = { 70 }, gain = { -0.5f }).ok()
        assertEquals(0, FakeToneGeneratorShadow.constructions.single().volume)
    }

    @Test fun `non-finite gain falls back to unity instead of silencing`() {
        VoiceEarcon(volumePercent = { 70 }, gain = { Float.NaN }).ok()
        assertEquals(70, FakeToneGeneratorShadow.constructions.single().volume)

        FakeToneGeneratorShadow.reset()
        VoiceEarcon(volumePercent = { 70 }, gain = { Float.POSITIVE_INFINITY }).ok()
        assertEquals(70, FakeToneGeneratorShadow.constructions.single().volume)

        FakeToneGeneratorShadow.reset()
        VoiceEarcon(volumePercent = { 70 }, gain = { Float.NEGATIVE_INFINITY }).ok()
        assertEquals(70, FakeToneGeneratorShadow.constructions.single().volume)
    }

    @Test fun `earcon follows the assistant route stream`() {
        VoiceEarcon(stream = { 14 }).ok()

        assertEquals(listOf(FakeToneGeneratorShadow.Construction(14, 70)), FakeToneGeneratorShadow.constructions)
    }

    @Test fun `rejected assistant stream falls back to the music stream at the same volume`() {
        FakeToneGeneratorShadow.failStreams.add(17)

        VoiceEarcon(volumePercent = { 40 }, gain = { 0.5f }).ok()

        assertEquals(
            listOf(
                FakeToneGeneratorShadow.Construction(17, 20),
                FakeToneGeneratorShadow.Construction(AudioManager.STREAM_MUSIC, 20),
            ),
            FakeToneGeneratorShadow.constructions,
        )
        assertEquals(1, FakeToneGeneratorShadow.tones.size)
    }

    @Test fun `throwing gain lambda never crashes the assistant`() {
        VoiceEarcon(gain = { throw IllegalStateException("prefs boom") }).ok()

        // The gain is evaluated before any ToneGenerator is created: no construction, no tone.
        assertTrue(FakeToneGeneratorShadow.constructions.isEmpty())
        assertTrue(FakeToneGeneratorShadow.tones.isEmpty())
    }
}
