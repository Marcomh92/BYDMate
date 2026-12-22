package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.voice.SpokenTextSanitizer
import com.bydmate.app.voice.VoiceLanguage

/** The logged cut of a final reply by the length backstop (Section 4.10). */
data class ReplyTrim(val originalChars: Int, val keptChars: Int, val reason: String)

/** The final reply after the length backstop: [spoken] is the sanitized TTS text (falling back
 *  to the trimmed backstop text when sanitization leaves nothing speakable); [displayed] is the
 *  trimmed raw transcript text. */
data class SpokenReply(val spoken: String, val displayed: String, val trim: ReplyTrim? = null)

/** What the Stage speaks as the main message of one turn (Section 4.10, AV-14). */
sealed interface TurnSpeechPlan {
    /** The model's final reply, cut by the length backstop when it applies. */
    data class Reply(val reply: SpokenReply) : TurnSpeechPlan

    /** A localized failure phrase for a failed turn. */
    data class Failure(val phrase: String, val failure: AssistantFailure) : TurnSpeechPlan

    /** The app's call announcement for a started call (`Calling {name}`). */
    data class CallAnnouncement(val phrase: String) : TurnSpeechPlan

    /** Nothing to say: a cancelled turn, a silent call start (calls not announced) or an empty reply. */
    data object Silent : TurnSpeechPlan
}

/**
 * Speech policy of one finished turn (Section 4.10, AV-14): the only model text spoken is the
 * turn's final reply; a failed turn speaks the localized failure phrase; a started call speaks the
 * app's call announcement when "Announce calls" is on. Text in a response that called a non-final
 * tool never reaches the Stage as [TurnOutput.finalReply] and is therefore never spoken.
 *
 * The length backstop cuts a final reply spoken under reply style [ReplyStyle.BRIEF] while the car
 * is moving to [AssistantBudgets.BRIEF_MOVING_MAX_SENTENCES] sentences or
 * [AssistantBudgets.BRIEF_MOVING_MAX_WORDS] words, whichever ends first; the rest stays in the
 * transcript only and the cut is logged in the turn's trace through `TurnTrace.lengthTrim`.
 * Only the spoken variant of a final reply is sanitized for TTS ([SpokenTextSanitizer]);
 * [SpokenReply.displayed] stays raw for the transcript.
 */
class SpeechPolicy(private val phrases: PhraseCatalog) {

    /**
     * The speech plan for [output] in [language], under [replyStyle] and [moving] (the car is
     * driving). A backstop trim is recorded in `output.trace`.
     *
     * A typed turn ([TurnOrigin.TYPED]) is displayed only: the plan is still produced for the
     * transcript, but the length backstop is not applied and the trace records no trim, so the G1
     * trim metric counts only replies the backstop could actually shorten. Its
     * [SpokenReply.spoken] is sanitized like any [TurnSpeechPlan.Reply], but Stage never speaks a
     * typed turn.
     */
    fun plan(
        output: TurnOutput,
        language: VoiceLanguage,
        replyStyle: ReplyStyle,
        announceCalls: Boolean,
        moving: Boolean,
    ): TurnSpeechPlan = when (output.outcome) {
        TurnOutcome.CANCELLED -> TurnSpeechPlan.Silent
        TurnOutcome.FAILED -> failurePlan(output, language)
        TurnOutcome.COMPLETED -> completedPlan(output, language, replyStyle, announceCalls, moving)
    }

