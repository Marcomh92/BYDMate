package com.bydmate.app.assistant.services

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.phonelink.PhoneMediaResult
import com.bydmate.app.phonelink.PhoneRemovedReason
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sharpened queue rules of the C-6 review, as the service executes them. */
class MessagesQueueRulesExecutionTest : MessagesServiceHarness() {

    private fun autoRead(vararg texts: String, canMarkRead: Boolean = false) {
        settings.setMessagesAutoRead(true)
        post(
            thread(
                canMarkRead = canMarkRead,
                messages = texts.mapIndexed { index, text -> msg(text, tsMs = BASE_MS - 60_000L + index) },
            ),
        )
    }

    private fun recordingsPlayed() = speech.handles.sumOf { it.recordings().size }

    private fun speechOff() {
        prefs.seed(SettingsRepository.KEY_TTS_ENABLED, false)
        speech.enabled = false
    }

    // --- Busy, checked again right before speaking ---

    @Test
    fun `a session opened while a recording downloads keeps it waiting`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { if (mediaCalls.size == 1) download.await() else recording() }
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(voiceMsg())))

        sessionOpen = true
        download.complete(recording())
        advance(3_000L)
        assertEquals("nothing is played into the session", 0, recordingsPlayed())

        sessionOpen = false
        settle()
        assertTrue(
            "the message is not lost: ${spokenText()}",
            recordingsPlayed() == 1 || OFFER_ANNA in spokenText(),
        )
    }

    @Test
    fun `a running turn without a voice session holds the offer`() {
        turnRunning = true
        post(thread(messages = listOf(msg("Running late"))))
        advance(5_000L)

        assertTrue("nothing is asked during the turn: ${spokenText()}", speech.allTexts().isEmpty())
        assertTrue("no strip during the turn", specs.isEmpty())

        turnRunning = false
        settle()
        assertEquals(1, timesSpoken(OFFER_ANNA))
    }

    // --- Play ---

    @Test
    fun `play on another chat while an offer is open reads that chat next`() {
        connect(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("From Jan", from = "Jan"))))
        post(thread(messages = listOf(msg("From Anna"))))
        assertEquals(1, timesSpoken(OFFER_ANNA))
        speech.lastHandle().fireStart()

        specs.first().onPlay?.invoke()
        settle()

        assertEquals("the tapped chat is read", 1, timesSpoken("From Jan"))
        assertEquals(0, timesSpoken("From Anna"))
        assertEquals("not played", chat("Anna").state)
    }

    // --- Speech off ---

    @Test
    fun `with speech off a new message is a strip only`() {
        speechOff()
        post(thread(messages = listOf(msg("Running late"))))
        settle()

        assertEquals(1, specs.size)
        assertFalse("no question window without a question", stage.isListeningWindowOpen())
        assertFalse(answer(true))
        assertTrue("$events", events.none { it.startsWith(NOTE_PREFIX) })
        assertEquals("not played", listed().single().state)
    }

    @Test
    fun `with speech off a long message asks no continue question`() {
        speechOff()
        settings.setMessagesReadChars(300)
        autoRead("a".repeat(250) + ". " + "b".repeat(200))
        settle()

        assertFalse(stage.isListeningWindowOpen())
        assertTrue("$events", events.none { it.startsWith(NOTE_PREFIX) })
        assertEquals(1, listed().single().unreadCount)
    }

    // --- Own reply and mark-read ---

    @Test
    fun `the echo of our mark read leaves a newer message to be read`() {
        settings.setMessagesPlayMarksRead(true)
        autoRead("First words", canMarkRead = true)
        finishSpeaking()
        sessionOpen = true
        post(thread(canMarkRead = true, messages = listOf(msg("Second words", tsMs = BASE_MS - 1_000L))))
        assertEquals(listOf("th1"), markReadCalls.toList())
        assertEquals(1, listed().single().unreadCount)

        removeOnPhone("th1", PhoneRemovedReason.READ)
        assertEquals(1, listed().single().unreadCount)
        sessionOpen = false
        runToIdle()

        assertEquals(1, timesSpoken("Second words"))
    }

    @Test
    fun `our own reply leaves a message that arrived during the dialog to be read`() {
        autoRead("First words")
        finishAndSettle()
        sessionOpen = true
        post(thread(messages = listOf(msg("Second words", tsMs = BASE_MS - 1_000L))))

        assertTrue(service.markReplied(listed().single().ref))
        removeOnPhone("th1", PhoneRemovedReason.REPLIED)
        assertEquals(1, listed().single().unreadCount)
        sessionOpen = false
        runToIdle()

        assertEquals(1, timesSpoken("Second words"))
    }

    // --- Handled on the phone before anything was heard ---

    @Test
    fun `a chat read on the phone before the first audio is not read aloud`() {
        autoRead("Read me")
        val handle = speech.lastHandle()
        val stops = speech.stopCalls

        removeOnPhone("th1", PhoneRemovedReason.READ)

        assertTrue("the queued speech is stopped before it is heard", speech.stopCalls > stops || handle.superseded)
        runToIdle()
        assertEquals(1, timesSpoken("Read me"))
        assertTrue("$events", events.none { it == "message t1 played" })
    }

    @Test
    fun `a chat answered on the phone while it waits is never read`() {
        sessionOpen = true
        autoRead("Read me")

        removeOnPhone("th1", PhoneRemovedReason.REPLIED)
        sessionOpen = false
        runToIdle()

        assertEquals(0, timesSpoken("Read me"))
    }

    // --- Read-out, card and privacy limits ---

    @Test
    fun `one read-out part holds at most one recording and nothing unheard counts as played`() {
        mediaAnswer = { recording() }
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(voiceMsg("a1", BASE_MS - 2_000L), voiceMsg("a2", BASE_MS - 1_000L))))

        assertEquals(1, speech.lastHandle().recordings().size)
        finishSpeaking()
        assertTrue("the second recording is still to be heard", listed().single().unreadCount >= 1)

        runToIdle()
        assertTrue("${speech.handles.map { it.recordings().size }}", speech.handles.all { it.recordings().size <= 1 })
    }

    @Test
    fun `the message card holds the newest twenty messages`() {
        autoRead(*Array(25) { "line-$it" })
        speech.lastHandle().fireStart()

        val lines = shownMessageCards().single().content.lines.map { it.text }

        assertEquals((5..24).map { "line-$it" }, lines)
    }

    @Test
    fun `a group title never reaches the events or the reply trigger`() {
        val title = "SECRET-TITLE"
        fun group(threadId: String, text: String) = thread(
            threadId = threadId,
            group = true,
            title = title,
            sender = null,
            messages = listOf(msg(text, from = "Jan")),
        )
        connect(group("g1", "backlog"))
        post(group("g2", "fresh"))
        settle()
        assertTrue(service.readAloud(listed().first().ref))
        finishAndSettle()
        service.dismiss(listed().first().ref)

        assertTrue("events were recorded", events.isNotEmpty())
        assertTrue("$events", events.none { title in it })
        assertTrue(delivered.none { title in it.triggerText })
    }

    @Test
    fun `the chime of a new strip sounds before the spoken offer`() {
        every { notifier.willChime(any()) } returns true

        post(thread(messages = listOf(msg("Running late"))))

        assertEquals(1, specs.size)
        assertEquals("the chime plays first", 0, timesSpoken(OFFER_ANNA))
        advance(1_000L)
        assertEquals(1, timesSpoken(OFFER_ANNA))
    }

    // --- A strip that is gone closes the offer ---

    private fun postAnnaAndJan() {
        post(thread(messages = listOf(msg("From Anna"))))
        post(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("From Jan", from = "Jan"))))
    }

    @Test
    fun `a replaced strip closes the offer at once`() {
        settings.setMessagesOfferAloud(false)
        postAnnaAndJan()
        assertEquals(listOf("t1"), specs.map { it.ref })

        specs.single().onReplaced?.invoke()
        tick()

        assertEquals("the next chat follows without the stall timeout", listOf("t1", "t2"), specs.map { it.ref })
        assertEquals("not played", chat("Anna").state)
    }

    // --- Counts ---

    @Test
    fun `the briefing count covers all chats while one has the floor`() {
        postAnnaAndJan()

        assertEquals(listOf("t1"), service.unread(wallNow).map { it.ref.value })
        assertEquals(listOf("t1", "t2"), service.unreadOfAllChats(wallNow).map { it.ref.value }.sorted())
    }
}
