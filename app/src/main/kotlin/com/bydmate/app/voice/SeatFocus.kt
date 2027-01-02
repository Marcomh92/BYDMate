package com.bydmate.app.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * How each front seat sounds at the two cabin microphones, and the filters that listen to one seat
 * while suppressing the other. A filter keeps the voice as the microphone nearest to the wanted
 * seat hears it and cancels what arrives with the other seat's delay and level.
 *
 * It starts from the delays and levels measured in the car and refines them with every phrase one
 * person clearly spoke alone ([learn]), because the cabin's reflections differ per frequency. The
 * measured values keep half the weight, so one bad phrase cannot spoil a filter. Kept for the life
 * of the process; thread-safe.
 */
internal class SeatAcoustics {

    /** Per frequency: both microphones' power and their cross power (real, imaginary). */
    private class Covariance {
        val first = DoubleArray(BINS)
        val second = DoubleArray(BINS)
        val crossRe = DoubleArray(BINS)
        val crossIm = DoubleArray(BINS)
    }

    private val learned = HashMap<SpeakerSeat, Covariance>()
    private val filters = HashMap<SpeakerSeat, SeatFilter>()

    /** The constants the filters are designed with, by name, for the audio monitor. */
    val constants: List<Pair<String, Any?>>
        get() = listOf("filter_loading" to LOADING, "filter_learning_rate" to LEARNING_RATE) +
            MEASURED.flatMap { (seat, path) ->
                listOf("measured_${seat.wire}_lag" to path.lag, "measured_${seat.wire}_level_db" to path.levelDb)
            }

    /** The filter that listens to [seat]; the same instance until something new was learned. */
    @Synchronized
    fun filter(seat: SpeakerSeat): SeatFilter = filters.getOrPut(seat) { design(seat) }

    /** Learns how [seat] sounds from [frames] in which nobody else spoke. */
    fun learn(seat: SpeakerSeat, frames: List<CabinFrame>) {
        val heard = covariance(frames) ?: return
        synchronized(this) {
            val known = learned[seat]
            if (known == null) learned[seat] = heard else blend(known, heard)
            // Only the filter that suppresses this seat depends on it.
            filters.remove(seat.other)
        }
    }

    private fun blend(known: Covariance, heard: Covariance) {
        for (k in 0 until BINS) {
            known.first[k] += LEARNING_RATE * (heard.first[k] - known.first[k])
            known.second[k] += LEARNING_RATE * (heard.second[k] - known.second[k])
            known.crossRe[k] += LEARNING_RATE * (heard.crossRe[k] - known.crossRe[k])
            known.crossIm[k] += LEARNING_RATE * (heard.crossIm[k] - known.crossIm[k])
        }
    }

    /** The covariance of [frames], scaled per frequency to a mean power of one. */
    private fun covariance(frames: List<CabinFrame>): Covariance? {
        val a = joined(frames.map { it.pcm })
        val b = joined(frames.map { it.passengerPcm })
        if (a.size < SIZE) return null
        val sum = Covariance()
        val re = DoubleArray(SIZE)
        val im = DoubleArray(SIZE)
        for (start in 0..a.size - SIZE step SIZE / 2) {
            for (i in 0 until SIZE) {
                val window = 0.5 - 0.5 * cos(2 * PI * i / SIZE)
                re[i] = window * a[start + i]
                im[i] = window * b[start + i]
            }
            fft(re, im)
            // Two real signals went in as one complex one; symmetry takes them apart again.
            for (k in 0 until BINS) {
                val m = (SIZE - k) % SIZE
                val aRe = (re[k] + re[m]) / 2
                val aIm = (im[k] - im[m]) / 2
                val bRe = (im[k] + im[m]) / 2
                val bIm = (re[m] - re[k]) / 2
                sum.first[k] += aRe * aRe + aIm * aIm
                sum.second[k] += bRe * bRe + bIm * bIm
                sum.crossRe[k] += aRe * bRe + aIm * bIm
                sum.crossIm[k] += aIm * bRe - aRe * bIm
            }
        }
        for (k in 0 until BINS) {
            val scale = 1 / ((sum.first[k] + sum.second[k]) / 2 + 1e-9)
            sum.first[k] *= scale
            sum.second[k] *= scale
            sum.crossRe[k] *= scale
            sum.crossIm[k] *= scale
        }
        return sum
    }