    /**
     * Applies the length backstop of Section 4.10 to a final reply [text], then sanitizes the
     * spoken variant for TTS with [SpokenTextSanitizer] for [language] (the backstop itself is
     * language-independent). [SpokenReply.displayed] stays the raw trimmed reply; when
     * sanitization leaves nothing speakable, [SpokenReply.spoken] falls back to the trimmed
     * backstop result so the reply still starts audio. The default [language] exists for direct
     * callers; [plan] always passes the turn language.
     */
    fun replyForSpeech(
        text: String,
        replyStyle: ReplyStyle,
        moving: Boolean,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): SpokenReply {
        val full = text.trim()
        if (replyStyle != ReplyStyle.BRIEF || !moving) {
            return SpokenReply(spoken = sanitizeSpoken(full, language), displayed = full)
        }
        val sentences = splitSentences(full)
        val maxSentences = AssistantBudgets.BRIEF_MOVING_MAX_SENTENCES
        var kept = full
        var reason: String? = null
        if (sentences.size > maxSentences) {
            kept = sentences.take(maxSentences).joinToString(" ")
            reason = "brief reply while moving: kept $maxSentences sentences"
        }
        val maxWords = AssistantBudgets.BRIEF_MOVING_MAX_WORDS
        val words = kept.split(WHITESPACE).filter { it.isNotEmpty() }
        if (words.size > maxWords) {
            kept = words.take(maxWords).joinToString(" ")
            reason = "brief reply while moving: kept $maxWords words"
        }
        val trim = reason?.let { ReplyTrim(full.length, kept.length, it) }
        return SpokenReply(spoken = sanitizeSpoken(kept, language), displayed = full, trim = trim)
    }

    /** Strips spoken formatting, falling back to trimmed raw [text] when nothing speakable remains. */
    private fun sanitizeSpoken(text: String, language: VoiceLanguage): String =
        SpokenTextSanitizer.sanitize(text, language).ifBlank { text.trim() }

    private fun failurePlan(output: TurnOutput, language: VoiceLanguage): TurnSpeechPlan {
        val failure = output.failure ?: AssistantFailure.INTERNAL_ERROR
        return TurnSpeechPlan.Failure(phrases.failure(language, failure), failure)
    }

    private fun completedPlan(
        output: TurnOutput,
        language: VoiceLanguage,
        replyStyle: ReplyStyle,
        announceCalls: Boolean,
        moving: Boolean,
    ): TurnSpeechPlan {
        val reply = output.finalReply?.trim().orEmpty()
        if (reply.isNotEmpty()) {
            val speaks = output.origin != TurnOrigin.TYPED
            val spoken = if (speaks) {
                replyForSpeech(reply, replyStyle, moving, language)
            } else {
                SpokenReply(spoken = sanitizeSpoken(reply, language), displayed = reply)
            }
            spoken.trim?.let { output.trace.lengthTrim(it.originalChars, it.keptChars, it.reason) }
            return TurnSpeechPlan.Reply(spoken)
        }
        if (output.startedCall && announceCalls) {
            val announcement = output.callAnnouncement ?: return TurnSpeechPlan.Silent
            return TurnSpeechPlan.CallAnnouncement(phrases.callAnnouncement(language, announcement))
        }
        return TurnSpeechPlan.Silent
    }

    /** Splits [text] after sentence terminators (Latin and Arabic forms) followed by whitespace. */
    private fun splitSentences(text: String): List<String> {
        val sentences = ArrayList<String>()
        var start = 0
        var index = 0
        while (index < text.length) {
            val end = sentenceEnd(text, index)
            if (end > index) {
                val sentence = text.substring(start, end).trim()
                if (sentence.isNotEmpty()) sentences += sentence
                start = end
                index = end
            } else {
                index++
            }
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) sentences += tail
        return sentences
    }

    /** The exclusive end of a sentence whose terminator is at [index], or -1 when no sentence ends there. */
    private fun sentenceEnd(text: String, index: Int): Int {
        if (text[index] !in SENTENCE_END) return -1
        var end = index + 1
        while (end < text.length && (text[end] in SENTENCE_END || text[end] in SENTENCE_CLOSERS)) end++
        if (end < text.length && !text[end].isWhitespace()) return -1
        return end
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
        val SENTENCE_END = charArrayOf('.', '!', '?', '\u2026', '\u061F', '\u06D4')
        val SENTENCE_CLOSERS = charArrayOf('"', '\'', '\u00BB', '\u201D', '\u2019', ')', ']')
    }
}
