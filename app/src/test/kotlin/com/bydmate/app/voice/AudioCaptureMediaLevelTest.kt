package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioManager
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
@OptIn(ExperimentalCoroutinesApi::class)
class AudioCaptureMediaLevelTest {

    private class Rig(
        var vol: Int = 20,
        var active: Boolean = true,
        backing: MutableMap<String, Any?> = mutableMapOf(),
        var failSets: Boolean = false,
    ) {
        val prefs: SharedPreferences = fakeSplitSharedPrefs(backing)
        val backingMap: MutableMap<String, Any?> = backing
        val writes = mutableListOf<Int>()
        /** True: the head unit accepts a write and does nothing with it. */
        var isIgnoringSets = false
        val audioManager: AudioManager = mockk<AudioManager>().also { am ->
            every { am.isMusicActive } answers { active }
            every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { vol }
            every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 39
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
                if (failSets) throw SecurityException("audio boom")
                writes.add(secondArg())
                if (!isIgnoringSets) vol = secondArg()
            }
        }
        var isInCall = false
        var nowMs = 0L
        val carCall = CarCallTracker({ isInCall }, { isInCall }, { nowMs })
        val capture = AudioCapture(audioManager, prefs, carCall = carCall)

        /** The call ends and the time the car still owns the stream passes. */
        fun endCall() {
            isInCall = false
            carCall.phase()
            nowMs += 2_000
        }
    }

    @Test fun `during a call and 2 s after it nothing is written and no baseline is read`() {
        val rig = Rig(vol = 8) // the call's level
        rig.isInCall = true

        assertNull(rig.capture.duckMusic())
        assertNull(rig.capture.duckForLevel(0, includePaused = true))
        rig.capture.claimPausedMedia(knobSetsAssistantVolume = true)
        rig.capture.setPausedMediaLevel(20)
        assertNull(rig.capture.pendingRestoreVolume())
        assertTrue("markers: ${rig.backingMap}", rig.backingMap.isEmpty())

        rig.isInCall = false
        rig.carCall.phase()
        rig.nowMs += 1_999
        assertNull(rig.capture.duckMusic())
        verify(exactly = 0) { rig.audioManager.setStreamVolume(any(), any(), any()) }

        rig.nowMs += 1
        rig.vol = 30
        assertEquals(30, rig.capture.duckMusic())
    }

    @Test fun `nested ducks open at the start of a call give the level back only once`() {
        val rig = Rig(vol = 30)
        val outer = rig.capture.duckMusic()
        rig.vol = 13
        val inner = rig.capture.duckMusic()
        rig.vol = 1
        rig.isInCall = true
        rig.vol = 0

        rig.capture.restoreMusic(inner)
        val givenBack = rig.vol
        rig.vol = 4 // the car's own level afterwards
        rig.capture.restoreMusic(outer)

        assertEquals(13, givenBack) // the knob turned before the call was adopted
        assertEquals(4, rig.vol)
        assertFalse(rig.backingMap.containsKey(AudioCapture.KEY_PRE_DUCK_VOLUME))
    }

    @Test fun `a level seen during a call never becomes the restore level`() {
        val rig = Rig(vol = 30)
        val saved = rig.capture.duckMusic()
        rig.isInCall = true
        rig.vol = 5 // knob turned down while ringing

        assertEquals(30, rig.capture.pendingRestoreVolume())
        assertFalse(rig.capture.setDuckLevel(0))
        assertEquals(5, rig.vol)
        rig.endCall()
        rig.capture.restoreMusic(saved)

        assertEquals(30, rig.vol)
    }

    @Test fun `a duck taken after a call keeps the restore level of the stack that saw the call`() {
        val rig = Rig(vol = 30)
        val outer = rig.capture.duckMusic()
        rig.isInCall = true
        rig.capture.detectManualVolumeChange()
        rig.vol = 12 // left behind by the car
        rig.endCall()
        rig.capture.detectManualVolumeChange() // the coordinator's reconcile looks first

        val inner = rig.capture.duckMusic()
        rig.capture.restoreMusic(inner)
        rig.capture.restoreMusic(outer)

        assertEquals(30, rig.vol)
    }

    @Test fun `a deferred stuck restore runs before the first new hold or duck reads its baseline`() {
        val takers: List<Pair<String, AudioCapture.() -> (() -> Unit)>> = listOf(
            "paused hold" to {
                claimPausedMedia(knobSetsAssistantVolume = true)
                ({ releasePausedMedia() })
            },
            "duck" to {
                val saved = duckMusic()
                ({ restoreMusic(saved) })
            },
        )
        for ((name, take) in takers) {
            val rig = Rig(vol = 1, backing = mutableMapOf(AudioCapture.KEY_PRE_DUCK_VOLUME to 30))
            rig.isInCall = true
            rig.capture.restoreStuckDuck()
            rig.endCall() // the watcher has not run yet

            val release = rig.capture.take()
            val restoreTarget = rig.capture.pendingRestoreVolume()
            release()

            assertEquals(name, 30, restoreTarget)
            assertEquals(name, 30, rig.vol)
        }
    }

    // --- What a call leaves to make good: media at 30, a hold at 20 or a duck at 1 on the stream. ---

    /** Each takes the stream and returns its release. */
    private val owners: List<Pair<Int, AudioCapture.() -> (() -> Unit)>> = listOf(
        20 to {
            claimPausedMedia(knobSetsAssistantVolume = true)
            setPausedMediaLevel(20)
            ({ releasePausedMedia() })
        },
        1 to {
            val saved = duckMusic()
            ({ restoreMusic(saved) })
        },
    )

    /** Runs the call watcher while the call clock and the virtual time pass together. */
    private fun TestScope.pass(rig: Rig, ms: Long) {
        repeat((ms / 500).toInt()) {
            rig.nowMs += 500
            advanceTimeBy(500)
            runCurrent()
        }
    }

    private fun TestScope.watched(rig: Rig): Rig {
        backgroundScope.launch { rig.capture.watchCarCall() }
        runCurrent()
        return rig
    }

    /** The owner releases during a call; [isIgnored] makes the head unit drop that write. */
    private fun TestScope.releasedInCall(
        take: AudioCapture.() -> (() -> Unit),
        isIgnored: Boolean,
    ): Rig {
        val rig = watched(Rig(vol = 30))
        val release = rig.capture.take()
        rig.isInCall = true
        rig.isIgnoringSets = isIgnored
        release()
        rig.isIgnoringSets = false
        rig.writes.clear()
        rig.isInCall = false
        return rig
    }

    @Test fun `a give-back the head unit ignored is written after the call, another level stays`() = runTest {
        for ((level, take) in owners) {
            val rig = releasedInCall(take, isIgnored = true)
            assertEquals("level $level", level, rig.vol)

            pass(rig, 4_000)
            assertEquals("level $level", listOf(30), rig.writes)
            rig.vol = 7
            pass(rig, 12_000)

            assertEquals("level $level", listOf(30), rig.writes)
        }
    }

    @Test fun `a pre-call level the head unit puts back after the call is replaced by the original`() = runTest {
        for ((level, take) in owners) {
            for (delayMs in listOf(1_000L, 5_000L)) {
                val rig = releasedInCall(take, isIgnored = false)

                pass(rig, delayMs)
                rig.vol = level
                pass(rig, 3_000)

                assertEquals("level $level after $delayMs ms", 30, rig.vol)
            }
        }
    }

    @Test fun `another level on the stream after the call is left alone and no markers remain`() = runTest {
        for ((level, take) in owners) {
            val rig = releasedInCall(take, isIgnored = false)
            rig.vol = 7

            pass(rig, 15_000)

            assertEquals("level $level", emptyList<Int>(), rig.writes)
            assertEquals("level $level", 7, rig.vol)
            assertTrue("level $level: ${rig.backingMap}", rig.backingMap.isEmpty())
        }
    }

    @Test fun `process death with a level owed restores over the leftover only`() = runTest {
        for ((level, take) in owners) {
            for ((found, expected) in listOf(level to 30, 7 to 7)) {
                val rig = releasedInCall(take, isIgnored = true)
                rig.vol = found
                val noCall = CarCallTracker({ false }, { false }, { 0L })

                val backing = rig.backingMap.toMutableMap()
                AudioCapture(rig.audioManager, fakeSplitSharedPrefs(backing), carCall = noCall).restoreStuckDuck()

                assertEquals("level $level, found $found", expected, rig.vol)
                assertFalse(backing.containsKey(AudioCapture.KEY_CALL_RESTORE_LEVEL))
            }
        }
    }

    // --- The car mutes before the call is noticed, or unmutes late. ---

    /** A duck, and a hold whose knob is the media volume: both adopt what they read. */
    private val adopters: List<Pair<String, AudioCapture.() -> (() -> Unit)>> = listOf(
        "duck" to owners[1].second,
        "own-volume hold" to {
            claimPausedMedia(knobSetsAssistantVolume = false)
            ({ releasePausedMedia() })
        },
    )

    @Test fun `a mute read by a reconcile just before the call is noticed is not restored`() {
        for ((name, take) in adopters) {
            val rig = Rig(vol = 30)
            val release = rig.capture.take()
            rig.vol = 0
            rig.capture.detectManualVolumeChange()
            rig.nowMs += 2_000
            rig.isInCall = true

            release()

            assertEquals(name, 30, rig.vol)
        }
    }

    @Test fun `a mute read by the release - the original is back when the car returns our duck level`() = runTest {
        val rig = watched(Rig(vol = 30))
        val saved = rig.capture.duckMusic()
        rig.vol = 0
        rig.capture.restoreMusic(saved)
        rig.nowMs += 2_000
        rig.isInCall = true
        pass(rig, 1_000)

        rig.isInCall = false
        rig.vol = 1
        pass(rig, 4_000)

        assertEquals(30, rig.vol)
    }

    @Test fun `a mute left after a call is undone once and the knob has the last word`() = runTest {
        for ((level, take) in owners) {
            val rig = releasedInCall(take, isIgnored = false)
            rig.vol = 0
            pass(rig, 3_000)
            assertEquals("level $level, still muted", 30, rig.vol)

            rig.vol = level // the head unit puts its pre-call level back after all
            pass(rig, 1_000)
            assertEquals("level $level, put back late", 30, rig.vol)

            rig.vol = 0 // the driver turns media off
            pass(rig, 12_000)
            assertEquals("level $level, turned down", 0, rig.vol)
        }
    }

    @Test fun `a knob turn around a call survives later ducks and holds, a remaining mute does not`() = runTest {
        for (isTurnedAfterCall in listOf(false, true)) {
            for ((found, expected) in listOf(8 to 8, 0 to 25)) {
                for (takers in listOf(owners, owners.reversed())) {
                    val name = "found $found, after call $isTurnedAfterCall, first at ${takers[0].first}"
                    val rig = watched(Rig(vol = 25))
                    pass(rig, 7_000)
                    rig.isInCall = true
                    pass(rig, 1_000)
                    if (!isTurnedAfterCall) rig.vol = found
                    rig.isInCall = false
                    pass(rig, 500)
                    if (isTurnedAfterCall) rig.vol = found

                    pass(rig, 2_500) // 3 s after the call
                    takers[0].second(rig.capture)()
                    pass(rig, 6_000) // 9 s after the call
                    takers[1].second(rig.capture)()

                    assertEquals(name, expected, rig.vol)
                }
            }
        }
    }

    @Test fun `a short duck or hold after the call does not end the claim on a late head unit level`() = runTest {
        for ((level, take) in owners) {
            for ((shortLevel, takeShort) in owners) {
                val rig = releasedInCall(take, isIgnored = false)
                pass(rig, 3_000)
                rig.capture.takeShort()()
                pass(rig, 5_000)

                rig.vol = level // the head unit restores its own level 8 s after the call
                pass(rig, 3_000)

                assertEquals("level $level, short one at $shortLevel", 30, rig.vol)
            }
        }
    }

    @Test fun `a head unit that ignores the give-back and restores its level again is corrected again`() = runTest {
        for ((level, take) in owners) {
            val rig = releasedInCall(take, isIgnored = true)
            pass(rig, 5_000)
            assertEquals("level $level, first", 30, rig.vol)

            rig.vol = level
            pass(rig, 3_000)
            assertEquals("level $level, again", 30, rig.vol)

            pass(rig, 12_000) // the window is over
            rig.writes.clear()
            rig.vol = level
            pass(rig, 3_000)

            assertEquals("level $level, after the window", emptyList<Int>(), rig.writes)
        }
    }

    // The release reads the car's mute and writes that 0 itself, before the call is noticed.
    @Test fun `a mute read by the release - the original comes back when the stream stays at 0`() = runTest {
        for ((name, take) in adopters) {
            val rig = watched(Rig(vol = 30))
            val release = rig.capture.take()
            rig.vol = 0
            release() // reads the mute and writes it back
            rig.nowMs += 2_000
            rig.isInCall = true
            pass(rig, 1_000)

            rig.isInCall = false
            pass(rig, 15_000)

            assertEquals(name, 30, rig.vol)
        }
    }

    @Test fun `a knob turn just before a call is kept`() {
        val rig = Rig(vol = 30)
        val saved = rig.capture.duckMusic()
        rig.vol = 12
        rig.capture.detectManualVolumeChange()
        rig.nowMs += 1_000
        rig.isInCall = true

        rig.capture.restoreMusic(saved)

        assertEquals(12, rig.vol)
    }

    @Test fun `a hold taken while the car is still muted after a call ends at the level from before`() = runTest {
        for (isKnobForAssistant in listOf(true, false)) {
            val rig = watched(Rig(vol = 30))
            pass(rig, 7_000) // the level is seen while nothing owns the stream
            rig.isInCall = true
            rig.vol = 0
            pass(rig, 2_000)
            rig.isInCall = false
            pass(rig, 6_000)

            rig.capture.claimPausedMedia(knobSetsAssistantVolume = isKnobForAssistant)
            rig.capture.releasePausedMedia()

            assertEquals("knob for assistant $isKnobForAssistant", 30, rig.vol)
        }
    }

    @Test fun `an explicit command during a call replaces a deferred stuck restore`() = runTest {
        val rig = watched(Rig(vol = 1, backing = mutableMapOf(AudioCapture.KEY_PRE_DUCK_VOLUME to 30)))
        rig.isInCall = true
        rig.capture.restoreStuckDuck()

        rig.capture.applyExplicitVolume(11)
        rig.isInCall = false
        pass(rig, 5_000)

        assertEquals(listOf(11), rig.writes)
        assertTrue("markers: ${rig.backingMap}", rig.backingMap.isEmpty())
    }

    @Test fun `an explicit command during a call replaces an owed level`() = runTest {
        val rig = watched(Rig(vol = 30))
        rig.capture.claimPausedMedia(knobSetsAssistantVolume = true)
        rig.capture.setPausedMediaLevel(20)
        rig.isInCall = true
        rig.capture.releasePausedMedia()
        rig.capture.applyExplicitVolume(11)
        rig.writes.clear()

        rig.isInCall = false
        rig.vol = 20 // the head unit puts its pre-call level back
        pass(rig, 8_000)

        assertEquals(emptyList<Int>(), rig.writes)
        assertTrue("markers: ${rig.backingMap}", rig.backingMap.isEmpty())
    }

    @Test fun `an explicit volume command works during a call and is what gets given back`() {
        val rig = Rig(vol = 30)
        val saved = rig.capture.duckMusic()
        rig.isInCall = true

        rig.capture.applyExplicitVolume(11)
        assertEquals(11, rig.vol)
        rig.capture.restoreMusic(saved)

        assertEquals(11, rig.vol)
    }

    @Test fun `stuck duck recovery at service start waits for the call to end`() = runTest {
        val rig = Rig(vol = 1, backing = mutableMapOf(AudioCapture.KEY_PRE_DUCK_VOLUME to 30))
        rig.isInCall = true

        rig.capture.restoreStuckDuck()
        backgroundScope.launch { rig.capture.watchCarCall() }
        advanceTimeBy(600)
        assertEquals(1, rig.vol)

        rig.isInCall = false
        advanceTimeBy(600)
        rig.nowMs += 2_000
        advanceTimeBy(600)

        assertEquals(30, rig.vol)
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
