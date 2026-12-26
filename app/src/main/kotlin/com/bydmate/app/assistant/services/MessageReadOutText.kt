package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.VoiceLanguage

/** One thing still to be heard of a chat: the text of a message or its recording. */
internal sealed interface ReadItem {
    /** Opaque id of the message. */
    val messageId: String
    val from: String

    /** A message text cleaned for speech. */
    data class Text(
        override val messageId: String,
        override val from: String,
        val text: String,
        /** True when the phone cut the message, so the rest exists only on the phone. */
        val isCutByPhone: Boolean = false,
        /** True for an app sentence that stands in for the text: it is never split or framed. */
        val isPhrase: Boolean = false,
    ) : ReadItem {
        override fun toString(): String = "Text($messageId, redacted)"
    }

    /** A voice message; "Read up to" doesn't apply to it. */
    data class Voice(
        override val messageId: String,
        override val from: String,
        val mediaId: String,
    ) : ReadItem {
        override fun toString(): String = "Voice($messageId)"
    }
}

/** The part of a chat read now, and what is left for "continue". */
internal data class ReadPart(val now: List<ReadItem>, val rest: List<ReadItem>)

/** One element of the composed read-out, in the order it is heard. */
internal sealed interface SpokenPiece {
    /** One speech request of at most [MAX_SPEECH_REQUEST_CHARS] characters. */
    class Say(val text: String) : SpokenPiece

    /** The recording of [item], not fetched yet. */
    class Play(val item: ReadItem.Voice) : SpokenPiece
}

/** Who the read-out is from, for the spoken frames. */
internal data class ReadOutVoice(
    val language: VoiceLanguage,
    val sender: String,
    val app: String,
    /** Group title, or null for a one-to-one chat. */
    val group: String?,
    /** False when a one-to-one read-out goes on with the same chat and needs no frame. */
    val namesSender: Boolean,
)

/** Cuts a chat into read-out parts and composes what is spoken (plan 3.1). */
internal class MessageReadOutText(private val phrases: PhraseCatalog) {

    /**
     * Takes at most [cap] characters of text from [items]. The cut falls at a sentence end, else
     * at a word, never inside a surrogate pair, and a rest shorter than [MIN_REST_CHARS] is read
     * along. Recordings don't count; those behind the cut stay for the next part.
     */
    fun takePart(items: List<ReadItem>, cap: Int): ReadPart {
        val now = ArrayList<ReadItem>()
        var remaining = cap
        var hasText = false
        for ((index, item) in items.withIndex()) {
            if (item is ReadItem.Text && item.text.length > remaining) {
                return partEndingIn(items, index, ReadPart(now, emptyList()), remaining, hasText)
            }
            now += item
            if (item is ReadItem.Text) {
                hasText = true
                remaining -= item.text.length + 1
            }
        }
        return ReadPart(now, emptyList())
    }

    /** Ends [taken] inside the text at [index], of which only [remaining] characters still fit. */
    private fun partEndingIn(
        items: List<ReadItem>,
        index: Int,
        taken: ReadPart,
        remaining: Int,
        hasText: Boolean,
    ): ReadPart {
        val item = items[index] as ReadItem.Text
        val after = items.drop(index + 1)
        val afterLength = after.filterIsInstance<ReadItem.Text>().sumOf { it.text.length + 1 }
        val overflow = item.text.length - remaining.coerceAtLeast(0) + afterLength
        if (overflow < MIN_REST_CHARS) return ReadPart(items, emptyList())
        val (head, tail) = cutOff(item, remaining, hasText)
        return ReadPart(taken.now + listOfNotNull(head), listOfNotNull(tail) + after)
    }

