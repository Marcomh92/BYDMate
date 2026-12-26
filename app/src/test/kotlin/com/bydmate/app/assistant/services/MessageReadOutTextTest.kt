package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a read-out is cut and how it is split into speech requests (message queue plan 3.1). */
class MessageReadOutTextTest {

    private val phrases = PhraseCatalog()
    private val subject = MessageReadOutText(phrases)
    private val voice = ReadOutVoice(VoiceLanguage.EN, "Anna", "WhatsApp", group = null, namesSender = true)

    private fun text(value: String, id: String = "m1", isCutByPhone: Boolean = false) =
        ReadItem.Text(id, "Anna", value, isCutByPhone = isCutByPhone)

    private fun List<ReadItem>.texts() = map { (it as ReadItem.Text).text }

    private fun said(pieces: List<SpokenPiece>) = pieces.map { (it as SpokenPiece.Say).text }

    @Test
    fun `the cut falls at the last sentence end that fits`() {
        val part = subject.takePart(listOf(text("a".repeat(200) + ". " + "b".repeat(200))), cap = 300)

        assertEquals(listOf("a".repeat(200) + "."), part.now.texts())
        assertEquals(listOf("b".repeat(200)), part.rest.texts())
    }

    @Test
    fun `without a sentence end the cut falls between words`() {
        val long = "word ".repeat(100).trim()

        val part = subject.takePart(listOf(text(long)), cap = 301)

        assertTrue(part.now.texts().single().endsWith(" word"))
        assertEquals(long, (part.now.texts() + part.rest.texts()).joinToString(" "))
    }

    @Test
    fun `the cut never splits a surrogate pair`() {
        val long = "a".repeat(299) + "\uD83D\uDE00" + "b".repeat(100)

        val part = subject.takePart(listOf(text(long)), cap = 300)

        assertEquals("a".repeat(299), part.now.texts().single())
        assertEquals("\uD83D\uDE00" + "b".repeat(100), part.rest.texts().single())
    }

    @Test
    fun `a rest under sixty characters is read along and one of sixty is kept`() {
        val short = subject.takePart(listOf(text("a".repeat(359))), cap = 300)
        val long = subject.takePart(listOf(text("a".repeat(360))), cap = 300)

        assertEquals(emptyList<ReadItem>(), short.rest)
        assertEquals(359, short.now.texts().single().length)
        assertEquals(60, long.rest.texts().single().length)
    }

    @Test
    fun `a later message that does not fit waits whole and recordings behind it wait too`() {
        val voiceItem = ReadItem.Voice("m3", "Anna", "a1")
        val items = listOf(text("a".repeat(250), "m1"), text("b".repeat(200), "m2"), voiceItem)

        val part = subject.takePart(items, cap = 300)

        assertEquals(listOf("m1"), part.now.map { it.messageId })
        assertEquals(listOf("m2", "m3"), part.rest.map { it.messageId })
    }

    @Test
    fun `a long part is split at sentence ends into requests of at most 1200 characters`() {
        val sentence = "This is one sentence of the long message. "
        val long = sentence.repeat(90).trim()

        val requests = said(subject.compose(listOf(text(long)), voice))

        assertTrue(requests.size >= 4)
        assertTrue(requests.map { it.length }.toString(), requests.all { it.length <= 1_200 })
        assertTrue("every request ends a sentence", requests.all { it.endsWith(".") })
        assertTrue("nothing is lost", requests.joinToString(" ").endsWith(long))
        assertEquals("framed once", 1, requests.joinToString(" ").split("Anna on WhatsApp").size - 1)
    }

    @Test
    fun `splitting a text without spaces keeps surrogate pairs whole`() {
        val long = "\uD83D\uDE00".repeat(1_500)

        val requests = said(subject.compose(listOf(text(long)), voice.copy(namesSender = false)))

        assertTrue(requests.all { it.length <= 1_200 })
        assertTrue(requests.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        assertEquals(long, requests.joinToString(""))
    }

    @Test
    fun `a message cut by the phone says at the very end that the rest is there`() {
        val items = listOf(text("Cut off", "m1", isCutByPhone = true), text("Later one", "m2"))

        val spoken = said(subject.compose(items, voice)).joinToString(" ")

        assertTrue(spoken, spoken.endsWith(phrases.messageRestOnPhone(VoiceLanguage.EN)))
        assertTrue(spoken.indexOf("Later one") < spoken.indexOf(phrases.messageRestOnPhone(VoiceLanguage.EN)))
    }

    @Test
    fun `the note about the phone is not said for a part that was only cut by the app`() {
        val part = subject.takePart(listOf(text("a".repeat(200) + ". " + "b".repeat(200), isCutByPhone = true)), 300)

        val first = said(subject.compose(part.now, voice)).joinToString(" ")
        val last = said(subject.compose(part.rest, voice)).joinToString(" ")

        assertTrue(phrases.messageRestOnPhone(VoiceLanguage.EN) !in first)
        assertTrue(last.endsWith(phrases.messageRestOnPhone(VoiceLanguage.EN)))
    }
}
