package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10

/** Placing a speaker with the two cabin microphones and the session claim built on it. */
class SpeakerClaimTest {

    private var claim = SpeakerClaim()
    private var next = 0

    private fun hear(vararg frames: CabinFrame): PhraseTiming {
        val first = next
        frames.forEach { claim.onFrame(it); next++ }
        return PhraseTiming(first, next - 1, closedAtNs = 0L)
    }

    private fun CabinSound.phrase(seat: SpeakerSeat, frames: Int = 10): PhraseTiming {
        hear(*Array(8) { quiet() })
        return hear(*Array(frames) { speech(seat) })
    }

    private fun reading(sound: CabinSound, frames: Int = 5, frame: CabinSound.() -> CabinFrame): SeatReading? =
        SeatLocator.read(List(frames) { sound.frame().evidence }, noise = null)

    // --- The locator ---

    @Test fun `the delays and levels measured in the car name the right seat`() {
        val driver = reading(CabinSound()) { speech(SpeakerSeat.DRIVER) }!!
        val passenger = reading(CabinSound()) { speech(SpeakerSeat.PASSENGER) }!!

        assertEquals(SpeakerSeat.DRIVER, driver.seat)
        assertEquals(2.0, driver.lag, 0.3)
        assertEquals(0.9, driver.levelDb, 0.3)
        assertEquals(SpeakerSeat.PASSENGER, passenger.seat)
        assertEquals(-4.0, passenger.lag, 0.3)
        assertEquals(-2.1, passenger.levelDb, 0.3)
    }

    @Test fun `a voice from between the seats is not given to either`() {
        val middle = reading(CabinSound()) { speech(lag = -1, levelDb = -0.6) }

        assertNotNull(middle)
        assertNull(middle!!.seat)
    }

    @Test fun `noise that differs per microphone gives no reading`() {
        assertNull(reading(CabinSound(noise = 300.0)) { quiet() })
    }

    @Test fun `both microphones lose their offset and keep the voice`() {
        val splitter = CabinFrameSplitter()
        val input = ShortArray(3200) { i -> (1000 + 500 * (1 + i % 2) * (i / 2 % 8 / 4)).toShort() }
        splitter.split(input, input.size)
        val frame = splitter.split(input, input.size)

        for ((pcm, swing) in listOf(frame.pcm to 200, frame.passengerPcm to 400)) {
            assertEquals(1600, pcm.size)
            assertEquals("offset removed", 0.0, pcm.average(), 5.0)
            assertTrue("the voice stays", pcm.max() > swing && pcm.min() < -swing)
        }
    }

    // --- The claim ---

    @Test fun `the first speaker claims and the other seat is refused until a new session`() {
        val sound = CabinSound()

        val first = sound.phrase(SpeakerSeat.PASSENGER)
        assertTrue(claim.accepts(first))
        assertEquals(SpeakerSeat.PASSENGER, claim.owner)
        assertEquals(SpeakerSeat.PASSENGER, claim.speakerOf(first.firstFrame))

        assertFalse(claim.accepts(sound.phrase(SpeakerSeat.DRIVER)))
        assertTrue(claim.accepts(sound.phrase(SpeakerSeat.PASSENGER)))
        assertEquals(SpeakerSeat.PASSENGER, claim.owner)
        assertNull("a new session starts free", SpeakerClaim().owner)
    }

    @Test fun `steady cabin noise as loud as the voice does not swap the seats`() {
        // Road noise from ahead reaches both microphones alike; it is taken out as the quiet frames.
        val sound = CabinSound(noise = 120.0)

        assertTrue(claim.accepts(sound.phrase(SpeakerSeat.DRIVER, frames = 15)))
        assertEquals(SpeakerSeat.DRIVER, claim.owner)
        assertFalse(claim.accepts(sound.phrase(SpeakerSeat.PASSENGER, frames = 15)))
    }

    @Test fun `the other seat is refused from its first word on and the claimant is not kept waiting`() {
        val sound = CabinSound()
        claim.accepts(sound.phrase(SpeakerSeat.DRIVER))

        val other = sound.phrase(SpeakerSeat.PASSENGER, frames = 6)
        for (last in other.firstFrame..other.lastFrame) assertFalse(claim.isHeard(other.firstFrame, last))
        val own = sound.phrase(SpeakerSeat.DRIVER, frames = 1)
        assertTrue(claim.isHeard(own.firstFrame, own.firstFrame))
    }