    /** Head and tail of [item] when only [limit] characters are left; a phrase moves on whole. */
    private fun cutOff(item: ReadItem.Text, limit: Int, hasText: Boolean): Pair<ReadItem?, ReadItem?> {
        if (item.isPhrase || limit <= 0) return null to item
        val end = cutIndex(item.text, limit, mayCutWord = !hasText)
        if (end <= 0) return null to item
        val head = item.copy(text = item.text.substring(0, end).trimEnd(), isCutByPhone = false)
        val tail = item.copy(text = item.text.substring(end).trimStart())
        return head to tail
    }

    /**
     * Composes [items] with the sender frames of [voice]; neighbouring sentences share a speech
     * request up to [MAX_SPEECH_REQUEST_CHARS]. A message the phone cut ends the read-out with
     * "the rest is on your phone".
     */
    fun compose(items: List<ReadItem>, voice: ReadOutVoice): List<SpokenPiece> {
        val pieces = ArrayList<SpokenPiece>()
        var needsFrame = voice.namesSender
        var index = 0
        while (index < items.size) {
            val item = items[index]
            if (item is ReadItem.Voice) {
                pieces += SpokenPiece.Say(voiceMessageFrame(voice, item.from))
                pieces += SpokenPiece.Play(item)
                index++
                continue
            }
            val run = textRun(items, index, voice.group != null)
            index += run.size
            val isPhrase = run.first().isPhrase
            pieces += frameRun(run, voice, needsFrame).map { SpokenPiece.Say(it) }
            if (!isPhrase) needsFrame = false
        }
        if (items.any { it is ReadItem.Text && it.isCutByPhone }) {
            pieces += SpokenPiece.Say(phrases.messageRestOnPhone(voice.language))
        }
        return merged(pieces)
    }

    private fun voiceMessageFrame(voice: ReadOutVoice, from: String): String {
        val group = voice.group ?: return phrases.voiceMessageSent(voice.language, from)
        return phrases.voiceMessageSentInGroup(voice.language, from, group)
    }

    /** The texts from [start] that share one frame: same author in a group, any in a chat. */
    private fun textRun(items: List<ReadItem>, start: Int, isGroup: Boolean): List<ReadItem.Text> {
        val first = items[start] as ReadItem.Text
        if (first.isPhrase) return listOf(first)
        return items.drop(start)
            .takeWhile { it is ReadItem.Text && !it.isPhrase && (!isGroup || it.from == first.from) }
            .map { it as ReadItem.Text }
    }

    private fun frameRun(run: List<ReadItem.Text>, voice: ReadOutVoice, needsFrame: Boolean): List<String> {
        val first = run.first()
        val frame: ((String) -> String)? = when {
            first.isPhrase -> null
            voice.group != null -> { text ->
                phrases.groupMessageReadOut(voice.language, first.from.ifBlank { voice.sender }, voice.group, text)
            }
            needsFrame -> { text -> phrases.messageReadOut(voice.language, voice.sender, voice.app, text) }
            else -> null
        }
        val overhead = frame?.invoke("")?.length ?: 0
        val chunks = pack(run.map { it.text }, MAX_SPEECH_REQUEST_CHARS - overhead)
        if (frame == null) return chunks
        return chunks.mapIndexed { index, chunk -> if (index == 0) frame(chunk) else chunk }
    }

    private fun merged(pieces: List<SpokenPiece>): List<SpokenPiece> {
        val result = ArrayList<SpokenPiece>()
        for (piece in pieces) {
            val previous = result.lastOrNull()
            val fits = previous is SpokenPiece.Say && piece is SpokenPiece.Say &&
                previous.text.length + 1 + piece.text.length <= MAX_SPEECH_REQUEST_CHARS
            if (fits) {
                result[result.lastIndex] =
                    SpokenPiece.Say("${(previous as SpokenPiece.Say).text} ${(piece as SpokenPiece.Say).text}")
            } else {
                result += piece
            }
        }
        return result
    }