    /**
     * Minimum output power under the condition that the wanted seat passes unchanged. [LOADING]
     * limits how far weak differences between the seats are amplified, and noise with them.
     */
    private fun design(seat: SpeakerSeat): SeatFilter {
        val wanted = MEASURED.getValue(seat)
        val unwanted = MEASURED.getValue(seat.other)
        val heard = learned[seat.other]
        val re = Array(2) { DoubleArray(SIZE) }
        val im = Array(2) { DoubleArray(SIZE) }
        for (k in 0 until BINS) {
            // The unwanted voice: covariance [r00, r01; conj(r01), r11] at mean power one.
            val g = unwanted.gain
            val power = (1 + g * g) / 2
            val angle = 2 * PI * k * unwanted.lag / SIZE
            var r00 = 1 / power
            var r11 = g * g / power
            var r01Re = g * cos(angle) / power
            var r01Im = g * sin(angle) / power
            if (heard != null) {
                r00 = (r00 + heard.first[k]) / 2
                r11 = (r11 + heard.second[k]) / 2
                r01Re = (r01Re + heard.crossRe[k]) / 2
                r01Im = (r01Im + heard.crossIm[k]) / 2
            }
            r00 += LOADING
            r11 += LOADING
            // The wanted voice at both microphones, relative to the one nearest to that seat.
            val turn = 2 * PI * k * wanted.lag / SIZE
            val isFirst = seat == SpeakerSeat.DRIVER
            val d0Re = if (isFirst) 1.0 else cos(turn) / wanted.gain
            val d0Im = if (isFirst) 0.0 else sin(turn) / wanted.gain
            val d1Re = if (isFirst) wanted.gain * cos(turn) else 1.0
            val d1Im = if (isFirst) -wanted.gain * sin(turn) else 0.0
            // w = R^-1 d / (d^H R^-1 d); the determinant cancels out.
            val w0Re = r11 * d0Re - (r01Re * d1Re - r01Im * d1Im)
            val w0Im = r11 * d0Im - (r01Re * d1Im + r01Im * d1Re)
            val w1Re = r00 * d1Re - (r01Re * d0Re + r01Im * d0Im)
            val w1Im = r00 * d1Im - (r01Re * d0Im - r01Im * d0Re)
            val scale = 1 / (d0Re * w0Re + d0Im * w0Im + d1Re * w1Re + d1Im * w1Im)
            val m = (SIZE - k) % SIZE
            // The response is conj(w). Storing its conjugate mirror makes the result real, and a
            // forward transform of conj(response) is the inverse transform of the response.
            re[0][k] = w0Re * scale
            im[0][k] = w0Im * scale
            re[1][k] = w1Re * scale
            im[1][k] = w1Im * scale
            for (c in 0..1) {
                if (m == k) im[c][k] = 0.0
                re[c][m] = re[c][k]
                im[c][m] = -im[c][k]
            }
        }
        val taps = Array(2) { c ->
            fft(re[c], im[c])
            FloatArray(SeatFilter.TAPS) { i ->
                val window = 0.5 - 0.5 * cos(2 * PI * (i + 1) / (SeatFilter.TAPS + 1))
                val at = (i - SeatFilter.TAPS / 2 + SIZE) % SIZE
                (window * re[c][at] / SIZE).toFloat()
            }
        }
        return SeatFilter(taps[0], taps[1])
    }

    /** How much later (samples) the passenger side microphone hears a seat, and how loud compared
     *  with the driver side one. */
    private class Path(val lag: Double, val levelDb: Double) {
        val gain = 10.0.pow(-levelDb / 20)
    }

    private companion object {
        const val SIZE = 512
        const val BINS = SIZE / 2 + 1
        const val LOADING = 0.1
        const val LEARNING_RATE = 0.3

        // Measured in the car, see SeatLocator.
        val MEASURED = mapOf(
            SpeakerSeat.DRIVER to Path(lag = 2.0, levelDb = 0.9),
            SpeakerSeat.PASSENGER to Path(lag = -4.0, levelDb = -2.1),
        )

        /** In-place radix-2 forward transform; the size is a power of two. */
        fun fft(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j or bit
                if (i < j) {
                    re[i] = re[j].also { re[j] = re[i] }
                    im[i] = im[j].also { im[j] = im[i] }
                }
            }
            var length = 2
            while (length <= n) {
                val half = length / 2
                for (k in 0 until half) {
                    val c = cos(-2 * PI * k / length)
                    val s = sin(-2 * PI * k / length)
                    for (even in k until n step length) {
                        val odd = even + half
                        val tRe = re[odd] * c - im[odd] * s
                        val tIm = re[odd] * s + im[odd] * c
                        re[odd] = re[even] - tRe
                        im[odd] = im[even] - tIm
                        re[even] += tRe
                        im[even] += tIm
                    }
                }
                length *= 2
            }
        }
    }
}

