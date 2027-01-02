package com.bydmate.app.voice

import android.media.AudioManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A paused player around a phone call: the stream belongs to the car and the resume waits. */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantMediaCoordinatorCallTest : AssistantMediaCoordinatorCarFixture() {

    @Test fun `a hold open when the phone rings - level given back, mute after the call undone, then resume`() =
        assertAfterRingingCall(
            leftByCar = 0,
            expected = listOf("pause", "set:20", "set:30", "set:30", "resume"),
            endVolume = 30,
        )

    @Test fun `a hold open when the phone rings - another level on the stream after the call stays`() =
        assertAfterRingingCall(
            leftByCar = 7,
            expected = listOf("pause", "set:20", "set:30", "resume"),
            endVolume = 7,
        )

    // The session ends during the call; the car then leaves [leftByCar] on the media stream.
    private fun assertAfterRingingCall(leftByCar: Int, expected: List<String>, endVolume: Int) = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val lease = rig.startSession()

        rig.isRinging = true
        advanceTimeBy(600)
        car.volume = 0
        rig.capture.duckMusic()
        rig.isInCall = true
        rig.endSession(lease)
        car.volume = leftByCar // the car changes the stream again
        rig.coordinator.onPrefsChanged()
        rig.isRinging = false
        rig.isInCall = false
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals("no resume yet", listOf("pause", "set:20", "set:30"), car.events)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(expected, car.events)
        assertEquals(endVolume, car.volume)
    }

    @Test fun `the knob turned down while ringing never becomes the restore level`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        // Speech with its own volume: outside a call a knob change would be adopted as media level.
        val rig = rig(car, followsMedia = false)
        val lease = rig.startSession()

        rig.isRinging = true
        advanceTimeBy(600)
        car.volume = 0
        rig.isRinging = false
        advanceTimeBy(3_000)
        runCurrent()
        rig.endSession(lease)

        assertEquals(listOf("pause", "set:30", "resume"), car.events)
    }

    @Test fun `a session during a call writes nothing and takes its baseline after the call`() = runTest {
        val car = Car(volume = 8).apply { isSilentOnPause = true } // 8 is the call's level
        val rig = rig(car)
        rig.isInCall = true
        advanceTimeBy(600)

        val lease = rig.startSession()
        rig.capture.duckMusic()
        assertEquals(listOf("pause"), car.events)

        rig.isInCall = false
        car.volume = 30
        advanceTimeBy(3_000)
        runCurrent()
        rig.endSession(lease)

        assertEquals(listOf("pause", "set:20", "set:30", "resume"), car.events)
    }

    @Test fun `no duck between the end of a call and the hold being taken up again`() = runTest {
        val car = Car(volume = 30)
        val rig = rig(car)
        rig.isInCall = true
        advanceTimeBy(600)
        rig.startSession()
        rig.isInCall = false
        advanceTimeBy(500) // the end of the call is seen

        rig.clockSkewMs = 2_000 // the after-call time is over, the next poll is still to come
        rig.capture.duckMusic()

        assertEquals(30, car.volume)
    }

    @Test fun `a player paused while a call already ran resumes at the end of the phase`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        rig.isInCall = true // may be a state left behind
        advanceTimeBy(600)

        rig.endSession(rig.startSession())

        assertEquals(listOf("pause", "resume"), car.events)
    }

    @Test fun `a second call holds the resume of a player paused during the first`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        rig.isInCall = true
        advanceTimeBy(600)
        val lease = rig.startSession()

        rig.isInCall = false
        advanceTimeBy(600)
        rig.isRinging = true
        advanceTimeBy(600)
        rig.endSession(lease)
        assertFalse("resumed over the ringtone: ${car.events}", "resume" in car.events)

        rig.isRinging = false
        advanceTimeBy(3_500)
        runCurrent()
        assertEquals("resume", car.events.last())
    }

    @Test fun `method set aside while the phone rings writes nothing`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car, followsMedia = false)
        val lease = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)

        rig.speechFollows(true)
        rig.endSession(lease)

        assertEquals(listOf("pause"), car.events)
    }

    @Test fun `method usable again while the phone rings gives the level back once`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val lease = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)

        rig.speechFollows(false)
        assertEquals(30, car.volume)
        car.volume = 0 // the car's own level afterwards
        rig.coordinator.onPrefsChanged()
        rig.endSession(lease)

        assertEquals(listOf("pause", "set:20", "set:30"), car.events)
        assertEquals(0, car.volume)
    }

    // The owner's sequence: a call, the saved method set aside, the knob turned down while ringing.
    @Test fun `method set aside during a call with the knob turned down - media ends at its original level`() =
        runTest {
            val car = Car(volume = 30).apply { isSilentOnPause = true }
            val rig = rig(car, followsMedia = false)
            val lease = rig.startSession()

            rig.isRinging = true
            advanceTimeBy(600)
            rig.speechFollows(true)
            car.volume = 3
            rig.isRinging = false
            advanceTimeBy(3_000)
            runCurrent()
            rig.endSession(lease)

            assertEquals(30, car.volume)
            assertEquals(listOf("pause", "set:20", "set:30", "resume"), car.events)
        }

    // The after-call time may run out at any reading inside the reconcile that holds the resume back.
    @Test fun `a resume held back by a call ending at that moment is not lost`() = runTest {
        for (reading in 1..30) {
            val car = Car(volume = 30).apply { isSilentOnPause = true }
            val rig = rig(car)
            val lease = rig.startSession()
            rig.isRinging = true // no reconcile runs during this call
            advanceTimeBy(600)
            rig.isRinging = false
            advanceTimeBy(600)

            rig.readsUntilTimeJump = reading
            rig.endSession(lease)
            advanceTimeBy(3_000)
            runCurrent()

            assertEquals("time jumps after reading $reading", "resume", car.events.last())
        }
    }

    @Test fun `a player stopped only by focus gets it back after the call, not while it rings`() = runTest {
        val car = Car(volume = 30).apply { canPause = false }
        val rig = rig(car)
        val lease = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)

        rig.endSession(lease)
        rig.isRinging = false
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(listOf("focus", "set:20", "set:30"), car.eventsWithoutPauses())

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("focus", "set:20", "set:30", "abandon@30"), car.eventsWithoutPauses())
    }

    @Test fun `media playing again under a held resume is paused again and resumed later`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val first = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)
        rig.endSession(first)
        car.isActive = true // the driver starts the media by hand

        val second = rig.startSession()
        assertEquals("pause sent again", 2, car.events.count { it == "pause" })
        rig.isRinging = false
        advanceTimeBy(3_500)
        runCurrent()
        rig.endSession(second)

        assertEquals(1, car.events.count { it == "resume" })
        assertEquals("resume", car.events.last())
    }

    @Test fun `a held resume is not forgotten when the next PAUSE phase finds nothing playing`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val first = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)
        rig.endSession(first)

        car.canPause = false // buffering, or the session is briefly gone
        val second = rig.startSession()
        rig.isRinging = false
        advanceTimeBy(3_500)
        runCurrent()
        rig.endSession(second)

        assertEquals(1, car.events.count { it == "resume" })
    }

    // The owner's drive: a saved method with its own volume, then the call, then speech on the media stream.
    @Test fun `the drive - replies, a phone call with a mute, then replies on the media stream`() = runTest {
        val car = Car(volume = 15).apply { isSilentOnPause = true }
        val rig = rig(car, saved = ownVolumeMethod)

        fun reply(session: AutoVoiceDuck.Lease) {
            rig.speaking.value = true
            runCurrent()
            if (rig.ttsStream == AudioManager.STREAM_MUSIC) {
                assertTrue("reply at ${car.volume}: ${car.events}", car.volume >= 20)
            }
            advanceTimeBy(1_000)
            rig.speaking.value = false
            runCurrent()
            rig.endSession(session)
            advanceTimeBy(5_000)
            runCurrent()
        }

        repeat(3) { reply(rig.startSession()) }
        assertEquals("own volume leaves media alone", 15, car.volume)

        val call = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)
        car.volume = 0 // the car mutes the media
        rig.speaking.value = true // the announcement
        runCurrent()
        car.volume = 3 // the driver turns the knob down
        rig.isInCall = true
        rig.speaking.value = false
        runCurrent()
        rig.endSession(call)
        advanceTimeBy(20_000)
        rig.isRinging = false
        rig.isInCall = false
        car.volume = 15 // the car unmutes
        advanceTimeBy(5_000)
        runCurrent()

        rig.ttsStream = AudioManager.STREAM_MUSIC // the saved method now falls back
        repeat(5) { reply(rig.startSession()) }

        val written = car.events.filter { it.startsWith("set:") }.map { it.removePrefix("set:").toInt() }
        assertTrue("written below 15: ${car.events}", written.all { it >= 15 })
        assertEquals(15, car.volume)
        assertEquals("every pause was resumed", "resume", car.events.last())
    }

    @Test fun `ringing for more than two minutes counts as left behind and the player resumes`() = runTest {
        val car = Car(volume = 30).apply { isSilentOnPause = true }
        val rig = rig(car)
        val lease = rig.startSession()
        rig.isRinging = true
        advanceTimeBy(600)
        rig.endSession(lease)

        advanceTimeBy(110_000)
        runCurrent()
        assertFalse("resume" in car.events)

        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(listOf("pause", "set:20", "set:30", "resume"), car.events)
    }
}
