package com.bydmate.app.voice

import android.media.AudioManager
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.fakeSplitSharedPrefs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * STREAM_MUSIC while the coordinator has paused the player: it goes to [PAUSED_MEDIA_VOLUME] only
 * when the firmware voice mode did not apply and the player is silent, and the level from before is
 * back ahead of every resume.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorPausedVolumeTest {

    private class Car(var volume: Int, val max: Int = 39) {
        val events = mutableListOf<String>()
        var isActive = true
        /** False: the player reports itself active for a while after the pause. */
        var isSilentOnPause = false
        val audioManager: AudioManager = mockk<AudioManager>().also { am ->
            every { am.isMusicActive } answers { isActive }
            every { am.getStreamVolume(AudioManager.STREAM_MUSIC) } answers { volume }
            every { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns max
            every { am.setStreamVolume(AudioManager.STREAM_MUSIC, any(), 0) } answers {
                volume = secondArg()
                events += "set:$volume"
            }
        }
        val pauser = object : MediaPauseController {
            override fun pause(): Boolean {
                events += "pause"
                if (isSilentOnPause) isActive = false
                return true
            }

            override fun resume() {
                events += "resume"
                isActive = true
            }
        }
    }

    private class Rig(
        val car: Car,
        val capture: AudioCapture,
        val duck: AutoVoiceDuck,
        val speaking: MutableStateFlow<Boolean>,
    ) {
        var listen = MediaAction.PAUSE
        var speak = MediaAction.PAUSE
        lateinit var coordinator: AssistantMediaCoordinator

        /** The session start in VoiceController's order. */
        suspend fun startSession(): AutoVoiceDuck.Lease {
            val asksFirmware = duck.mayApply()
            coordinator.enterSession()
            if (!asksFirmware) capture.duckMusic()
            val lease = duck.activate(capture::duckMusic) { saved ->
                capture.restoreMusic(saved)
                coordinator.onSessionLeaseRestore()
            }
            coordinator.onLeaseSettled()
            return lease
        }

        fun endSession(lease: AutoVoiceDuck.Lease) {
            duck.deactivate(lease)
            coordinator.leaveSession()
        }
    }

    private fun TestScope.rig(
        car: Car,
        duck: AutoVoiceDuck = AutoVoiceDuck.OFF,
        ttsStream: Int? = null,
        followsMedia: Boolean = true,
        saved: AssistantOutputMethod? = null,
    ): Rig {
        val capture = AudioCapture(car.audioManager, fakeSplitSharedPrefs(mutableMapOf()))
        val rig = Rig(car, capture, duck, MutableStateFlow(false))
        rig.coordinator = AssistantMediaCoordinator(
            listenAction = { rig.listen },
            speakAction = { rig.speak },
            audioCapture = capture,
            autoVoiceDuck = duck,
            pauser = car.pauser,
            speaking = rig.speaking,
            scope = backgroundScope,
            speakReleaseGraceMs = 0L,
            ttsStreamType = { ttsStream },
            speechFollowsMediaVolume = { followsMedia && !VoiceAudioPrefs.hasOwnVolume(saved, duck.isActive()) },
        )
        return rig
    }

    private fun TestScope.duck(onOn: suspend () -> AutoVoiceReply?) = AutoVoiceDuck(
        setActive = { on -> if (on) onOn() else applied },
        prefs = fakeSplitSharedPrefs(mutableMapOf()),
        scope = duckScope(),
        offRetryDelaysMs = emptyList(),
    )

    private val applied = AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_APPLIED, "ok")

    private fun TestScope.silence(car: Car) {
        car.isActive = false
        advanceTimeBy(150)
        runCurrent()
    }

    @Test fun `unsupported voice mode - 20 only once the player is silent, original back before resume`() =
        assertPausedFallback(original = 30) { AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED, "no") }

    @Test fun `failed voice mode - a quiet level is raised to 20`() =
        assertPausedFallback(original = 8) { AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_FAILED, "boom") }

    @Test fun `timed out voice mode - 20 instead of the duck level`() =
        assertPausedFallback(original = 30) { CompletableDeferred<AutoVoiceReply?>().await() }

    private fun assertPausedFallback(original: Int, onOn: suspend () -> AutoVoiceReply?) = runTest {
        val car = Car(volume = original)
        val rig = rig(car, duck(onOn))

        val lease = rig.startSession()
        runCurrent()
        assertEquals("nothing is written while the player sounds", listOf("pause"), car.events)

        silence(car)
        rig.endSession(lease)
        runCurrent()

        assertEquals(listOf("pause", "set:20", "set:$original", "resume"), car.events)
    }

    @Test fun `a saved voice mode method owns no volume while the voice mode failed`() = runTest {
        for (listen in listOf(MediaAction.PAUSE, MediaAction.DUCK)) {
            val car = Car(volume = 30).apply { isSilentOnPause = true }
            val failing = duck { AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_FAILED, "boom") }
            val rig = rig(car, failing, saved = AssistantOutputMethod.VOICE_MODE_STREAM_17)
            rig.listen = listen

            rig.endSession(rig.startSession())
            runCurrent()

            val expected = if (listen == MediaAction.PAUSE) {
                listOf("pause", "set:20", "set:30", "resume")
            } else {
                listOf("set:1", "set:30")
            }
            assertEquals(listen.name, expected, car.events)
        }
    }

    @Test fun `a player that never falls silent keeps its level`() = runTest {
        val car = Car(volume = 30)
        val rig = rig(car)

        val lease = rig.startSession()
        advanceTimeBy(5_000)
        runCurrent()
        rig.endSession(lease)

        assertEquals(listOf("pause", "resume"), car.events)
    }

    @Test fun `the paused level is clamped to the stream maximum`() = runTest {
        val car = Car(volume = 8, max = 15).apply { isSilentOnPause = true }
        val rig = rig(car)

        rig.endSession(rig.startSession())

        assertEquals(listOf("pause", "set:15", "set:8", "resume"), car.events)
    }

    @Test fun `applied voice mode leaves the volume alone`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car, duck { applied })

        val lease = rig.startSession()
        advanceTimeBy(500)
        rig.endSession(lease)
        runCurrent()

        assertEquals(listOf("pause", "resume"), car.events)
    }

    @Test fun `voice mode applied late brings the original level back at once`() = runTest {
        val gate = CompletableDeferred<AutoVoiceReply?>()
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car, duck { gate.await() })

        rig.startSession()
        assertEquals(20, car.volume)
        gate.complete(applied)
        runCurrent()

        assertEquals(listOf("pause", "set:20", "set:30"), car.events)
    }

    @Test fun `speech outside a session restores the original before resuming`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)

        rig.speaking.value = true
        runCurrent()
        rig.speaking.value = false
        runCurrent()

        assertEquals(listOf("pause", "set:20", "set:30", "resume"), car.events)
    }

    @Test fun `pause to duck and duck to pause restore the original between the two`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car).apply { speak = MediaAction.DUCK }

        val lease = rig.startSession()
        rig.speaking.value = true
        runCurrent()
        assertEquals("original, duck, then resume", listOf("pause", "set:20", "set:30", "set:1", "resume"), car.events)

        rig.speaking.value = false
        runCurrent()
        rig.endSession(lease)

        assertEquals(
            listOf("pause", "set:20", "set:30", "set:1", "resume", "pause", "set:20", "set:30", "resume"),
            car.events,
        )
    }

    @Test fun `a level the driver sets during the hold stays until just before resume`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val lease = rig.startSession()

        car.volume = 33
        rig.speaking.value = true
        runCurrent()
        rig.coordinator.onPrefsChanged()
        assertEquals("not overwritten while the hold lasts", 33, car.volume)
        rig.speaking.value = false
        runCurrent()
        rig.endSession(lease)

        assertEquals(listOf("pause", "set:20", "set:30", "resume"), car.events)
    }

    @Test fun `a level the driver sets before the player is silent is not replaced by 20`() = runTest {
        val car = Car(volume = 30)
        val rig = rig(car)
        val lease = rig.startSession()

        car.volume = 12
        silence(car)
        assertEquals(12, car.volume)
        rig.endSession(lease)

        assertEquals(listOf("pause", "set:30", "resume"), car.events)
    }

    @Test fun `an explicit media volume command becomes the restore level`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val lease = rig.startSession()

        rig.capture.applyExplicitVolume(11)
        rig.coordinator.onPrefsChanged()
        rig.endSession(lease)

        assertEquals(listOf("pause", "set:20", "set:11", "resume"), car.events)
    }

    @Test fun `speech with its own volume leaves the media stream and keeps a driver change`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car, followsMedia = false)
        val lease = rig.startSession()
        assertEquals(30, car.volume)

        car.volume = 25
        rig.endSession(lease)

        assertEquals(25, car.volume)
        assertFalse("no paused level: ${car.events}", "set:20" in car.events)
    }

    @Test fun `speech on the media stream gets 20 without waiting for silence`() = runTest {
        val car = Car(volume = 30)
        val rig = rig(car, ttsStream = AudioManager.STREAM_MUSIC)

        rig.speaking.value = true
        runCurrent()

        assertEquals(listOf("pause", "set:20"), car.events)
    }
}