/** One short filter per microphone; their summed output is delayed by half of [TAPS] (8 ms). */
internal class SeatFilter(first: FloatArray, second: FloatArray) {
    // Reversed, so the sum below walks both arrays forwards.
    private val first = first.reversedArray()
    private val second = second.reversedArray()

    /** Filters [size] samples; both inputs start with the [TAPS] - 1 samples before them. */
    fun apply(a: FloatArray, b: FloatArray, size: Int): FloatArray = FloatArray(size) { n ->
        var sum = 0f
        for (k in 0 until TAPS) sum += first[k] * a[n + k] + second[k] * b[n + k]
        sum
    }

    companion object {
        const val TAPS = 256
    }
}

/** One frame as heard from [seat]: its sound, and how much of the frame came from it ([own]) and
 *  from the seat beside it ([other]). */
internal class FocusedFrame(val seat: SpeakerSeat, val pcm: ShortArray, val own: Double, val other: Double)

/**
 * Listens to [seat] frame by frame, with the filters [acoustics] has now. Create a new one when
 * [isCurrent] turns false, primed with the frame before.
 */
internal class SeatBeam(private val acoustics: SeatAcoustics, val seat: SpeakerSeat, before: CabinFrame?) {
    private val ownFilter = acoustics.filter(seat)
    private val otherFilter = acoustics.filter(seat.other)
    private val ownVoice = HighPass(CabinFrameSplitter.LOCATOR_CUTOFF_HZ)
    private val otherVoice = HighPass(CabinFrameSplitter.LOCATOR_CUTOFF_HZ)
    private var pastFirst = FloatArray(SeatFilter.TAPS - 1)
    private var pastSecond = FloatArray(SeatFilter.TAPS - 1)

    init {
        if (before != null) next(before)
    }

    val isCurrent: Boolean
        get() = acoustics.filter(seat) === ownFilter && acoustics.filter(seat.other) === otherFilter

    fun next(frame: CabinFrame): FocusedFrame {
        val size = frame.pcm.size
        val a = pastFirst + FloatArray(size) { frame.pcm[it].toFloat() }
        val b = pastSecond + FloatArray(size) { frame.passengerPcm[it].toFloat() }
        pastFirst = a.copyOfRange(size, a.size)
        pastSecond = b.copyOfRange(size, b.size)
        val own = ownFilter.apply(a, b, size)
        val other = otherFilter.apply(a, b, size)
        val pcm = ShortArray(size) { own[it].coerceIn(MIN_SAMPLE, MAX_SAMPLE).toInt().toShort() }
        return FocusedFrame(seat, pcm, energy(own, ownVoice), energy(other, otherVoice))
    }

    private fun energy(samples: FloatArray, voice: HighPass): Double {
        var sum = 0.0
        for (s in samples) voice.next(s.toDouble()).let { sum += it * it }
        return sum
    }

    private companion object {
        const val MIN_SAMPLE = Short.MIN_VALUE.toFloat()
        const val MAX_SAMPLE = Short.MAX_VALUE.toFloat()
    }
}

internal fun joined(parts: List<ShortArray>): ShortArray {
    val samples = ShortArray(parts.sumOf { it.size })
    var at = 0
    for (part in parts) {
        part.copyInto(samples, at)
        at += part.size
    }
    return samples
}

/** The sound of [frames] with those marked in [isTurnedDown] no louder than the [quiet] cabin. */
internal fun turnDown(frames: List<FocusedFrame>, isTurnedDown: BooleanArray, quiet: Double): List<ShortArray> {
    var gain = 1.0
    return frames.mapIndexed { i, frame ->
        val from = gain
        gain = if (isTurnedDown[i]) sqrt(quiet / frame.own.coerceAtLeast(1e-9)).coerceAtMost(1.0) else 1.0
        val step = gain - from
        if (from == 1.0 && step == 0.0) return@mapIndexed frame.pcm
        ShortArray(frame.pcm.size) { n ->
            (frame.pcm[n] * (from + step * (n / RAMP_SAMPLES).coerceAtMost(1.0))).toInt().toShort()
        }
    }
}

/** 10 ms: no click where the sound is turned down or up. */
private const val RAMP_SAMPLES = 160.0

/**
 * Noise as loud as the [quiet] cabin (energy per frame), for the speech detector in place of
 * somebody's words: it would still notice words turned down, and silence would lower the noise floor
 * the end of a phrase is measured against.
 */
internal fun cabinNoise(size: Int, quiet: Double): ShortArray {
    val peak = sqrt(3 * quiet / size.coerceAtLeast(1))
    return ShortArray(size) { (Random.nextDouble(-1.0, 1.0) * peak).toInt().toShort() }
}
