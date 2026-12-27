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
        var failSets: Boolean = false,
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

    // A new AudioCapture over the same prefs is the service start after a process death.
    private fun Rig.restart() = AudioCapture(audioManager, prefs).restoreStuckDuck()

    @Test fun `process death during an open paused hold restores the original from any level`() {
        for (liveLevel in listOf(20, 33)) {
            val rig = Rig(vol = 30)
            rig.capture.claimPausedMedia(knobSetsAssistantVolume = true)
            rig.capture.setPausedMediaLevel(20)
            rig.vol = liveLevel

            rig.restart()

            assertEquals("live level $liveLevel", 30, rig.vol)
            assertTrue("markers cleared", rig.backingMap.isEmpty())
        }
    }

    @Test fun `a hold marker from before a reboot restores only over the level it set itself`() {
        for ((liveLevel, expected) in listOf(20 to 30, 33 to 33)) {
            val rig = Rig(vol = 30)
            rig.capture.claimPausedMedia(knobSetsAssistantVolume = true)
            rig.capture.setPausedMediaLevel(20)
            // The wall clock moved on an hour while the uptime clock did not: another boot.
            val written = rig.backingMap[AudioCapture.KEY_PAUSED_MEDIA_WALL_MS] as Long
            rig.backingMap[AudioCapture.KEY_PAUSED_MEDIA_WALL_MS] = written - 3_600_000L
            rig.vol = liveLevel

            rig.restart()

            assertEquals("live level $liveLevel", expected, rig.vol)
            assertTrue("markers cleared", rig.backingMap.isEmpty())
        }
    }

    // Original 30, hold at 20, and the release write is rejected.
    private fun rigWithFailedRelease() = Rig(vol = 30).apply {
        capture.claimPausedMedia(knobSetsAssistantVolume = true)
        capture.setPausedMediaLevel(20)
        failSets = true
        capture.releasePausedMedia()
        failSets = false
    }

    @Test fun `a failed restore is made good by the next hold unless a newer level replaced it`() {
        val between: List<Triple<String, Rig.() -> Unit, Int>> = listOf(
            Triple("nothing", {}, 30),
            Triple("driver knob", { vol = 25 }, 25),
            Triple("volume command", { capture.applyExplicitVolume(11) }, 11),
        )
        for ((name, change, expected) in between) {
            val rig = rigWithFailedRelease()
            rig.change()

            rig.capture.claimPausedMedia(knobSetsAssistantVolume = true)
            rig.capture.setPausedMediaLevel(20)
            rig.capture.releasePausedMedia()

            assertEquals(name, expected, rig.vol)
        }
    }

    @Test fun `process death after the hold closed changes nothing`() {
        val rig = Rig(vol = 30)
        rig.capture.claimPausedMedia(knobSetsAssistantVolume = true)
        rig.capture.setPausedMediaLevel(20)
        rig.capture.releasePausedMedia()
        rig.vol = 25

        rig.restart()

        assertEquals(25, rig.vol)
    }

    @Test fun `a hold over speech with its own volume leaves no death marker`() {
        val rig = Rig(vol = 30)
        rig.capture.claimPausedMedia(knobSetsAssistantVolume = false)
        rig.vol = 25

        rig.restart()

        assertEquals(25, rig.vol)
        assertFalse(rig.backingMap.containsKey(AudioCapture.KEY_PAUSED_MEDIA_HOLD))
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
