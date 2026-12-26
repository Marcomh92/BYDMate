package com.bydmate.app.voice

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** The front seat a phrase was spoken from. [wire] is the model-facing name. */
enum class SpeakerSeat(val wire: String) {
    DRIVER("driver"),
    PASSENGER("passenger");

    /** The front seat beside this one. */
    val other: SpeakerSeat get() = if (this == DRIVER) PASSENGER else DRIVER
}

/**
 * What one stereo frame says about where its sound came from: the energy of both microphones and
 * their product at every lag in -[MAX_LAG]..[MAX_LAG] samples (a positive lag means the passenger
 * side microphone hears it later). Plain sums, so frames add up and noise can be subtracted.
 */
class SeatEvidence(
    val driverSide: Double,
    val passengerSide: Double,
    val cross: DoubleArray,
) {
    val energy: Double get() = driverSide + passengerSide

    companion object {
        /** Half a millisecond at 16 kHz: twice the largest delay measured between the two microphones. */
        const val MAX_LAG = 8
    }
}

/** One stereo read: the driver side ([pcm]) and the passenger side microphone, and what the seat
 *  locator needs of them. */
class CabinFrame(val pcm: ShortArray, val passengerPcm: ShortArray, val evidence: SeatEvidence)

/**
 * Splits interleaved stereo reads (driver side first) of one recording. The raw sound only loses
 * its rumble and DC offset. Keeps filter state between reads: one instance per recording, one
 * thread.
 */
internal class CabinFrameSplitter {
    private val driverSpeech = HighPass(SPEECH_CUTOFF_HZ)
    private val passengerSpeech = HighPass(SPEECH_CUTOFF_HZ)
    private val driverSide = HighPass(LOCATOR_CUTOFF_HZ)
    private val passengerSide = HighPass(LOCATOR_CUTOFF_HZ)

    fun split(interleaved: ShortArray, samples: Int): CabinFrame {
        val size = samples / 2
        val pcm = ShortArray(size)
        val passengerPcm = ShortArray(size)
        val a = DoubleArray(size)
        val b = DoubleArray(size)
        for (i in 0 until size) {
            val left = interleaved[2 * i].toDouble()
            val right = interleaved[2 * i + 1].toDouble()
            pcm[i] = sample(driverSpeech.next(left))
            passengerPcm[i] = sample(passengerSpeech.next(right))
            a[i] = driverSide.next(left)
            b[i] = passengerSide.next(right)
        }
        return CabinFrame(pcm, passengerPcm, evidence(a, b))
    }

    private fun sample(value: Double): Short =
        value.coerceIn(Short.MIN_VALUE.toDouble(), Short.MAX_VALUE.toDouble()).toInt().toShort()

    private fun evidence(a: DoubleArray, b: DoubleArray): SeatEvidence {
        val range = SeatEvidence.MAX_LAG until a.size - SeatEvidence.MAX_LAG
        var energyA = 0.0
        var energyB = 0.0
        for (i in range) {
            energyA += a[i] * a[i]
            energyB += b[i] * b[i]
        }
        val cross = DoubleArray(2 * SeatEvidence.MAX_LAG + 1) { k ->
            val lag = k - SeatEvidence.MAX_LAG
            var sum = 0.0
            for (i in range) sum += a[i] * b[i + lag]
            sum
        }
        return SeatEvidence(energyA, energyB, cross)
    }

    companion object {
        private const val SPEECH_CUTOFF_HZ = 80.0
        /** Below this the cabin holds more road than voice. */
        const val LOCATOR_CUTOFF_HZ = 200.0
    }
}

/** Second-order Butterworth high-pass at 16 kHz. */
internal class HighPass(cutoffHz: Double) {
    private val b0: Double
    private val b1: Double
    private val a1: Double
    private val a2: Double
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        val w = 2 * PI * cutoffHz / GigaAmAsrEngine.SAMPLE_RATE
        val alpha = sin(w) / sqrt(2.0)
        val a0 = 1 + alpha
        b0 = (1 + cos(w)) / 2 / a0
        b1 = -(1 + cos(w)) / a0
        a1 = -2 * cos(w) / a0
        a2 = (1 - alpha) / a0
    }

    fun next(x: Double): Double {
        val y = b0 * x + b1 * x1 + b0 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y
    }
}

