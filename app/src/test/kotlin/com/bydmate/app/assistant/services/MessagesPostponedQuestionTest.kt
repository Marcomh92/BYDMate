package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A continue question the driver postpones by asking for another chat, and the card of the rest. */
class MessagesPostponedQuestionTest : MessagesServiceHarness() {

    private val phrases = PhraseCatalog()
    private val en = VoiceLanguage.EN
    private val rest = "b".repeat(200)
    private val longText = "a".repeat(250) + ". " + rest

    private val plainQuestion get() = phrases.continuePrompt(en)
    private val namedQuestion get() = phrases.continuePromptFrom(en, "Anna")

    private fun waitFor(phrase: String) {
        repeat(30) {
            if (phrase in spokenText()) return
            finishSpeaking()
            advance(5_000L)
        }
        assertTrue("never said \"$phrase\": ${spokenText()}", phrase in spokenText())
    }

    private fun annaUpToContinue() {
        settings.setMessagesReadChars(300)
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(msg(longText))))
        waitFor(plainQuestion)
    }

    private fun postJan() {
        post(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("From Jan", from = "Jan"))))
    }

    /** Jan's strip is shown and left alone, so that it can still be tapped later. */
    private fun janStripLeftBehind() {
        postJan()
        specs.single().onExpire?.invoke()
        runToIdle()
    }

    private fun askForJanByVoice() {
        bargeIn()
        assertTrue(service.readAloud(chat("Jan").ref))
    }

    private fun tapJan() {
        specs.first { it.sender == "Jan" }.onPlay?.invoke()
    }

    private fun annaCards(): List<MessageCard> = shownMessageCards().filter { "Anna" == it.content.sender }

    // --- The question comes back ---

    @Test
    fun `a continue question postponed by voice comes back named and yes reads the rest`() {
        annaUpToContinue()
        postJan()
        askForJanByVoice()
        assertEquals(1, timesSpoken("From Jan"))
        assertEquals("Anna stays unread", 1, chat("Anna").unreadCount)

        waitFor(namedQuestion)
        assertEquals(1, chat("Anna").unreadCount)
        assertEquals(0, timesSpoken(rest))
        speech.lastHandle().fireStart()
        assertTrue(answer(true))
        waitFor(rest)
        val repliesBefore = timesSpoken(REPLY)
        finishAndSettle()

        assertEquals(1, timesSpoken(rest))
        assertEquals("read from where it stopped", 1, timesSpoken("a".repeat(250)))
        assertEquals(0, chat("Anna").unreadCount)
        assertEquals("reply question for Anna: ${spokenText()}", repliesBefore + 1, timesSpoken(REPLY))
    }

    private fun assertTapStopsTheQuestion() {
        tapJan()

        assertEquals("read at once: ${spokenText()}", 1, timesSpoken("From Jan"))
        assertFalse("the question window is closed", stage.isListeningWindowOpen())
        assertEquals(1, chat("Anna").unreadCount)

        waitFor(namedQuestion)
        speech.lastHandle().fireStart()
        assertTrue(answer(true))
        waitFor(rest)
    }

    @Test
    fun `Play on another chat while the continue question is spoken stops it and it comes back`() {
        janStripLeftBehind()
        annaUpToContinue()
        speech.lastHandle().fireStart()

        assertTapStopsTheQuestion()
    }

    @Test
    fun `Play on another chat while the continue window is open closes it and it comes back`() {
        janStripLeftBehind()
        annaUpToContinue()
        finishSpeaking()
        assertTrue(stage.isListeningWindowOpen())

        assertTapStopsTheQuestion()
    }

    @Test
    fun `no answer to the postponed question leaves the text unread without further questions`() {
        annaUpToContinue()
        postJan()
        askForJanByVoice()
        waitFor(namedQuestion)
        val questions = timesSpoken(namedQuestion)

        repeat(3) { runToIdle() }

        assertEquals(questions, timesSpoken(namedQuestion))
        assertEquals(1, timesSpoken(plainQuestion))
        assertEquals(1, chat("Anna").unreadCount)
        assertEquals(0, timesSpoken(rest))
        assertFalse("the card is released", messageCardShown())
    }

    // --- The card of the rest ---

    @Test
    fun `the continuation after another chat has a card with the full text again`() {
        annaUpToContinue()
        postJan()
        askForJanByVoice()
        waitFor(namedQuestion)
        val before = annaCards().size
        speech.lastHandle().fireStart()
        assertTrue(answer(true))
        waitFor(rest)
        speech.lastHandle().fireStart()

        assertEquals("a new card for the rest", before + 1, annaCards().size)
        assertEquals(listOf(longText), annaCards().last().content.lines.map { it.text })
        assertTrue(messageCardShown())
        runToIdle()
        advance(120_000L)
        assertFalse("released after the exchange", messageCardShown())
    }

    @Test
    fun `a card the driver closed does not come back with the continuation`() {
        annaUpToContinue()
        speech.lastHandle().fireStart()
        stage.closeByDriver()
        val before = annaCards().size
        postJan()
        askForJanByVoice()
        waitFor(namedQuestion)
        speech.lastHandle().fireStart()
        assertTrue(answer(true))
        waitFor(rest)
        speech.lastHandle().fireStart()

        assertEquals(before, annaCards().size)
    }

    @Test
    fun `a card that is still up stays the same one for the continuation`() {
        annaUpToContinue()
        val card = annaCards().single()
        speech.lastHandle().fireStart()
        assertTrue(answer(true))
        waitFor(rest)
        speech.lastHandle().fireStart()

        assertEquals(listOf(card.id), annaCards().map { it.id })
        assertTrue(messageCardShown())
        runToIdle()
        advance(120_000L)
        assertFalse("released after the exchange", messageCardShown())
    }
}
