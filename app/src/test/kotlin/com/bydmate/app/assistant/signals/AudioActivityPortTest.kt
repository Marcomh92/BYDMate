package com.bydmate.app.assistant.signals

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * IR-D6: navigation prompt detection over the real predicate of [AndroidAudioActivityPort]. An
 * ordinary app cannot read a playing state from a playback configuration on Android 10, so a
 * listed guidance configuration counts, except while the assistant itself is speaking.
 */
class AudioActivityPortTest {

    private var previousSeam: (() -> Boolean)? = null

    @Before
    fun setUp() {
        previousSeam = DebugAudioActivitySeam.navigationPromptPlaying
        DebugAudioActivitySeam.navigationPromptPlaying = null
    }

    @After
    fun tearDown() {
        DebugAudioActivitySeam.navigationPromptPlaying = previousSeam
    }

    private fun port(usage: Int, ownSpeechPlaying: Boolean = false): AndroidAudioActivityPort {
        val attributes = mockk<AudioAttributes> { every { this@mockk.usage } returns usage }
        val config = mockk<AudioPlaybackConfiguration> { every { audioAttributes } returns attributes }
        val manager = mockk<AudioManager> { every { activePlaybackConfigurations } returns listOf(config) }
        val appContext = mockk<Context> { every { getSystemService(Context.AUDIO_SERVICE) } returns manager }
        val context = mockk<Context> { every { applicationContext } returns appContext }
        return AndroidAudioActivityPort(context, ownUid = OWN_UID, ownSpeechPlaying = { ownSpeechPlaying })
    }

    @Test
    fun `a listed navigation guidance player is a prompt`() {
        assertTrue(port(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).isNavigationPromptPlaying())
    }

    @Test
    fun `media playback is not a prompt`() {
        assertFalse(port(AudioAttributes.USAGE_MEDIA).isNavigationPromptPlaying())
    }

    @Test
    fun `the assistant's own speech on the guidance usage is not a prompt`() {
        val speaking = port(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, ownSpeechPlaying = true)

        assertFalse(speaking.isNavigationPromptPlaying())
    }

    private companion object {
        const val OWN_UID = 10_123
    }
}