    @Test fun `speech that cannot be placed is listened to and counts as the claimant's`() {
        val sound = CabinSound()
        claim.accepts(sound.phrase(SpeakerSeat.DRIVER))

        hear(*Array(8) { sound.quiet() })
        val unclear = hear(*Array(6) { sound.speech(lag = -1, levelDb = -0.6) })

        assertTrue(claim.isHeard(unclear.firstFrame, unclear.lastFrame))
        assertTrue(claim.accepts(unclear))
        assertEquals(SpeakerSeat.DRIVER, claim.speakerOf(unclear.firstFrame))
    }

    // --- Both people at once ---

    private fun CabinSound.claimedBy(seat: SpeakerSeat) {
        assertTrue(claim.accepts(phrase(seat)))
        hear(*Array(8) { quiet() })
    }

    /** How many dB the claimant's tone stands above the other one in what is recognised. */
    private fun margin(phrase: PhraseTiming, own: Double, other: Double): Double {
        val size = (phrase.lastFrame - phrase.firstFrame + 1) * CabinSound.FRAME
        val sound = claim.audio(phrase, FloatArray(size))
        return 10 * log10(CabinSound.strength(sound, own) / CabinSound.strength(sound, other))
    }

    @Test fun `when both talk only the claimant is let through`() {
        for ((seat, own, other) in listOf(Triple(SpeakerSeat.PASSENGER, 1300.0, 700.0), Triple(SpeakerSeat.DRIVER, 700.0, 1300.0))) {
            claim = SpeakerClaim()
            next = 0
            val sound = CabinSound()
            sound.claimedBy(seat)
            val phrase = hear(*Array(12) { sound.both(driverTone = 700.0, passengerTone = 1300.0) })

            assertTrue("$seat", claim.isHeard(phrase.firstFrame, phrase.lastFrame))
            assertTrue("$seat", claim.accepts(phrase))
            assertEquals(seat, claim.speakerOf(phrase.firstFrame))
            assertTrue("whole phrase", claim.audio(phrase, FloatArray(12 * 1600)).size >= 12 * 1600)
            val margin = margin(phrase, own, other)
            assertTrue("$seat: $margin dB", margin > 12)
        }
    }

    @Test fun `words of the other person right after the claimant's are taken out`() {
        val sound = CabinSound()
        sound.claimedBy(SpeakerSeat.PASSENGER)
        val own = Array(10) { sound.speech(SpeakerSeat.PASSENGER, tone = 1300.0) }
        val other = Array(20) { sound.speech(SpeakerSeat.DRIVER, tone = 700.0) }
        val phrase = hear(*own, *other)

        assertTrue(claim.accepts(phrase))
        val margin = margin(phrase, own = 1300.0, other = 700.0)
        assertTrue("$margin dB", margin > 20)
    }

    @Test fun `a short command survives the other person talking through and after it`() {
        val sound = CabinSound()
        sound.claimedBy(SpeakerSeat.DRIVER)
        val command = Array(6) { sound.both(driverTone = 700.0, passengerTone = 1300.0) }
        val phrase = hear(*command, *Array(14) { sound.speech(SpeakerSeat.PASSENGER, tone = 1300.0) })

        assertTrue(claim.accepts(phrase))
        assertEquals(SpeakerSeat.DRIVER, claim.speakerOf(phrase.firstFrame))
        val margin = margin(phrase, own = 700.0, other = 1300.0)
        assertTrue("$margin dB", margin > 6)
    }

    @Test fun `the recognizer hears silence once only the other person talks on`() {
        val sound = CabinSound()
        sound.claimedBy(SpeakerSeat.PASSENGER)
        fun loudness(frame: CabinFrame) = NoiseEndpointer.rms(claim.onFrame(frame)!!).also { next++ }

        val own = List(6) { loudness(sound.speech(SpeakerSeat.PASSENGER)) }.average()
        val other = List(10) { loudness(sound.speech(SpeakerSeat.DRIVER)) }.drop(5).max()
        assertTrue("$other against $own", other < own / 10)
    }

    @Test fun `the first person to speak claims although the other one joins in louder`() {
        val sound = CabinSound()
        hear(*Array(8) { sound.quiet() })
        val first = next
        repeat(6) {
            hear(sound.speech(SpeakerSeat.PASSENGER))
            assertTrue(claim.isHeard(first, next - 1))
        }
        hear(*Array(14) { sound.speech(SpeakerSeat.DRIVER) })
        val phrase = PhraseTiming(first, next - 1, 0L)

        assertTrue(claim.accepts(phrase))
        assertEquals(SpeakerSeat.PASSENGER, claim.owner)
        assertEquals(SpeakerSeat.PASSENGER, claim.speakerOf(first))
    }

