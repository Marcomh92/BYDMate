package com.bydmate.app.voice

import android.media.AudioManager
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.fakeSplitSharedPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * STREAM_MUSIC while the coordinator has paused the player: it goes to [PAUSED_MEDIA_VOLUME] only
 * when the firmware voice mode did not apply and the player is silent, and the level from before is
 * back ahead of every resume. Also the cases where nothing can be paused (transient focus instead of
 * a duck).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorPausedVolumeTest : AssistantMediaCoordinatorCarFixture() {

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

    // The case from the car: media already paused, only our own sound keeps the stream "active".
    @Test fun `nothing pausable - no duck owner lowers media, with a saved method and after it is set aside`() =
        runTest {
            val car = Car(volume = 30).apply {
                canPause = false
                isSilencedByFocus = false
            }
            val rig = rig(car, followsMedia = false)

            val lease = rig.startSession() // includes VoiceController's early duck and the lease duck
            rig.capture.duckMusic() // the capture window
            rig.capture.duckForLevel(0) // an automation or the session policy
            rig.speaking.value = true
            runCurrent()
            assertEquals("speech has its own volume", 30, car.volume)

            rig.isFollowingMedia = true
            rig.ttsStream = AudioManager.STREAM_MUSIC
            rig.coordinator.onPrefsChanged()
            rig.capture.duckMusic()
            assertEquals("speech follows the media volume", 20, car.volume)

            rig.speaking.value = false
            runCurrent()
            rig.capture.duckMusic()
            advanceTimeBy(2_500)
            runCurrent()
            rig.endSession(lease)

            assertEquals(listOf("set:20", "set:30"), car.events.filter { it.startsWith("set:") })
        }

    @Test fun `nothing pausable - focus stops the player and the level is back before focus is given back`() =
        runTest {
            val car = Car(volume = 30).apply { canPause = false }
            val rig = rig(car)

            rig.endSession(rig.startSession())

            assertEquals(listOf("focus", "set:20", "set:30", "abandon@30"), car.eventsWithoutPauses())
        }

    @Test fun `nothing pausable and nothing playing takes no focus`() = runTest {
        val car = Car(volume = 30).apply {
            canPause = false
            isActive = false
        }
        val rig = rig(car)

        rig.endSession(rig.startSession())

        assertEquals(listOf("set:20", "set:30"), car.eventsWithoutPauses())
    }

    @Test fun `nothing pausable and a player that ignores focus keeps its level`() = runTest {
        val car = Car(volume = 30).apply {
            canPause = false
            isSilencedByFocus = false
        }
        val rig = rig(car)

        val lease = rig.startSession()
        advanceTimeBy(5_000)
        runCurrent()
        rig.endSession(lease)

        assertEquals(listOf("focus", "abandon@30"), car.eventsWithoutPauses())
    }

    @Test fun `a later successful pause does not give the focus back at the paused level`() = runTest {
        val car = Car(volume = 30).apply { canPause = false }
        val rig = rig(car)
        val lease = rig.startSession()

        car.canPause = true // another player started playing during the session
        rig.speaking.value = true
        runCurrent()

        assertFalse("focus given back at 20: ${car.events}", "abandon@20" in car.events)
        rig.speaking.value = false
        runCurrent()
        rig.endSession(lease)
    }

    @Test fun `method set aside under an open hold - 20 with a crash marker and the knob is the assistant's`() =
        runTest {
            val car = Car(volume = 30).apply { isSilentOnPause = true }
            val rig = rig(car, followsMedia = false)
            val lease = rig.startSession()

            rig.speechFollows(true)
            assertEquals(20, car.volume)
            assertEquals(20, rig.backing[AudioCapture.KEY_PAUSED_MEDIA_LEVEL])

            // The service start after a process death, on a copy of the prefs.
            val noCall = CarCallTracker({ false }, { false }, { 0L })
            val prefs = fakeSplitSharedPrefs(rig.backing.toMutableMap())
            AudioCapture(car.audioManager, prefs, carCall = noCall).restoreStuckDuck()
            assertEquals("restored after a death", 30, car.volume)

            car.volume = 5
            rig.endSession(lease)
            assertEquals(30, car.volume)
        }

    @Test fun `method usable again under an open hold - original back at once and the knob is media`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val lease = rig.startSession()

        rig.speechFollows(false)
        assertEquals(30, car.volume)
        val markers = listOf(
            AudioCapture.KEY_PRE_DUCK_VOLUME,
            AudioCapture.KEY_PAUSED_MEDIA_HOLD,
            AudioCapture.KEY_PAUSED_MEDIA_LEVEL,
        )
        assertEquals(emptyList<String>(), markers.filter { it in rig.backing })

        car.volume = 25
        rig.endSession(lease)
        assertEquals(25, car.volume)
    }

    @Test fun `voice mode applied late with focus held - original back before focus is given back`() = runTest {
        val gate = CompletableDeferred<AutoVoiceReply?>()
        val car = Car(volume = 30).apply { canPause = false }
        val rig = rig(car, duck { gate.await() })
        rig.startSession() // the firmware does not answer in time: focus and 20
        assertEquals(20, car.volume)

        gate.complete(applied)
        runCurrent()

        assertEquals(listOf("focus", "set:20", "set:30", "abandon@30"), car.eventsWithoutPauses())
    }

    @Test fun `saved method that opened on the media stream - 20 and the knob is not kept as media level`() =
        runTest {
            val car = Car(volume = 30).apply { isSilentOnPause = true }
            val rig = rig(car, ttsStream = AudioManager.STREAM_MUSIC, saved = ownVolumeMethod)
            val lease = rig.startSession()

            rig.speaking.value = true
            runCurrent()
            assertEquals(20, car.volume)
            car.volume = 35
            rig.speaking.value = false
            runCurrent()
            rig.endSession(lease)

            assertEquals(30, car.volume)
        }

    @Test fun `saved method on the media stream - a reply after a listen duck is not left at the duck level`() =
        runTest {
            val car = Car(volume = 30).apply { isSilentOnPause = true }
            val rig = rig(car, ttsStream = AudioManager.STREAM_MUSIC, saved = ownVolumeMethod)
            rig.listen = MediaAction.DUCK
            val lease = rig.startSession()

            rig.speaking.value = true
            runCurrent()

            assertEquals(20, car.volume)
            rig.speaking.value = false
            runCurrent()
            rig.endSession(lease)
            assertEquals(30, car.volume)
        }

    @Test fun `a knob turn not yet seen when the hold starts following the assistant is restored`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car, followsMedia = false)
        val lease = rig.startSession()

        car.volume = 25 // no reconcile sees this
        rig.speechFollows(true)
        assertEquals(20, car.volume)
        rig.endSession(lease)

        assertEquals(25, car.volume)
    }

    @Test fun `active voice mode on a media stream track is its own volume - a knob turn stays`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(
            car,
            duck { applied },
            ttsStream = AudioManager.STREAM_MUSIC,
            saved = AssistantOutputMethod.VOICE_MODE_STREAM_17,
        )
        val lease = rig.startSession()
        runCurrent()

        rig.speaking.value = true
        runCurrent()
        car.volume = 35
        rig.speaking.value = false
        runCurrent()
        rig.endSession(lease)
        runCurrent()

        assertEquals(35, car.volume)
        assertFalse("no paused level: ${car.events}", "set:20" in car.events)
    }

    // The mirror of "no resume while the shared-stream speak phase holds transient focus".
    @Test fun `focus taken as a MUTE substitute is not given back by the following PAUSE phase`() = runTest {
        val car = Car(volume = 30).apply { canPause = false }
        val rig = rig(car, ttsStream = AudioManager.STREAM_MUSIC)
        rig.speak = MediaAction.MUTE
        rig.speaking.value = true
        runCurrent()
        rig.coordinator.enterSession()

        rig.speaking.value = false // the listen phase pauses
        runCurrent()
        assertFalse("given back early: ${car.events}", car.events.any { it.startsWith("abandon") })

        rig.coordinator.leaveSession()
        assertEquals("abandon@30", car.events.last())
    }
}
