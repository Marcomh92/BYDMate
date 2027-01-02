package com.bydmate.app.voice

import kotlin.math.log10

/**
 * The last half minute of a voice session as both cabin microphones heard it, by frame index. Tells
 * where a stretch of it came from and plays it back as heard from one seat. Not thread-safe.
 */
internal class CabinTape(private val acoustics: SeatAcoustics) {

    private class Entry(val frame: CabinFrame?, val focused: FocusedFrame?)

    private val entries = ArrayDeque<Entry>()
    private var dropped = 0
    private var beam: SeatBeam? = null

    /** The noise the last [reading] took out, or null when it had none; for the audio monitor. */
    var noiseOfLastReading: SeatEvidence? = null
        private set

    /** How many frames back the noise of a reading is taken from. */
    val noiseWindowFrames: Int get() = NOISE_WINDOW_FRAMES

    /** The constants a stretch is measured with, by name, for the audio monitor. */
    val constants: List<Pair<String, Any?>>
        get() = listOf(
            "noise_window_frames" to NOISE_WINDOW_FRAMES,
            "quiet_share" to QUIET_SHARE,
            "stretch_frames" to STRETCH_FRAMES,
            "audible" to AUDIBLE,
            "clear_speech" to CLEAR_SPEECH,
            "window_frames" to WINDOW_FRAMES,
            "takeover_frames" to TAKEOVER_FRAMES,
            "takeover_db" to TAKEOVER_DB,
            "takeover_loudness" to TAKEOVER_LOUDNESS,
            "audible_claimant_db" to AUDIBLE_CLAIMANT_DB,
        )

    /**
     * Adds the next frame (null when the frame has only one microphone) and returns its sound as
     * heard from [seat], or null when no seat is asked for. The lasting voice of the seat beside it
     * gives way to noise, so the end of the phrase is noticed while the other person talks on.
     */
    fun add(frame: CabinFrame?, seat: SpeakerSeat?): ShortArray? {
        val focused = if (frame == null || seat == null) null else beamFor(seat).next(frame)
        entries.addLast(Entry(frame, focused))
        if (entries.size > MAX_FRAMES) {
            entries.removeFirst()
            dropped++
        }
        if (focused == null) return null
        val newest = dropped + entries.lastIndex
        val latest = focused(newest - TAKEOVER_FRAMES + 1, newest, seat!!)
        if (latest == null) {
            reportSeatFocus(newest, focused, isReplaced = false)
            return focused.pcm
        }
        val quiet = quiet(newest, seat)
        val isReplaced = takeovers(latest, quiet).last()
        reportSeatFocus(newest, focused, isReplaced)
        return if (isReplaced) cabinNoise(focused.pcm.size, quiet.own) else focused.pcm
    }

    private fun beamFor(seat: SpeakerSeat): SeatBeam =
        beam?.takeIf { it.seat == seat && it.isCurrent }
            ?: SeatBeam(acoustics, seat, entries.lastOrNull()?.frame).also { beam = it }

    /** Where the sound of the frames [first]..[last] came from; null when that is not clear. */
    fun reading(first: Int, last: Int): SeatReading? {
        noiseOfLastReading = null
        val speech = range(first, last).mapNotNull { it.frame?.evidence }
        if (speech.isEmpty()) return null
        val around = range(last - NOISE_WINDOW_FRAMES, last).mapNotNull { it.frame?.evidence }.sortedBy { it.energy }
        val noise = average(around.take(around.size / QUIET_SHARE))
        noiseOfLastReading = noise
        return SeatLocator.read(speech, noise)
    }

    /** The frames [first]..[last]; with [seat], without those in which only the person beside it speaks. */
    fun frames(first: Int, last: Int, seat: SpeakerSeat?): List<CabinFrame> {
        val part = range(first, last)
        if (seat == null) return part.mapNotNull { it.frame }
        val heard = focused(first, last, seat) ?: return emptyList()
        val isOther = takeovers(heard, quiet(last, seat))
        return part.filterIndexed { i, _ -> !isOther[i] }.mapNotNull { it.frame }
    }