/**
 * Where a stretch of speech came from. [score] runs from -1 (passenger) to +1 (driver); values
 * near 0 are undecided.
 */
internal class SeatReading(val lag: Double, val levelDb: Double, val correlation: Double, val score: Double) {
    /** The seat, or null when the evidence is not clear enough to name one. */
    val seat: SpeakerSeat?
        get() = when {
            score >= CONFIDENT -> SpeakerSeat.DRIVER
            score <= -CONFIDENT -> SpeakerSeat.PASSENGER
            else -> null
        }

    /** [score] as seen from [seat]: positive means the speech came from there. */
    fun towards(seat: SpeakerSeat): Double = if (seat == SpeakerSeat.DRIVER) score else -score

    override fun toString(): String =
        String.format(Locale.US, "lag=%.1f level_db=%.1f corr=%.2f score=%.2f", lag, levelDb, correlation, score)

    companion object {
        const val CONFIDENT = 0.35
    }
}

/**
 * Tells the driver from the front passenger by the arrival delay and the level difference between
 * the two cabin microphones.
 *
 * The constants come from one spoken phrase per seat in a BYD Seal 6 DM-i: driver +2 samples and
 * +0.9 dB, passenger -4 samples and -2.1 dB. Every phrase logs its figures, so they can be refined
 * from normal drives. The delay weighs more: it does not depend on how loud somebody speaks or on
 * the gain of either microphone.
 */
internal object SeatLocator {
    private const val LAG_MIDPOINT = -1.0
    private const val LAG_HALF_SPAN = 3.0
    private const val LEVEL_MIDPOINT_DB = -0.6
    private const val LEVEL_HALF_SPAN_DB = 1.5
    private const val LAG_WEIGHT = 0.65
    private const val MIN_CORRELATION = 0.5
    // Speech weaker than half the noise around it says more about the noise.
    private const val MIN_SPEECH_TO_NOISE = 0.5

    /**
     * Reads the summed evidence of [speech] after taking out [noise] (the average quiet frame) for
     * each of its frames. Null when too little speech is left, or when the two microphones do not
     * hear one common source.
     */
    fun read(speech: List<SeatEvidence>, noise: SeatEvidence?): SeatReading? {
        if (speech.isEmpty()) return null
        val n = speech.size
        val a = speech.sumOf { it.driverSide } - n * (noise?.driverSide ?: 0.0)
        val b = speech.sumOf { it.passengerSide } - n * (noise?.passengerSide ?: 0.0)
        if (a <= 0.0 || b <= 0.0 || a + b < MIN_SPEECH_TO_NOISE * n * (noise?.energy ?: 0.0)) return null
        val cross = DoubleArray(2 * SeatEvidence.MAX_LAG + 1) { k ->
            speech.sumOf { it.cross[k] } - n * (noise?.cross?.get(k) ?: 0.0)
        }
        val peak = cross.indices.maxBy { cross[it] }
        val correlation = cross[peak] / sqrt(a * b)
        // A peak at the edge is a delay the two microphones cannot have between them.
        if (correlation < MIN_CORRELATION || peak == 0 || peak == cross.lastIndex) return null
        val lag = peak - SeatEvidence.MAX_LAG + vertexOffset(cross[peak - 1], cross[peak], cross[peak + 1])
        val levelDb = 10 * log10(a / b)
        val lagScore = ((lag - LAG_MIDPOINT) / LAG_HALF_SPAN).coerceIn(-1.0, 1.0)
        val levelScore = ((levelDb - LEVEL_MIDPOINT_DB) / LEVEL_HALF_SPAN_DB).coerceIn(-1.0, 1.0)
        return SeatReading(lag, levelDb, correlation, LAG_WEIGHT * lagScore + (1 - LAG_WEIGHT) * levelScore)
    }

    /** Where between the samples the peak of a parabola through three neighbours lies, -0.5..0.5. */
    private fun vertexOffset(before: Double, peak: Double, after: Double): Double {
        val curve = before - 2 * peak + after
        return if (abs(curve) < 1e-9) 0.0 else (0.5 * (before - after) / curve).coerceIn(-0.5, 0.5)
    }
}