    /** Joins [texts] into chunks of at most [limit] characters, split at message or sentence ends. */
    private fun pack(texts: List<String>, limit: Int): List<String> {
        val chunks = ArrayList<String>()
        val chunk = StringBuilder()
        for (text in texts.flatMap { split(it, limit) }) {
            if (chunk.isNotEmpty() && chunk.length + 1 + text.length > limit) {
                chunks += chunk.toString()
                chunk.setLength(0)
            }
            if (chunk.isNotEmpty()) chunk.append(' ')
            chunk.append(text)
        }
        if (chunk.isNotEmpty()) chunks += chunk.toString()
        return chunks
    }

    private fun split(text: String, limit: Int): List<String> {
        val parts = ArrayList<String>()
        var left = text
        while (left.length > limit) {
            val end = cutIndex(left, limit, mayCutWord = true)
            parts += left.substring(0, end).trimEnd()
            left = left.substring(end).trimStart()
        }
        if (left.isNotEmpty()) parts += left
        return parts
    }

    private companion object {
        const val MIN_REST_CHARS = 60
    }
}

private const val SENTENCE_ENDS = ".!?\u2026\u061F"

/** Sentence ends of scripts that put no space after them. */
private const val WIDE_SENTENCE_ENDS = "\u3002\uFF01\uFF1F"

/**
 * Length of the head of [text] that fits in [limit] characters, or 0 when no sentence or word
 * ends there and [mayCutWord] is false. [limit] is at least 1 and below the text's length.
 */
private fun cutIndex(text: String, limit: Int, mayCutWord: Boolean): Int {
    // A sentence end very early in the text would leave a part too short to be worth it.
    val sentence = (limit - 1 downTo limit / 3).firstOrNull { isSentenceEnd(text, it) }
    if (sentence != null) return sentence + 1
    val word = (limit downTo 1).firstOrNull { text[it].isWhitespace() }
    if (word != null) return word
    if (!mayCutWord) return 0
    return if (Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
}

private fun isSentenceEnd(text: String, index: Int): Boolean {
    val char = text[index]
    if (char in WIDE_SENTENCE_ENDS) return true
    return char in SENTENCE_ENDS && text.getOrNull(index + 1)?.isWhitespace() != false
}

private const val MAX_SPOKEN_TITLE_CHARS = 40

/** Cuts a very long group title at a word, so that naming the group stays short. */
internal fun spokenTitle(title: String): String {
    if (title.length <= MAX_SPOKEN_TITLE_CHARS) return title
    val end = cutIndex(title, MAX_SPOKEN_TITLE_CHARS, mayCutWord = true)
    return title.substring(0, end).trimEnd()
}

/** Longest text of one speech request (ADR-019). */
internal const val MAX_SPEECH_REQUEST_CHARS = 1_200

/**
 * Script check for forced-local read-outs (Section 4.6.4): a message in a script the local
 * assistant voice can't read (for example Cyrillic with a Dutch voice) is replaced by the
 * "another alphabet" phrase instead of being spoken by the wrong voice.
 */
internal object LocalVoiceScript {

    fun cannotRead(language: VoiceLanguage, text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            val script = Character.UnicodeScript.of(codePoint)
            if (Character.isLetter(codePoint) && isOtherScript(script) && !allowed(language, script)) return true
        }
        return false
    }

    /** Scripts that carry letters (COMMON, INHERITED and UNKNOWN are punctuation, digits or marks). */
    private fun isOtherScript(script: Character.UnicodeScript): Boolean =
        script != Character.UnicodeScript.COMMON && script != Character.UnicodeScript.INHERITED &&
            script != Character.UnicodeScript.UNKNOWN

    private fun allowed(language: VoiceLanguage, script: Character.UnicodeScript): Boolean = when (script) {
        Character.UnicodeScript.LATIN -> true
        Character.UnicodeScript.CYRILLIC -> language == VoiceLanguage.RU || language == VoiceLanguage.UK
        Character.UnicodeScript.ARABIC -> language == VoiceLanguage.AR
        else -> false
    }
}