    @Test fun `a seat that sounds unlike the measured one is suppressed better once heard`() {
        val sound = CabinSound()
        // The driver leans over: 1 sample and 0.6 dB away from what was measured.
        fun leaning() = sound.speech(lag = 3, levelDb = 1.5)
        fun residue(acoustics: SeatAcoustics): Double {
            val beam = SeatBeam(acoustics, SpeakerSeat.PASSENGER, leaning())
            return List(5) { beam.next(leaning()) }.sumOf { it.own }
        }
        val acoustics = SeatAcoustics()
        val before = residue(acoustics)
        acoustics.learn(SpeakerSeat.DRIVER, List(10) { leaning() })
        val after = residue(acoustics)

        assertTrue("$after against $before", after < before)
        val passenger = List(5) { sound.speech(SpeakerSeat.PASSENGER) }
        val beam = SeatBeam(acoustics, SpeakerSeat.PASSENGER, passenger.first())
        val change = passenger.drop(1).sumOf { beam.next(it).pcm.sumOf { s -> s.toDouble() * s } } /
            passenger.drop(1).sumOf { it.passengerPcm.sumOf { s -> s.toDouble() * s } }
        assertEquals("the wanted voice passes unchanged", 1.0, change, 0.15)
    }

    @Test fun `while the phone rings both seats are heard and nobody claims`() {
        val sound = CabinSound()
        var isRinging = false
        val claim = SpeakerClaim { isRinging }
        fun phrase(seat: SpeakerSeat): PhraseTiming {
            val first = next
            repeat(8) { claim.onFrame(sound.quiet()) }
            repeat(8) { claim.onFrame(sound.speech(seat)) }
            next += 16
            return PhraseTiming(first + 8, next - 1, 0L)
        }

        isRinging = true
        assertTrue(claim.accepts(phrase(SpeakerSeat.PASSENGER)))
        assertNull(claim.owner)

        isRinging = false
        assertTrue(claim.accepts(phrase(SpeakerSeat.PASSENGER)))
        val driver = phrase(SpeakerSeat.DRIVER)
        assertFalse(claim.accepts(driver))

        isRinging = true
        assertTrue(claim.isHeard(driver.firstFrame, driver.lastFrame))
        assertTrue(claim.accepts(driver))
        assertEquals(SpeakerSeat.PASSENGER, claim.owner)
    }

    @Test fun `a phrase without words frees the session unless another phrase holds it`() {
        val sound = CabinSound()
        val noise = sound.phrase(SpeakerSeat.PASSENGER)
        claim.accepts(noise)
        claim.onRecognised(noise, hasText = false)
        assertNull(claim.owner)

        val words = sound.phrase(SpeakerSeat.DRIVER)
        claim.accepts(words)
        claim.onRecognised(words, hasText = true)
        val cough = sound.phrase(SpeakerSeat.DRIVER)
        claim.accepts(cough)
        claim.onRecognised(cough, hasText = false)
        assertEquals(SpeakerSeat.DRIVER, claim.owner)

        claim.dismiss(words.firstFrame)
        assertNull(claim.owner)
    }

    @Test fun `with one microphone nobody claims and everything is listened to`() {
        repeat(20) { claim.onFrame(null) }
        val phrase = PhraseTiming(5, 15, 0L)

        assertTrue(claim.isHeard(5, 5))
        assertTrue(claim.accepts(phrase))
        assertNull(claim.owner)
        assertNull(claim.speakerOf(5))
    }

    @Test fun `phrases are still placed after the oldest frames are dropped`() {
        val sound = CabinSound()
        val quiet = sound.quiet()
        repeat(1_000) { hear(quiet) }

        assertTrue(claim.accepts(sound.phrase(SpeakerSeat.PASSENGER)))
        assertEquals(SpeakerSeat.PASSENGER, claim.owner)
    }

    // --- Which recordings are trusted ---

    @Test fun `only the measured microphone layout is trusted`() {
        val main = ActiveMic("bottom", setOf(0))
        val second = ActiveMic("back", setOf(1))

        assertTrue(CabinMicInput.isCabinPair(listOf(main, second)))
        assertTrue(CabinMicInput.isCabinPair(listOf(second, main)))
        assertFalse("one microphone on both channels", CabinMicInput.isCabinPair(listOf(ActiveMic("bottom", setOf(0, 1)))))
        assertFalse("processed channels", CabinMicInput.isCabinPair(listOf(main, ActiveMic("back", emptySet()))))
        assertFalse("swapped", CabinMicInput.isCabinPair(listOf(ActiveMic("bottom", setOf(1)), ActiveMic("back", setOf(0)))))
        assertFalse(CabinMicInput.isCabinPair(emptyList()))
    }
}