    /**
     * How the voices in [first]..[last] divide between [seat] and the one beside it; null when the
     * stretch was not heard from [seat], or holds little more than noise.
     */
    fun balance(first: Int, last: Int, seat: SpeakerSeat): SeatBalance? {
        val heard = focused(first, last, seat) ?: return null
        val quiet = quiet(last, seat)
        // Without the other person's own stretches: somebody who talks on must not drown a short
        // command. When nothing else is left, those stretches are the phrase.
        val isOther = takeovers(heard, quiet)
        val shared = heard.filterIndexed { i, _ -> !isOther[i] }
        val whole = decibels(shared, quiet, AUDIBLE) ?: decibels(heard, quiet, AUDIBLE) ?: return null
        val best = heard.windowed(STRETCH_FRAMES).mapNotNull { decibels(it, quiet, CLEAR_SPEECH) }.maxOrNull()
        return SeatBalance(whole, best ?: whole)
    }

    /**
     * The frames [first]..[last] as heard from [seat], up to [limit] samples, without the stretches
     * in which only the person beside it speaks: cut off at both ends, turned down in between, where
     * they may still hold a soft syllable of the claimant. Null when a frame is gone or has one
     * microphone, or when there are fewer than [minimum] samples.
     */
    fun playback(first: Int, last: Int, seat: SpeakerSeat, minimum: Int, limit: Int): ShortArray? {
        val heard = focused(first, last, seat) ?: return null
        if (heard.sumOf { it.pcm.size } < minimum) return null
        val quiet = quiet(last, seat)
        val isOther = takeovers(heard, quiet)
        val kept = wanted(heard, isOther, quiet) ?: return null
        val end = (limit + heard.first().pcm.size - 1) / heard.first().pcm.size
        return joined(turnDown(heard, isOther, quiet.own).filterIndexed { i, _ -> i in kept && i < end })
    }

    /** Hears the frames [first]..[last] from [seat] after all, up to the last one not yet heard so. */
    fun refocus(first: Int, last: Int, seat: SpeakerSeat) {
        val from = (first - dropped).coerceAtLeast(0)
        val to = (last - dropped).coerceAtMost(entries.lastIndex)
        val stale = (from..to).lastOrNull { entries[it].focused?.seat != seat } ?: return
        val late = SeatBeam(acoustics, seat, entries.getOrNull(from - 1)?.frame)
        for (i in from..stale) entries[i].frame?.let {
            val heard = late.next(it)
            entries[i] = Entry(it, heard)
            reportSeatFocus(dropped + i, heard, isReplaced = null)
        }
    }

    private fun range(first: Int, last: Int): List<Entry> {
        val from = (first - dropped).coerceAtLeast(0)
        val to = (last - dropped).coerceAtMost(entries.lastIndex)
        return if (from > to) emptyList() else entries.subList(from, to + 1)
    }

    private fun focused(first: Int, last: Int, seat: SpeakerSeat): List<FocusedFrame>? {
        val part = range(first, last)
        val heard = part.mapNotNull { entry -> entry.focused?.takeIf { it.seat == seat } }
        return heard.takeIf { it.isNotEmpty() && it.size == part.size }
    }

    /** The quietest fifth of the last 5 s stands for the noise in the cabin. */
    private fun quiet(last: Int, seat: SpeakerSeat): Quiet {
        val around = range(last - NOISE_WINDOW_FRAMES, last)
            .mapNotNull { entry -> entry.focused?.takeIf { it.seat == seat } }
            .sortedBy { it.own + it.other }
        val quietest = around.take(around.size / QUIET_SHARE)
        if (quietest.isEmpty()) return Quiet(0.0, 0.0)
        return Quiet(quietest.sumOf { it.own } / quietest.size, quietest.sumOf { it.other } / quietest.size)
    }

    private class Quiet(val own: Double, val other: Double)

