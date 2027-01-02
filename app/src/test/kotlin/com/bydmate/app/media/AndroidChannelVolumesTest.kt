package com.bydmate.app.media

import android.content.Context
import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import com.bydmate.app.voice.AudioCapture
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidChannelVolumesTest {

    private val audio = mockk<AudioManager>(relaxed = true) {
        every { getStreamMaxVolume(STREAM) } returns 24
        every { getStreamMinVolume(STREAM) } returns 5
        every { getStreamVolume(STREAM) } returns 19
        every { isStreamMute(STREAM) } returns false
    }
    private val context = mockk<Context> {
        every { getSystemService(Context.AUDIO_SERVICE) } returns audio
    }
    private val volumes = AndroidChannelVolumes(context)

    @Test
    fun `read returns level, range and mute state of the stream`() {
        every { audio.isStreamMute(STREAM) } returns true

        assertEquals(ChannelVolume(STREAM, level = 19, min = 5, max = 24, isMuted = true), volumes.read(STREAM))
    }

    @Test
    fun `read returns null for a stream with no maximum`() {
        every { audio.getStreamMaxVolume(STREAM) } returns 0

        assertNull(volumes.read(STREAM))
    }

    @Test
    fun `read returns null when the car throws for an absent stream`() {
        every { audio.getStreamMaxVolume(STREAM) } throws IllegalArgumentException("bad stream")

        assertNull(volumes.read(STREAM))
    }

    @Test
    fun `read returns null when the level may not be read`() {
        every { audio.getStreamVolume(STREAM) } throws SecurityException("no")

        assertNull(volumes.read(STREAM))
    }

    @Test
    fun `read takes minimum zero when the car's own stream does not tell it`() {
        every { audio.getStreamMinVolume(STREAM) } throws IllegalArgumentException("public streams only")

        assertEquals(ChannelVolume(STREAM, level = 19, min = 0, max = 24, isMuted = false), volumes.read(STREAM))
    }

    @Test
    fun `read still shows the stream when the mute state cannot be read`() {
        every { audio.isStreamMute(STREAM) } throws SecurityException("no")

        assertEquals(ChannelVolume(STREAM, level = 19, min = 5, max = 24, isMuted = false), volumes.read(STREAM))
    }

    @Test
    fun `write sets the level without the volume panel`() {
        volumes.write(STREAM, 7)

        verify(exactly = 1) { audio.setStreamVolume(STREAM, 7, 0) }
    }

    @Test
    fun `write swallows a refusal under Do Not Disturb`() {
        every { audio.setStreamVolume(any(), any(), any()) } throws SecurityException("do not disturb")

        volumes.write(STREAM, 7)

        verify(exactly = 1) { audio.setStreamVolume(STREAM, 7, 0) }
    }

    @Test
    fun `only the media stream is written through the capture stack`() {
        val capture = mockk<AudioCapture>(relaxed = true)
        val routed = AndroidChannelVolumes(context, capture)

        routed.write(AudioManager.STREAM_MUSIC, 11)
        routed.write(STREAM, 7)

        verify(exactly = 1) { capture.applyExplicitVolume(11) }
        verify(exactly = 0) { capture.applyExplicitVolume(7) }
        verify(exactly = 1) { audio.setStreamVolume(STREAM, 7, 0) }
        // The capture stack owns the media write: none goes around it.
        verify(exactly = 0) { audio.setStreamVolume(AudioManager.STREAM_MUSIC, any(), any()) }
    }

    @Test
    fun `write swallows a failure of the capture stack`() {
        val capture = mockk<AudioCapture> {
            every { applyExplicitVolume(any()) } throws SecurityException("do not disturb")
        }

        AndroidChannelVolumes(context, capture).write(AudioManager.STREAM_MUSIC, 11)

        verify(exactly = 1) { capture.applyExplicitVolume(11) }
    }

    @Test
    fun `a media level set during a duck or paused-media hold is what stays afterwards`() {
        val cases = listOf<Pair<String, (AudioCapture, () -> Unit) -> Unit>>(
            "duck" to { capture, set ->
                val saved = capture.duckMusic()
                set()
                capture.restoreMusic(saved)
            },
            "hold, knob is media" to { capture, set ->
                capture.claimPausedMedia(knobSetsAssistantVolume = false)
                set()
                capture.releasePausedMedia()
            },
            "hold, knob is the assistant's" to { capture, set ->
                capture.claimPausedMedia(knobSetsAssistantVolume = true)
                capture.setPausedMediaLevel(25)
                set()
                // Neither may put an earlier level over the chosen one.
                capture.setPausedMediaLevel(25)
                capture.restorePausedMedia()
                capture.releasePausedMedia()
            },
            "hold under a duck" to { capture, set ->
                val saved = capture.duckMusic()
                capture.claimPausedMedia(knobSetsAssistantVolume = true)
                set()
                capture.releasePausedMedia()
                capture.restoreMusic(saved)
            },
        )
        for ((name, run) in cases) {
            var level = 20
            every { audio.isMusicActive } returns true
            every { audio.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { level }
            every { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
            every { audio.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers { level = secondArg() }
            val backing = mutableMapOf<String, Any?>()
            val capture = AudioCapture(audio, fakeSplitSharedPrefs(backing))
            val dialog = AndroidChannelVolumes(context, capture)

            run(capture) {
                dialog.write(AudioManager.STREAM_MUSIC, 11)
                assertEquals(name, 11, level)
            }

            assertEquals(name, 11, level)
            assertTrue("$name leaves markers: $backing", backing.isEmpty())
        }
    }

    private companion object {
        const val STREAM = 17
    }
}
