package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of the second queue review, as the service executes them. */
class MessagesFinalReviewTest : MessagesServiceHarness() {

    private val phrases = PhraseCatalog()
    private val en = VoiceLanguage.EN
    private val longText = "a".repeat(250) + ". " + "b".repeat(200)

    private fun autoRead(text: String) {
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(msg(text))))
    }

    private fun postJan() {
        post(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("From Jan", from = "Jan"))))
    }

    private fun recordingsPlayed() = speech.handles.sumOf { it.recordings().size }

    // --- Asked through the model ---

    @Test
    fun `a voice message asked for in a running turn plays right after that turn`() {
        mediaAnswer = { recording() }
        post(thread(messages = listOf(voiceMsg())))
        bargeIn() // the driver says "read it"
        turnRunning = true

        assertTrue(service.readAloud(listed().single().ref))
        stage.announceAppPhrase("Here it is.")
        initiatives.submit(Initiative(id = "r1", kind = InitiativeKind.REMINDER, text = "Buy milk"))
        advance(2_000L)
        finishSpeaking()
        advance(2_000L)
        assertEquals("not during the turn", 0, recordingsPlayed())

        turnRunning = false
        settle()

        assertEquals("spoken: ${spokenText()}", 1, recordingsPlayed())
    }

    // --- An interrupted repeat ---

    @Test
    fun `an offer after an interrupted repeat of played messages reads something on yes`() {
        autoRead("Hello")
        runToIdle()
        settings.setMessagesAutoRead(false)
        assertEquals("played", listed().single().state)
        assertTrue(service.readAloud(listed().single().ref))
        val handle = speech.lastHandle()
        handle.fireStart()

        callActive = true
        stage.interrupt(forCall = true)
        handle.fireDrained()
        advance(5_000L)
        callActive = false
        settle()

        if (timesSpoken(OFFER_ANNA) > 0) {
            val heardBefore = timesSpoken("Hello")
            finishSpeaking()
            assertTrue(answer(true))
            settle()
            assertEquals("yes must read something: ${spokenText()}", heardBefore + 1, timesSpoken("Hello"))
        }
    }

    // --- Be quiet ---

    @Test
    fun `be quiet holds a later message of an accepted chat`() {
        post(thread(messages = listOf(msg("First words", tsMs = BASE_MS - 60_000L))))
        finishSpeaking()
        assertTrue(answer(true))
        assertEquals(1, timesSpoken("First words"))

        initiatives.setBeQuiet()
        post(thread(messages = listOf(msg("Second words", tsMs = BASE_MS - 1_000L))))
        runToIdle()

        assertEquals("spoken: ${spokenText()}", 0, timesSpoken("Second words"))
        assertEquals("no new offer: ${spokenText()}", 1, timesSpoken(OFFER_ANNA))
        assertEquals(1, listed().single().unreadCount)
    }

    // --- Calls ---

    @Test
    fun `a call during the continue question asks it again after the call`() {
        settings.setMessagesReadChars(300)
        autoRead(longText)
        finishSpeaking()
        settle()
        val question = phrases.continuePrompt(en)
        assertEquals(1, timesSpoken(question))
        speech.lastHandle().fireStart()

        callActive = true
        stage.interrupt(forCall = true)
        advance(10_000L)
        assertEquals(1, timesSpoken(question))
        callActive = false
        settle()

        assertEquals("spoken: ${spokenText()}", 2, timesSpoken(question))
    }

    // --- Named questions ---

    /** Jan's exchange runs between Anna's read-out and her next question, so that it names her. */
    private fun janComesBetween() {
        postJan()
        finishSpeaking()
        assertTrue(service.readAloud(chat("Jan").ref))
        finishAndSettle()
    }

    private fun waitForSpoken(question: String) {
        repeat(20) {
            if (question in spokenText()) return
            finishSpeaking()
            advance(5_000L)
        }
    }

    private fun modelInputAfterATurn(): String {
        llm.enqueue { text("Sure.") }
        runBlocking { assistant.engine.startTurn(TurnInput.voice("what did you ask")) }
        return llm.requests.flatMap { it.messages }.joinToString("\n") { it.toString() }
    }

    private fun assertOnlyUnnamedWording(named: String) {
        assertTrue("the driver hears the name: ${spokenText()}", named in spokenText())
        assertTrue("session transcript: $recordedReplies", recordedReplies.none { named in it })
        assertTrue("events: $events", events.none { named in it })
        assertFalse("model input", named in modelInputAfterATurn())
    }

    @Test
    fun `a named reply question reaches transcript and model only unnamed also after a barge-in`() {
        autoRead("From Anna")
        janComesBetween()
        val named = phrases.replyPromptTo(en, "Anna")
        waitForSpoken(named)
        speech.lastHandle().fireStart()
        bargeIn()

        assertOnlyUnnamedWording(named)
    }

    @Test
    fun `a named continue question reaches transcript and model only unnamed also after a barge-in`() {
        settings.setMessagesReadChars(300)
        autoRead(longText)
        janComesBetween()
        val named = phrases.continuePromptFrom(en, "Anna")
        waitForSpoken(named)
        speech.lastHandle().fireStart()
        bargeIn()

        assertOnlyUnnamedWording(named)
    }

    // --- Screen ---

    @Test
    fun `the number of an unknown sender is masked in the screen context`() {
        val number = "+31612345678"
        settings.setMessagesAutoRead(true)
        post(thread(sender = number, number = number, messages = listOf(msg("Hello", from = number))))
        speech.lastHandle().fireStart()

        val card = checkNotNull(stage.visibleCard()) { "no card" }

        assertEquals(VisibleCardKind.MESSAGE, card.kind)
        assertFalse(card.toScreenText(), "612345678" in card.toScreenText())
    }

    // --- Groups ---

    @Test
    fun `a group photo and a group voice message name the sender and the group`() {
        mediaAnswer = { recording() }
        settings.setMessagesAutoRead(true)
        val photo = msg(
            "\uD83D\uDCF7 Photo",
            from = "Jan",
            tsMs = BASE_MS - 2_000L,
            media = PhoneMedia("p1", PhoneMediaKind.IMAGE),
        )
        val voice = voiceMsg("a1", BASE_MS - 1_000L).copy(from = "Piet")
        post(thread(group = true, title = "Family", sender = null, messages = listOf(photo, voice)))
        runToIdle()

        val spoken = spokenText()
        assertTrue(spoken, phrases.photoSentInGroup(en, "Jan", "Family") in spoken)
        assertTrue(spoken, phrases.voiceMessageSentInGroup(en, "Piet", "Family") in spoken)
    }

    // --- No window without speech ---

    @Test
    fun `speech switched off during the chime leaves no listening window`() {
        every { notifier.willChime(any()) } returns true
        post(thread(messages = listOf(msg("Running late"))))

        prefs.seed(SettingsRepository.KEY_TTS_ENABLED, false)
        speech.enabled = false
        advance(3_000L)

        assertEquals(0, timesSpoken(OFFER_ANNA))
        assertFalse(stage.isListeningWindowOpen())
        assertFalse(answer(true))
    }

    @Test
    fun `a missing voice leaves no listening window`() {
        speech.enabled = false
        post(thread(messages = listOf(msg("Running late"))))
        advance(3_000L)

        assertFalse(stage.isListeningWindowOpen())
        assertFalse(answer(true))
    }
}
