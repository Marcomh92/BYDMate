package com.bydmate.app.voice

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-01 / LIVE-1: [VoiceEarcon] must check whether the requested (BYD "Voice", stream 17) stream
 * exists BEFORE constructing a [android.media.ToneGenerator] on it, and use
 * [AudioManager.STREAM_MUSIC] when it does not. Constructing a tone generator on stream 17 where
 * that stream is absent crashes natively with SIGFPE on Android 14, which `runCatching` cannot
 * catch — so the guard has to be the pre-construction [earconStream] choice, not a catch.
 *
 * Adversary angles: stream absent, availability check throwing, music stream requested directly
 * (the check must not even run), and an unknown stream id that the device reports present.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [FakeToneGeneratorShadow::class])
class VoiceEarconStreamChoiceTest {

    @Before fun setUp() {
        FakeToneGeneratorShadow.reset()
    }

    @Test fun `available requested stream is kept`() {
        assertEquals(17, earconStream(17) { true })
        assertEquals(14, earconStream(14) { true })
    }

    @Test fun `absent requested stream falls back to the music stream`() {
        assertEquals(AudioManager.STREAM_MUSIC, earconStream(17) { false })
    }

    @Test fun `throwing availability check counts as absent`() {
        val chosen = earconStream(17) { throw IllegalStateException("audio service gone") }

        assertEquals(AudioManager.STREAM_MUSIC, chosen)
    }

    @Test fun `music stream short-circuits without consulting availability`() {
        var consulted = false
        val chosen = earconStream(AudioManager.STREAM_MUSIC) { consulted = true; false }

        assertEquals(AudioManager.STREAM_MUSIC, chosen)
        assertTrue("availability must not be consulted for the music stream", !consulted)
    }

    @Test fun `absent stream is never constructed on - the check precedes the ToneGenerator`() {
        VoiceEarcon(stream = { 17 }, streamAvailable = { false }).ok()

        // Exactly one construction, on the music stream: stream 17 was checked first and rejected,
        // so no ToneGenerator was ever created on the possibly-nonexistent stream (LIVE-1).
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(AudioManager.STREAM_MUSIC, 70)),
            FakeToneGeneratorShadow.constructions,
        )
        assertEquals(1, FakeToneGeneratorShadow.tones.size)
    }

    @Test fun `throwing availability lambda still beeps on the music stream`() {
        VoiceEarcon(stream = { 17 }, streamAvailable = { throw IllegalStateException("boom") }).ok()

        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(AudioManager.STREAM_MUSIC, 70)),
            FakeToneGeneratorShadow.constructions,
        )
        assertEquals(1, FakeToneGeneratorShadow.tones.size)
    }

    @Test fun `present stream is constructed on the requested stream`() {
        VoiceEarcon(stream = { 17 }, streamAvailable = { it == 17 }).ok()

        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(17, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    // --- audioStreamAvailable: the production AudioManager-backed check (LIVE-1) ---

    @Test fun `audioStreamAvailable counts a null manager as absent except for music`() {
        assertEquals(false, audioStreamAvailable(null, 17))
        assertEquals(true, audioStreamAvailable(null, AudioManager.STREAM_MUSIC))
    }

    @Test fun `audioStreamAvailable follows the device-reported max volume`() {
        val manager = io.mockk.mockk<AudioManager>()
        io.mockk.every { manager.getStreamMaxVolume(17) } returns 0
        io.mockk.every { manager.getStreamMaxVolume(14) } returns 15

        assertEquals(false, audioStreamAvailable(manager, 17))
        assertEquals(true, audioStreamAvailable(manager, 14))
        // The music stream short-circuits: the manager is not even consulted.
        assertEquals(true, audioStreamAvailable(manager, AudioManager.STREAM_MUSIC))
    }

    @Test fun `audioStreamAvailable counts a throwing query as absent`() {
        val manager = io.mockk.mockk<AudioManager>()
        io.mockk.every { manager.getStreamMaxVolume(any()) } throws IllegalStateException("gone")

        assertEquals(false, audioStreamAvailable(manager, 17))
        assertEquals(true, audioStreamAvailable(manager, AudioManager.STREAM_MUSIC))
    }

    // --- chimePlayback: reports the stream actually used (check 19) ---

    @Test fun `chimePlayback reports the requested stream when it plays there`() {
        val playback = VoiceEarcon(stream = { 17 }, streamAvailable = { true }).chimePlayback()

        assertEquals(EarconPlayback(stream = 17, started = true), playback)
        assertEquals(
            listOf(FakeToneGeneratorShadow.Construction(17, 70)),
            FakeToneGeneratorShadow.constructions,
        )
    }

    @Test fun `chimePlayback reports the music fallback when stream 17 is absent`() {
        val playback = VoiceEarcon(stream = { 17 }, streamAvailable = { false }).chimePlayback()

        assertEquals(EarconPlayback(stream = AudioManager.STREAM_MUSIC, started = true), playback)
    }

    @Test fun `chimePlayback reports null and not-started when every stream is rejected`() {
        FakeToneGeneratorShadow.failStreams.add(17)
        FakeToneGeneratorShadow.failStreams.add(AudioManager.STREAM_MUSIC)

        val playback = VoiceEarcon(stream = { 17 }, streamAvailable = { true }).chimePlayback()

        assertEquals(EarconPlayback(stream = null, started = false), playback)
    }
}
