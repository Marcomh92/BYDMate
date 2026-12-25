package com.bydmate.app.voice

/**
 * Text-based self-echo filter for voice agent ASR transcripts.
 *
 * Detects and filters out ASR transcripts that are echoes of recently spoken TTS phrases.
 * Root cause: HAL audio position is unreliable on DiLink (APK 341); agent's own speech
 * is occasionally picked up by ASR despite AudioTrack isolation. This text-based filter
 * is industry-standard insurance against self-echo.
 *
 * Algorithm:
 * - Stores recent spoken phrases in a circular buffer (max 6 phrases, 20s TTL each).
 * - Normalizes both transcript and stored phrases (lowercase, remove punctuation, collapse spaces).
 * - For multi-word transcripts (2+ words): checks word containment ratio.
 *   If transcript words are 75%+ contained in any recent phrase → echo.
 * - For single-word transcripts: checks only if word length >= 4 chars and within 1.5s
 *   after playback ends (avoids filtering short driver commands like "yes" / "stop").
 * - Empty transcripts (after normalization) are always treated as garbage echo.
 * - Both the 20s TTL and the 1.5s single-word window are evaluated at capture time
 *   (`now() - captureAgeMs`) so slow cloud recognition does not shift a phrase past its window.
 * - An accepted closed-vocabulary answer ([isEcho] with [acceptedAnswer]) captured strictly
 *   after the prompt finished playing is the driver, not echo, even when its words occur in the
 *   prompt (plan CLL-07). Echo captured during the prompt is still dropped.
 * - Words that are exactly the last words of a phrase, in speech that began before or right at
 *   the end of its playback, are echo even when they are an accepted answer: the tail of "answer
 *   or decline" heard back must not answer a call.
 *
 * Thread-safe: the TTS queue/playback thread reports phrases and the capture thread reports
 * playback ends while routing threads check transcripts.
 */
