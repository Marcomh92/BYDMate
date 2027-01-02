package com.bydmate.app.voice

import android.util.Log
import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import java.util.Locale
import kotlin.math.abs

/**
 * Who may talk to the assistant during one voice session. The first person whose voice can be
 * placed claims the session. From then on the recognizer hears the cabin from that person's seat,
 * with the seat beside it suppressed, and a phrase that holds only the other person is not listened
 * to. Create one per session: the claim ends with it.
 *
 * Deliberately lenient: speech that cannot be placed (heavy noise, somebody in the back) is always
 * listened to and counts as the claimant's, as does a phrase in which both speak. With one
 * microphone nobody ever claims and everything is accepted.
 *
 * While [isOpenToAll] reports true, both seats are listened to and nobody claims: a ringing phone is
 * anybody's to answer, whoever the assistant was talking with.
 *
 * Thread-safe: frames, recognizer results and the reader of the claim are on different threads.
 */
@Suppress("TooManyFunctions") // the phrase gate's surface plus the judgement behind it
internal class SpeakerClaim(
    private val acoustics: SeatAcoustics = SeatAcoustics(),
    private val isOpenToAll: () -> Boolean = { false },
) : PhraseGate {

    private enum class Verdict { CLAIMANT, OTHER, UNCLEAR }

    /** The seat that began the phrase now being spoken, before that phrase is complete. */
    private class Opening(val firstFrame: Int, val seat: SpeakerSeat)

    private val tape = CabinTape(acoustics)
    private var claimant: SpeakerSeat? = null
    private var opening: Opening? = null
    // Phrases of the claimant that hold the claim, by first frame. A phrase that turns out to hold
    // no words, or to be the assistant's own voice, gives up its hold.
    private val holds = HashSet<Int>()
    private val speakers = LinkedHashMap<Int, SpeakerSeat?>()
    // Monitor bookkeeping only.
    private val frameReport = SeatFrameReport()
    private var isSessionReported = false
    private var reportedVerdict: Pair<Int, Verdict>? = null

    /** The seat that claimed the session, or null while it is free. */
    val owner: SpeakerSeat? @Synchronized get() = claimant

    /**
     * Adds the next frame, null when it has one microphone. Returns the sound the recognizer is to
     * hear instead of the driver side microphone, or null for that microphone itself.
     */
    @Synchronized
    fun onFrame(frame: CabinFrame?): ShortArray? {
        if (!isSessionReported && AudioMonitor.isOn) reportSession(isPair = frame != null)
        return tape.add(frame, if (isOpenToAll()) null else claimant ?: opening?.seat)
    }

    // Once per session, on its first frame: what recalculating a decision needs.
    private fun reportSession(isPair: Boolean) {
        isSessionReported = true
        AudioMonitor.event("speaker", "session") {
            listOf(
                "microphones" to if (isPair) 2 else 1,
                "open_to_all" to isOpenToAll(),
                "seat_confident" to SeatReading.CONFIDENT,
                "clear_seat" to CLEAR_SEAT,
                "certain_seat" to CERTAIN_SEAT,
                "one_voice" to ONE_VOICE,
                "other_voice_db" to OTHER_VOICE_DB,
                "other_phrase_db" to OTHER_PHRASE_DB,
                "undecided_frames" to UNDECIDED_FRAMES,
                "onset_frames" to ONSET_FRAMES,
                "lead_frames" to LEAD_FRAMES,
                "learn_frames" to LEARN_FRAMES,
                "max_lag" to SeatEvidence.MAX_LAG,
                "locator_cutoff_hz" to CabinFrameSplitter.LOCATOR_CUTOFF_HZ,
            ) + SEAT_LOCATOR_CONSTANTS + tape.constants + acoustics.constants
        }
    }

    @Synchronized
    override fun isHeard(firstFrame: Int, lastFrame: Int): Boolean {
        frameReport.report(tape, firstFrame, lastFrame)
        if (isOpenToAll()) return true
        val seat = claimant
        if (seat == null) {
            noteOpening(firstFrame, lastFrame)
            return true
        }
        return when (judge(firstFrame, lastFrame, seat)) {
            Verdict.CLAIMANT -> true
            Verdict.OTHER -> false
            // Not clear yet: wait a moment before the phrase counts as the claimant's.
            Verdict.UNCLEAR -> lastFrame - firstFrame >= UNDECIDED_FRAMES
        }
    }

    /** The first person to speak gets the session, also when the other one joins in. */
    private fun noteOpening(firstFrame: Int, lastFrame: Int) {
        if (opening?.firstFrame == firstFrame) return
        opening = null
        if (lastFrame - firstFrame < UNDECIDED_FRAMES) return
        val reading = tape.reading(firstFrame - ONSET_FRAMES, lastFrame) ?: return
        val seat = reading.seat ?: return
        if (abs(reading.score) >= CLEAR_SEAT) opening = Opening(firstFrame, seat)
    }

    @Synchronized
    override fun accepts(phrase: PhraseTiming): Boolean {
        val first = phrase.firstFrame - ONSET_FRAMES
        frameReport.report(tape, phrase.firstFrame, phrase.lastFrame)
        val ownerBefore = claimant
        val reading = tape.reading(first, phrase.lastFrame)
        val noise = tape.noiseOfLastReading
        val began = opening?.takeIf { it.firstFrame == phrase.firstFrame }?.seat
        opening = null
        val isShared = isOpenToAll()
        val seat = if (isShared) null else claimant ?: began ?: reading?.seat
        if (seat != null) tape.refocus(phrase.firstFrame - LEAD_FRAMES, phrase.lastFrame, seat)
        val isOther = !isShared && claimant?.let { judge(phrase.firstFrame, phrase.lastFrame, it) } == Verdict.OTHER
        if (seat != null) learn(phrase, seat, reading, isOther)
        if (!isOther) {
            // A phrase that only might be the claimant's must not keep the claim alive.
            if (seat != null) hold(phrase, seat, isCertain = seat == reading?.seat || seat == began)
            remember(phrase, seat ?: reading?.seat)
        }
        val balance = balance(phrase, seat)
        if (reading != null || seat != null) report(reading, balance, isOther)
        reportPhraseDecision(
            PhraseDecision(phrase, reading, noise, balance, ownerBefore, began, seat, isShared, isOther),
            ownerAfter = claimant,
        )
        return !isOther
    }

    private fun hold(phrase: PhraseTiming, seat: SpeakerSeat, isCertain: Boolean) {
        if (claimant == null) {
            AudioMonitor.event("speaker", "claim-taken") {
                listOf("seat" to seat, "first" to phrase.firstFrame, "certain" to isCertain)
            }
        }
        claimant = seat
        if (isCertain) holds += phrase.firstFrame
    }

    private fun remember(phrase: PhraseTiming, speaker: SpeakerSeat?) {
        speakers[phrase.firstFrame] = speaker
        if (speakers.size > MAX_PHRASES) speakers.remove(speakers.keys.first())
    }

    /** The phrase as heard from the claimant's seat, with the moments only the other person spoke
     *  taken out. It starts a little before [segment] does, so no first word is cut. */
    @Synchronized
    override fun audio(phrase: PhraseTiming, segment: FloatArray): FloatArray {
        val seat = claimant ?: return segment
        if (isOpenToAll()) return segment
        // A segment longer than its frames was cut by length, not by a pause: no start is known.
        val sound = tape.playback(
            phrase.firstFrame - LEAD_FRAMES, phrase.lastFrame, seat,
            minimum = segment.size, limit = segment.size + LEAD_SAMPLES,
        ) ?: return segment
        return FloatArray(sound.size) { sound[it] / 32768f }
    }

    override fun onRecognised(phrase: PhraseTiming, hasText: Boolean) {
        if (!hasText) dismiss(phrase.firstFrame)
    }

    /** The phrase that began at [firstFrame] was not somebody addressing the assistant. */
    @Synchronized
    fun dismiss(firstFrame: Int) {
        val isHeld = holds.remove(firstFrame)
        val isReleased = isHeld && holds.isEmpty()
        if (isReleased) claimant = null
        AudioMonitor.event("speaker", "claim-dismissed") {
            listOf("first" to firstFrame, "held" to isHeld, "released" to isReleased)
        }
    }

    /** Who spoke the accepted phrase that began at [firstFrame], or null when unknown. */
    @Synchronized
    fun speakerOf(firstFrame: Int): SpeakerSeat? = speakers[firstFrame]

    /**
     * Whose phrase it is. Two independent signs must agree before it is the other person's: where
     * the sound came from, and how little is left of it at the claimant's seat, either throughout or
     * even where the claimant is heard best.
     */
    private fun judge(firstFrame: Int, lastFrame: Int, seat: SpeakerSeat): Verdict {
        val score = tape.reading(firstFrame - ONSET_FRAMES, lastFrame)?.towards(seat)
        val balance = tape.balance(firstFrame, lastFrame, seat)
        val verdict = when {
            score != null && score >= 0 -> Verdict.CLAIMANT
            score == null || score > -SeatReading.CONFIDENT -> Verdict.UNCLEAR
            balance == null -> if (score <= -CLEAR_SEAT) Verdict.OTHER else Verdict.UNCLEAR
            balance.best <= -OTHER_VOICE_DB || balance.whole <= -OTHER_PHRASE_DB -> Verdict.OTHER
            else -> Verdict.UNCLEAR
        }
        reportVerdict(firstFrame to verdict, lastFrame, score, balance)
        return verdict
    }

    // A phrase is judged on every frame: only its first verdict and each change are reported.
    private fun reportVerdict(judged: Pair<Int, Verdict>, lastFrame: Int, score: Double?, balance: SeatBalance?) {
        if (!AudioMonitor.isOn || judged == reportedVerdict) return
        reportedVerdict = judged
        AudioMonitor.event("speaker", "verdict") {
            listOf(
                "first" to judged.first, "at" to lastFrame, "verdict" to judged.second, "owner" to claimant,
                "score_to_owner" to score, "own_db" to balance?.whole, "best_db" to balance?.best,
            )
        }
    }

    private fun balance(phrase: PhraseTiming, seat: SpeakerSeat?): SeatBalance? =
        seat?.let { tape.balance(phrase.firstFrame, phrase.lastFrame, it) }

    /** Learns from phrases that leave no doubt: one voice, clearly from one seat. */
    private fun learn(phrase: PhraseTiming, seat: SpeakerSeat, reading: SeatReading?, isOther: Boolean) {
        val speaker = if (isOther) seat.other else seat
        if (reading == null || reading.towards(speaker) < CERTAIN_SEAT || reading.correlation < ONE_VOICE) return
        val balance = balance(phrase, seat) ?: return
        val isAlone = if (isOther) balance.best < -OTHER_VOICE_DB else balance.whole > OTHER_VOICE_DB
        if (!isAlone) return
        val frames = tape.frames(phrase.firstFrame, phrase.lastFrame, seat.takeUnless { isOther })
        acoustics.learn(speaker, frames.takeLast(LEARN_FRAMES))
        AudioMonitor.event("speaker", "learned") {
            listOf(
                "seat" to speaker, "first" to phrase.firstFrame, "frames" to minOf(frames.size, LEARN_FRAMES),
                "score" to reading.score, "corr" to reading.correlation,
            )
        }
    }

    private fun report(reading: SeatReading?, balance: SeatBalance?, isOther: Boolean) {
        val seat = reading?.seat?.wire ?: "unknown"
        val figures = "${reading ?: "no reading"} " +
            (balance?.let { String.format(Locale.US, "own_db=%.1f best_db=%.1f", it.whole, it.best) } ?: "no balance")
        Log.i(TAG, "speaker: seat=$seat owner=${claimant?.wire} ignored=$isOther $figures")
        Trace.event(TraceArea.VOICE, "speaker", "seat" to seat, "owner" to claimant?.wire, "ignored" to isOther,
            "figures" to figures)
    }

    private companion object {
        // Recorded by LogRecorder: the speaker line belongs to the voice session's story.
        const val TAG = "VoiceController"

        // Claiming and refusing on the place alone ask for more certainty than naming a seat does
        // (SeatReading.CONFIDENT); teaching the filters asks for the most.
        const val CLEAR_SEAT = 0.5
        const val CERTAIN_SEAT = 0.7
        const val ONE_VOICE = 0.8
        // Chosen on simulated conversations in road noise.
        const val OTHER_VOICE_DB = 3.0
        const val OTHER_PHRASE_DB = 5.5
        const val UNDECIDED_FRAMES = 3
        // The VAD notices speech a little after it began.
        const val ONSET_FRAMES = 2
        // Its segments start up to 0.4 s before the frame it noticed speech in.
        const val LEAD_FRAMES = 4
        const val LEAD_SAMPLES = 3_200
        const val LEARN_FRAMES = 30
        const val MAX_PHRASES = 32
    }
}
