package com.bydmate.app.voice

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Stereo reads of a cabin with one or two voices in it, as the two microphones measured in the car
 * deliver them: the driver reaches the second microphone 2 samples later and 0.9 dB weaker, the
 * passenger 4 samples earlier and 2.1 dB stronger. Runs through the production splitter. A voice can
 * carry a [tone], to find it back in the sound that comes out.
 */
internal class CabinSound(seed: Long = 7L, private val noise: Double = 5.0) {

    /** What one person says in one frame, [MARGIN] samples longer on both sides. */
    private class Voice(val wave: DoubleArray, val lag: Int, levelDb: Double) {
        val gain = 10.0.pow(-levelDb / 20)
        fun first(i: Int) = wave[i + MARGIN]
        fun second(i: Int) = gain * wave[i + MARGIN - lag]
    }

    private val random = Random(seed)
    private val splitter = CabinFrameSplitter()
    private var voice = 0.0
    private var time = 0

    fun quiet(): CabinFrame = read()

    fun speech(seat: SpeakerSeat, tone: Double = 0.0): CabinFrame = read(voice(seat, tone))

    /** A voice the second microphone hears [lag] samples later and [levelDb] weaker. */
    fun speech(lag: Int, levelDb: Double): CabinFrame = read(Voice(wave(0.0), lag, levelDb))

    /** Both people at once, equally loud, each with their own tone. */
    fun both(driverTone: Double, passengerTone: Double): CabinFrame =
        read(voice(SpeakerSeat.DRIVER, driverTone), voice(SpeakerSeat.PASSENGER, passengerTone))

    private fun voice(seat: SpeakerSeat, tone: Double): Voice = when (seat) {
        SpeakerSeat.DRIVER -> Voice(wave(tone), lag = 2, levelDb = 0.9)
        SpeakerSeat.PASSENGER -> Voice(wave(tone), lag = -4, levelDb = -2.1)
    }

    private fun read(vararg voices: Voice): CabinFrame {
        val interleaved = ShortArray(2 * FRAME)
        for (i in 0 until FRAME) {
            interleaved[2 * i] = (voices.sumOf { it.first(i) } + noise * random.nextGaussian()).toInt().toShort()
            interleaved[2 * i + 1] = (voices.sumOf { it.second(i) } + noise * random.nextGaussian()).toInt().toShort()
        }
        time += FRAME
        return splitter.split(interleaved, interleaved.size)
    }

    /** Low-passed noise: like speech, most of its energy lies below 1 kHz. */
    private fun wave(tone: Double) = DoubleArray(FRAME + 2 * MARGIN) { i ->
        voice = 0.8 * voice + 100 * random.nextGaussian()
        voice + if (tone > 0) TONE_LEVEL * sin(2 * PI * tone * (time + i) / GigaAmAsrEngine.SAMPLE_RATE) else 0.0
    }

    companion object {
        const val FRAME = 1600
        private const val MARGIN = 8
        private const val TONE_LEVEL = 300.0

        /** The energy of [tone] in [samples], summed frame by frame. */
        fun strength(samples: FloatArray, tone: Double): Double = samples.toList().chunked(FRAME).sumOf { part ->
            var re = 0.0
            var im = 0.0
            part.forEachIndexed { i, s ->
                re += s * cos(2 * PI * tone * i / GigaAmAsrEngine.SAMPLE_RATE)
                im += s * sin(2 * PI * tone * i / GigaAmAsrEngine.SAMPLE_RATE)
            }
            re * re + im * im
        }
    }
}