class SelfEchoFilter(private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        private const val MAX_PHRASES = 6
        private const val PHRASE_TTL_MS = 20_000L
        private const val SHORT_ECHO_WINDOW_MS = 1_500L
        private const val CONTAINMENT_THRESHOLD = 0.75
        private const val MAX_PLAYBACK_ENDS = 4
        private const val TAIL_WORDS = 4

        /**
         * Speech that really started less than this after a phrase ended may still be its echo.
         * Car check G5 tunes it to the measured output-path delay.
         */
        private const val TAIL_ECHO_MARGIN_MS = 300L

        /** The speech detector reports speech only after this much of it was heard. */
        private val DETECTOR_DELAY_MS = (GigaAmAsrEngine.VAD_MIN_SPEECH_SEC * 1_000).toLong()
    }

    private data class SpokenPhrase(
        val text: String,
        val normalizedWords: List<String>,
        val spokenAtMs: Long,
        val endedAtMs: Long? = null
    )

    private val phraseBuffer = mutableListOf<SpokenPhrase>()
    // Written from the mic capture thread (VoiceController's frame mark). Recent ends, not only
    // the last: a streamed answer ends several parts, and slow recognition checks a phrase captured
    // after an earlier part only once a later part has ended too.
    @Volatile private var playbackEnds: List<Long> = emptyList()

    /**
     * Records a spoken TTS phrase at current time.
     * If buffer is full, oldest phrase is discarded.
     */
    @Synchronized
    fun noteSpoken(text: String) {
        if (phraseBuffer.size >= MAX_PHRASES) {
            phraseBuffer.removeAt(0)
        }
        val normalizedWords = normalize(text)
        phraseBuffer.add(SpokenPhrase(text, normalizedWords, now()))
    }

    /**
     * Marks the end of TTS playback at current time.
     * Used to enforce SHORT_ECHO_WINDOW_MS for single-word transcripts.
     */
    @Synchronized
    fun onPlaybackEnd() {
        val atMs = now()
        playbackEnds = (playbackEnds + atMs).takeLast(MAX_PLAYBACK_ENDS)
        closePhrasesLocked(atMs)
    }

    /**
     * Marks every phrase still open as ended now without opening a short-echo window. Called
     * when a capture session starts after a prompt already finished: the capture thread never
     * saw the audible-to-silent edge, so without this the accepted-answer exemption would treat
     * the phrase as unfinished and drop the driver's answer (CLL-07, L-4).
     */
    @Synchronized
    fun closeOpenPhrases() {
        closePhrasesLocked(now())
    }

    private fun closePhrasesLocked(atMs: Long) {
        for (index in phraseBuffer.indices) {
            val phrase = phraseBuffer[index]
            if (phrase.endedAtMs == null && phrase.spokenAtMs <= atMs) {
                phraseBuffer[index] = phrase.copy(endedAtMs = atMs)
            }
        }
    }

    /**
     * Checks if the given ASR transcript is likely a self-echo at capture time
     * (`now() - captureAgeMs`).
     *
     * Returns true if:
     * - Transcript is empty after normalization (garbage), OR
     * - Transcript has 2+ words with containment ratio >= 75% in any active phrase, OR
     * - Transcript is a single word with length >= 4 chars, found in an active phrase,
     *   and within 1.5s after playback end.
     *
     * When [acceptedAnswer] is true, a phrase whose playback ended before the capture time does
     * not hide the transcript: the driver's accepted answer outranks the prompt's words (CLL-07).
     *
     * [speechStartedAgeMs] is the time since the speech detector reported speech; its own delay is
     * added here. When known, it also rejects a phrase's last words in speech that started before
     * or right at the end of that phrase, whatever [acceptedAnswer] says.
     *
     * Returns false otherwise (treat as legitimate user command).
     */
    @Synchronized
    fun isEcho(
        transcript: String,
        captureAgeMs: Long = 0L,
        acceptedAnswer: Boolean = false,
        speechStartedAgeMs: Long? = null,
    ): Boolean {
        val transcriptWords = normalize(transcript)

        // Empty after normalization = garbage
        if (transcriptWords.isEmpty()) {
            return true
        }

        val atMs = now() - captureAgeMs
        val startedAtMs = speechStartedAgeMs?.let { now() - it - DETECTOR_DELAY_MS }
        if (startedAtMs != null && phraseBuffer.any { isTailEcho(it, transcriptWords, startedAtMs) }) return true
        val inShortWindow = playbackEnds.any { (atMs - it) in 0L until SHORT_ECHO_WINDOW_MS }

        // Check each active phrase in buffer
        return phraseBuffer.any { phrase ->
            matchesActivePhrase(phrase, transcriptWords, atMs, inShortWindow, acceptedAnswer)
        }
    }

    /** True when [transcriptWords] are the last words of [phrase] and the speech started too soon. */
    private fun isTailEcho(phrase: SpokenPhrase, transcriptWords: List<String>, startedAtMs: Long): Boolean {
        val endedAtMs = phrase.endedAtMs ?: return false
        if ((startedAtMs - phrase.spokenAtMs) !in 0L..PHRASE_TTL_MS) return false
        if (startedAtMs - endedAtMs >= TAIL_ECHO_MARGIN_MS) return false
        if (transcriptWords.size > TAIL_WORDS) return false
        return phrase.normalizedWords.takeLast(transcriptWords.size) == transcriptWords
    }

    /** True when [phrase] is still active and matches the transcript under the accepted-answer rule. */
    private fun matchesActivePhrase(
        phrase: SpokenPhrase,
        transcriptWords: List<String>,
        atMs: Long,
        inShortWindow: Boolean,
        acceptedAnswer: Boolean,
    ): Boolean {
        // Phrase is active only within TTL and after it was spoken
        if ((atMs - phrase.spokenAtMs) !in 0L..PHRASE_TTL_MS) return false
        val promptEnded = phrase.endedAtMs
        if (acceptedAnswer && promptEnded != null && atMs > promptEnded) return false

        // Multi-word (2+ words) case: check containment ratio
        if (transcriptWords.size >= 2) {
            return calculateContainment(transcriptWords, phrase.normalizedWords) >= CONTAINMENT_THRESHOLD
        }
        // Single-word case: check length >= 4 and within SHORT_ECHO_WINDOW
        val word = transcriptWords[0]
        return inShortWindow && word.length >= 4 && phrase.normalizedWords.contains(word)
    }

    /**
     * Calculates word containment ratio: intersection / transcript word count.
     * Uses multiset semantics (counts minimum occurrence in both lists).
     */
    private fun calculateContainment(transcriptWords: List<String>, phraseWords: List<String>): Double {
        if (transcriptWords.isEmpty()) return 0.0

        // Count word frequencies in phrase
        val phraseFreq = mutableMapOf<String, Int>()
        for (word in phraseWords) {
            phraseFreq[word] = phraseFreq.getOrDefault(word, 0) + 1
        }

        // Count intersection (multiset minimum)
        var intersectionCount = 0
        for (word in transcriptWords) {
            if (phraseFreq.containsKey(word) && phraseFreq[word]!! > 0) {
                intersectionCount++
                phraseFreq[word] = phraseFreq[word]!! - 1
            }
        }

        return intersectionCount.toDouble() / transcriptWords.size
    }

    /**
     * Normalizes text with script-safe folding and splits into non-empty words.
     */
    private fun normalize(text: String): List<String> =
        VoiceText.fold(text).split(' ').filter { it.isNotEmpty() }
}