    private companion object {
        const val MAX_FRAMES = 300
        const val NOISE_WINDOW_FRAMES = 50
        const val QUIET_SHARE = 5
        const val STRETCH_FRAMES = 5

        // Times the noise: louder than this a stretch holds something, or clearly a voice.
        const val AUDIBLE = 1.5
        const val CLEAR_SPEECH = 4.0

        // Chosen on simulated conversations in road noise: shorter or less one-sided stretches also
        // occur between the claimant's words while both people talk.
        const val WINDOW_FRAMES = 3
        const val TAKEOVER_FRAMES = 5
        const val TAKEOVER_DB = -5.0
        const val TAKEOVER_LOUDNESS = 2.0
        const val AUDIBLE_CLAIMANT_DB = -3.0
        const val CUT_MARGIN = 1

        /** The claimant's seat against the one beside it without the noise; null when [part] is not
         *  [minimum] times as loud as the [quiet] cabin. */
        fun decibels(part: List<FocusedFrame>, quiet: Quiet, minimum: Double): Double? {
            val total = part.sumOf { it.own + it.other }
            if (part.isEmpty() || total < minimum * part.size * (quiet.own + quiet.other)) return null
            // Below a hundredth of the sound the difference to the noise means nothing.
            val floor = total / 100 + 1e-9
            val own = (part.sumOf { it.own } - part.size * quiet.own).coerceAtLeast(floor)
            val other = (part.sumOf { it.other } - part.size * quiet.other).coerceAtLeast(floor)
            return 10 * log10(own / other)
        }

        /**
         * The frames in which only the other seat speaks: for at least [TAKEOVER_FRAMES], judged
         * over [WINDOW_FRAMES] at a time. Shorter ones are left alone, both people pause for breath.
         */
        fun takeovers(frames: List<FocusedFrame>, quiet: Quiet): BooleanArray {
            val isOther = BooleanArray(frames.size)
            for (end in WINDOW_FRAMES - 1..frames.lastIndex) {
                val window = end - WINDOW_FRAMES + 1..end
                val balance = decibels(frames.slice(window), quiet, TAKEOVER_LOUDNESS) ?: continue
                if (balance <= TAKEOVER_DB) for (i in window) isOther[i] = true
            }
            var start = 0
            for (i in 0..frames.size) {
                if (i < frames.size && isOther[i]) continue
                if (i - start < TAKEOVER_FRAMES) for (k in start until i) isOther[k] = false
                start = i + 1
            }
            return isOther
        }

        /**
         * The part of [frames] to keep: from the first to the last moment the claimant is audible,
         * where the other person speaks before or after it. Null when only the other one speaks.
         */
        fun wanted(frames: List<FocusedFrame>, isOther: BooleanArray, quiet: Quiet): IntRange? {
            if (isOther.none { it }) return frames.indices
            val audible = (0..frames.size - WINDOW_FRAMES).filter { start ->
                val balance = decibels(frames.subList(start, start + WINDOW_FRAMES), quiet, TAKEOVER_LOUDNESS)
                balance != null && balance > AUDIBLE_CLAIMANT_DB
            }
            if (audible.isEmpty()) return null
            val first = audible.first()
            val last = audible.last() + WINDOW_FRAMES - 1
            val from = if (isOther.indexOfFirst { it } < first) first - CUT_MARGIN else 0
            val to = if (isOther.indexOfLast { it } > last) last + CUT_MARGIN else frames.lastIndex
            return from..to
        }

        fun average(quiet: List<SeatEvidence>): SeatEvidence? {
            if (quiet.isEmpty()) return null
            return SeatEvidence(
                driverSide = quiet.sumOf { it.driverSide } / quiet.size,
                passengerSide = quiet.sumOf { it.passengerSide } / quiet.size,
                cross = DoubleArray(quiet.first().cross.size) { k -> quiet.sumOf { it.cross[k] } / quiet.size },
            )
        }
    }
}

/** How much louder (dB) a seat is than the one beside it, each heard with the other suppressed:
 *  over a [whole] stretch, and in the clear half second where it is loudest in comparison ([best]). */
internal class SeatBalance(val whole: Double, val best: Double)
