package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U3: [AudioCapture.setDuckLevel]/[AudioCapture.duckForLevel] — the coordinator's volume seams.
 *
 * Adversary angles: the adjust path must never raise the stream above the user's restore level,
 * never mutate depth/pendingRestore/marker (the session teardown owns those), and a failed
 * AudioManager call must leave no half-registered hold behind.
 */
class AudioCaptureMediaLevelTest {

    private class Rig(
        var vol: Int = 20,
        var active: Boolean = true,
        backing: MutableMap<String, Any?> = mutableMapOf(),
        failSets: Boolean = false,
    ) {
        val prefs: SharedPreferences = fakeSplitSharedPrefs(backing)
        val backingMap: MutableMap<String, Any?> = backing
        val audioManager: AudioManager = mockk<AudioManager>().also { am ->
            every { am.isMusicActive } answers { active }
            every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { vol }
            every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
                if (failSets) throw SecurityException("audio boom")
                vol = secondArg()
            }
        }
        val capture = AudioCapture(audioManager, prefs)
    }

    @Test fun `setDuckLevel with no live duck returns false and never touches the stream`() {
        val rig = Rig()

        assertFalse(rig.capture.setDuckLevel(1))

        verify(exactly = 0) { rig.audioManager.setStreamVolume(any(), any(), any()) }
        assertFalse(rig.capture.isDuckActive())
    }

    @Test fun `duckForLevel starts a hold at the target and hands back the pre-duck volume`() {
        val rig = Rig(vol = 20)

        val saved = rig.capture.duckForLevel(1)

        assertEquals(20, saved)
        assertEquals(1, rig.vol)
        assertTrue(rig.capture.isDuckActive())
        assertEquals(20, rig.backingMap[AudioCapture.KEY_PRE_DUCK_VOLUME])
        verify(exactly = 1) { rig.audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0) }
    }

    @Test fun `duckForLevel on a live hold adjusts the level and owns no new hold`() {
        val rig = Rig(vol = 20)
        val saved = rig.capture.duckForLevel(1)

        val second = rig.capture.duckForLevel(0)

        assertNull(second)
        assertEquals(0, rig.vol)
        // The same outer restore still returns the user's own volume; the marker is untouched.
        rig.capture.restoreMusic(saved)
        assertEquals(20, rig.vol)
        assertFalse(rig.backingMap.containsKey(AudioCapture.KEY_PRE_DUCK_VOLUME))
    }

    @Test fun `duckForLevel returns null when nothing is playing`() {
        val rig = Rig(vol = 20, active = false)

        assertNull(rig.capture.duckForLevel(1))

        verify(exactly = 0) { rig.audioManager.setStreamVolume(any(), any(), any()) }
        assertFalse(rig.capture.isDuckActive())
    }

    @Test fun `duckForLevel with includePaused settles the stream while the player is paused`() {
        val rig = Rig(vol = 20, active = false)

        val saved = rig.capture.duckForLevel(1, includePaused = true)

        assertEquals(20, saved)
        assertEquals(1, rig.vol)
    }

    @Test fun `duckForLevel is a no-op when already at or below the target`() {
        val rig = Rig(vol = 1)

        assertNull(rig.capture.duckForLevel(1)) // exactly at the target
        assertNull(rig.capture.duckForLevel(5)) // already below the target

        verify(exactly = 0) { rig.audioManager.setStreamVolume(any(), any(), any()) }
        assertFalse(rig.capture.isDuckActive())
        assertFalse(rig.backingMap.containsKey(AudioCapture.KEY_PRE_DUCK_VOLUME))
    }

    @Test fun `setDuckLevel clamps to the pending restore ceiling`() {
        val rig = Rig(vol = 20)
        rig.capture.duckForLevel(1)
        rig.capture.applyExplicitVolume(5) // the user lowered the volume mid-session

        assertTrue(rig.capture.setDuckLevel(8))

        // Must not raise the stream back above the user's own level.
        assertEquals(5, rig.vol)
    }

    @Test fun `setDuckLevel at the current level succeeds without a redundant set`() {
        val rig = Rig(vol = 20)
        rig.capture.duckForLevel(1)
        assertEquals(1, rig.vol)

        assertTrue(rig.capture.setDuckLevel(1))

        verify(exactly = 1) { rig.audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0) }
    }

    @Test fun `adjusting a live hold never mutates depth restore target or marker`() {
        val rig = Rig(vol = 20)
        val saved = rig.capture.duckForLevel(1)

        assertTrue(rig.capture.setDuckLevel(0))
        assertEquals(20, rig.backingMap[AudioCapture.KEY_PRE_DUCK_VOLUME])

        // The outer restore still returns the user's own 20, proving pendingRestore survived.
        rig.capture.restoreMusic(saved)
        assertEquals(20, rig.vol)
    }

    @Test fun `duckForLevel failure leaves no hold and no marker`() {
        val rig = Rig(vol = 20, failSets = true)

        assertNull(rig.capture.duckForLevel(1))

        assertFalse(rig.capture.isDuckActive())
        assertNull(rig.capture.pendingRestoreVolume())
        assertFalse(rig.backingMap.containsKey(AudioCapture.KEY_PRE_DUCK_VOLUME))
    }

    @Test fun `setDuckLevel failure reports false and keeps the hold`() {
        val rig = Rig(vol = 20)
        rig.capture.duckForLevel(1)
        rig.audioManager.let { am ->
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) } throws SecurityException("boom")
        }

        assertFalse(rig.capture.setDuckLevel(0))

        assertTrue(rig.capture.isDuckActive())
        assertEquals(20, rig.capture.pendingRestoreVolume())
    }

    @Test fun `mute hold restores the pre-duck volume on teardown`() {
        val rig = Rig(vol = 20)

        val saved = rig.capture.duckForLevel(0)
        assertEquals(0, rig.vol)

        rig.capture.restoreMusic(saved)
        assertEquals(20, rig.vol)
        verify(exactly = 1) { rig.audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 20, 0) }
    }
}
