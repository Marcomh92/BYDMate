package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.phonelink.PhoneRemovedReason
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How [MessagesService] executes the steps of the message queue (message queue plan 2.1, 2.2,
 * C-6): offer, answers, read, continue, reply question, their failure paths and the release of
 * the floor, through the real Stage and initiative engine.
 */
class MessagesQueueStepsTest : MessagesServiceHarness() {

    private val longText = "a".repeat(250) + ". " + "b".repeat(200) + " LAST-WORDS"

    private fun postAnna(text: String = "Running late", canMarkRead: Boolean = false, tsMs: Long = BASE_MS - 60_000L) {
        post(thread(canMarkRead = canMarkRead, messages = listOf(msg(text, tsMs = tsMs))))
    }

    private fun postJan(text: String = "Call me", tsMs: Long = BASE_MS - 30_000L) {
        post(thread(threadId = "th2", sender = "Jan", messages = listOf(msg(text, from = "Jan", tsMs = tsMs))))
    }

    /** The offer question was heard and its window is open. */
    private fun hearQuestion() {
        finishSpeaking()
        assertTrue("the question window is open", stage.isListeningWindowOpen())
    }

    private fun readAutomatically(vararg texts: String, canMarkRead: Boolean = false) {
        settings.setMessagesAutoRead(true)
        post(
            thread(
                canMarkRead = canMarkRead,
                messages = texts.mapIndexed { index, text -> msg(text, tsMs = BASE_MS - 60_000L + index) },
            ),
        )
    }

    private fun replies() = speech.allTexts().count { it == REPLY }

    // --- Offer and answers ---

    @Test
    fun `yes to the offer reads the chat at once`() {
        postAnna()
        assertEquals(1, timesSpoken(OFFER_ANNA))
        hearQuestion()

        assertTrue(answer(true))

        assertEquals("read without waiting for another tick", 1, timesSpoken("Running late"))
        assertTrue("the offer strip is taken away", "t1" in hiddenRefs)
        finishAndSettle()
        assertEquals("played", listed().single().state)
        assertEquals(1, replies())
    }

    @Test
    fun `no to the offer dismisses the chat without reading it`() {
        settings.setMessagesPlayMarksRead(true)
        postAnna(canMarkRead = true)
        hearQuestion()

        assertTrue(answer(false))
        settle()

        assertEquals("dismissed", listed().single().state)
        assertTrue("t1" in hiddenRefs)
        assertEquals(0, timesSpoken("Running late"))
        assertTrue("a refused message is not marked read on the phone", markReadCalls.isEmpty())
        assertEquals(0, replies())
    }

    @Test
    fun `a yes given while the question is being spoken is taken`() {
        postAnna()
        speech.lastHandle().fireStart()

        assertTrue(answer(true))

        assertEquals(1, timesSpoken("Running late"))
    }

    @Test
    fun `a yes given before the first audio of the question is not taken`() {
        postAnna()

        assertFalse("nothing was asked yet", answer(true))
        assertEquals(0, timesSpoken("Running late"))
    }

    @Test
    fun `a yes after the question window closed answers nothing`() {
        postAnna()
        hearQuestion()
        advance(60_000L - TICK_MS)
        assertFalse(stage.isListeningWindowOpen())

        assertFalse(answer(true))
        assertEquals(0, timesSpoken("Running late"))
        assertEquals("not played", listed().single().state)
    }

    @Test
    fun `an unanswered offer releases the floor once strip and window are gone`() {
        postAnna()
        postJan()
        hearQuestion()
        specs.single().onExpire?.invoke()
        tick()
        assertFalse("the window is still open", "Message from Jan" in spokenText())

        advance(45_000L)

        assertTrue("the next chat follows: ${spokenText()}", "Message from Jan" in spokenText())
        assertEquals("the unanswered messages stay unread", listOf(1, 1), listed().map { it.unreadCount })
        assertEquals("the unanswered chat is not offered again", 1, timesSpoken(OFFER_ANNA))
    }

    @Test
    fun `the offer note tells a following turn which chat was offered`() {
        postAnna("SENTINEL body")

        val note = events.single { it.startsWith(NOTE_PREFIX) }
        assertTrue(note, "(t1)" in note && "messages{read}" in note && "Anna" in note)
        assertFalse(note, "SENTINEL" in note)
    }

    // --- One chat at a time (Q-1, Q-3, Q-5, Q-13) ---

    @Test
    fun `nothing of a second chat is shown or spoken until the first is released`() {
        readAutomatically("From Anna")
        postJan("From Jan")
        advance(10_000L)

        assertEquals("one strip while Anna is read", listOf("t1"), specs.map { it.ref })
        assertTrue(events.none { it.startsWith("new message t2") })
        assertEquals(listOf("t1"), service.unread(wallNow).map { it.ref.value })
        assertEquals("list always shows all", 2, listed().size)

        finishAndSettle() // read-out, then the reply question
        assertEquals(1, replies())
        assertEquals(0, timesSpoken("From Jan"))

        runToIdle()
        assertEquals(1, timesSpoken("From Jan"))
        assertTrue(events.any { it.startsWith("new message t2") })
    }

    @Test
    fun `a message that arrives during the read-out is read before the reply question`() {
        readAutomatically("First words")
        speech.lastHandle().fireStart()
        postAnna("Second words", tsMs = BASE_MS - 1_000L)
        finishSpeaking()
        settle()

        assertEquals(1, timesSpoken("Second words"))
        assertEquals(0, replies())
        finishAndSettle()
        assertEquals(1, replies())
    }

    @Test
    fun `messages read takes the floor and the replaced chat comes back afterwards`() {
        readAutomatically("From Anna")
        postJan("From Jan")

        assertTrue(service.readAloud(chat("Jan").ref))

        assertEquals("read at once", 1, timesSpoken("From Jan"))
        runToIdle()
        assertEquals("Anna's interrupted chat is offered again", 1, timesSpoken(OFFER_ANNA))
        assertEquals(1, chat("Anna").unreadCount)
    }

    @Test
    fun `play on the offer strip while its question is asked reads at once`() {
        postAnna()
        speech.lastHandle().fireStart()

        specs.single().onPlay?.invoke()

        assertEquals(1, timesSpoken("Running late"))
    }

    // --- Reply question (Q-6) ---

    @Test
    fun `the removal caused by our own mark read keeps the reply question`() {
        settings.setMessagesPlayMarksRead(true)
        readAutomatically("Hello", canMarkRead = true)
        finishSpeaking()
        assertEquals(listOf("th1"), markReadCalls.toList())

        removeOnPhone("th1", PhoneRemovedReason.READ)
        settle()

        assertEquals(1, replies())
        assertTrue(events.none { it.contains("read on the phone") })
    }

    @Test
    fun `an answered chat releases the floor and records no phone event`() {
        readAutomatically("Hello")
        postJan("From Jan")
        finishAndSettle()
        val anna = chat("Anna").ref

        assertTrue(service.markReplied(anna))
        removeOnPhone("th1", PhoneRemovedReason.REPLIED)
        runToIdle()

        assertEquals("replied", chat("Anna").state)
        assertEquals(1, timesSpoken("From Jan"))
        assertTrue("$events", events.none { it.contains("read on the phone") || it.contains("dismissed") })
    }

    // Q-11: every question names the sender when the chat changed. The reply question of a chat
    // that had to give way is asked after another chat was read.
    @Test
    fun `a reply question that comes after another chat names its sender`() {
        readAutomatically("From Anna")
        postJan("From Jan")
        finishSpeaking() // Anna's reply question is now waiting for the voice hold to end
        assertTrue(service.readAloud(chat("Jan").ref))
        finishAndSettle() // Jan's reply question
        finishSpeaking()
        advance(45_000L) // Jan's window closes; Anna's question follows

        val questions = speech.allTexts().filter { it.endsWith("?") && (REPLY in it || "reply" in it.lowercase()) }
        assertEquals("$questions", 2, questions.size)
        assertTrue("the second question must name Anna: $questions", "Anna" in questions.last())
    }

    // --- Clearing and removals (Q-8) ---

    @Test
    fun `a chat read on the phone during the offer is withdrawn together with its question`() {
        postAnna()
        speech.lastHandle().fireStart()

        removeOnPhone("th1", PhoneRemovedReason.READ)
        settle()

        assertEquals("the spoken question is stopped", 1, withdrawnQuestions)
        assertTrue("t1" in hiddenRefs)
        assertTrue(pendingIds().isEmpty())
        assertFalse(answer(true))
        assertEquals(0, timesSpoken("Running late"))
    }

    @Test
    fun `clearing during the reply question drops it`() {
        readAutomatically("Hello")
        finishSpeaking()

        contentGate.clearAll()
        settle()

        assertEquals(0, replies())
        assertTrue(pendingIds().isEmpty())
        assertFalse(messageCardShown())
    }

    // --- Calls and barge-in (Q-7) ---

    @Test
    fun `a call during the read-out leaves it unread and offers it after the call`() {
        readAutomatically("Hello")
        val handle = speech.lastHandle()
        handle.fireStart()

        callActive = true
        stage.interrupt(forCall = true)
        handle.fireDrained()
        advance(30_000L)
        assertEquals("nothing during the call", 0, timesSpoken(OFFER_ANNA))
        assertEquals("not played", listed().single().state)

        callActive = false
        settle()
        assertEquals(1, timesSpoken(OFFER_ANNA))
        assertEquals("offered, not read again by itself", 1, timesSpoken("Hello"))
    }

    @Test
    fun `a call during the offer question asks it again after the call`() {
        postAnna()
        speech.lastHandle().fireStart()

        callActive = true
        stage.interrupt(forCall = true)
        advance(10_000L)
        assertEquals(1, timesSpoken(OFFER_ANNA))

        callActive = false
        settle()
        assertEquals(2, timesSpoken(OFFER_ANNA))
    }

    @Test
    fun `after a barge-in the chat is not offered before the conversation ended`() {
        readAutomatically("Hello")
        speech.lastHandle().fireStart()

        sessionOpen = true
        bargeIn()
        advance(30_000L)
        assertEquals(0, timesSpoken(OFFER_ANNA))
        assertEquals(1, timesSpoken("Hello"))

        sessionOpen = false
        settle()
        assertEquals(1, timesSpoken(OFFER_ANNA))
        assertEquals("never read by itself again", 1, timesSpoken("Hello"))
    }

    // --- Continue (O-5) ---

    @Test
    fun `no to continue marks the message played and read on the phone then asks reply`() {
        settings.setMessagesReadChars(300)
        settings.setMessagesPlayMarksRead(true)
        readAutomatically(longText, canMarkRead = true)
        finishSpeaking()
        assertTrue("not marked read while text is left: $markReadCalls", markReadCalls.isEmpty())
        settle()
        assertEquals(1, timesSpoken("Shall I continue?"))
        hearQuestion()

        assertTrue(answer(false))
        settle()

        assertEquals("played", listed().single().state)
        assertEquals(listOf("th1"), markReadCalls.toList())
        assertEquals(0, timesSpoken("LAST-WORDS"))
        assertEquals(1, replies())
    }

    @Test
    fun `an unanswered continue question ends the exchange and leaves the message unread`() {
        settings.setMessagesReadChars(300)
        readAutomatically(longText)
        finishAndSettle()

        runToIdle()
        postJan("From Jan")
        settle()

        assertEquals("not played", chat("Anna").state)
        assertEquals("the floor is free again", 1, timesSpoken("From Jan"))
        assertEquals(1, timesSpoken("Shall I continue?"))
    }

    @Test
    fun `messages read continues where the last part stopped`() {
        settings.setMessagesReadChars(300)
        readAutomatically(longText)
        finishAndSettle()

        assertTrue(service.readAloud(listed().single().ref))

        val next = speech.lastHandle().spokenTexts().joinToString(" ")
        assertTrue(next, "LAST-WORDS" in next)
        assertFalse("the part already heard is not repeated", "aaaaaaaaaa" in next)
    }

    // --- Every step ends on a failure path ---

    @Test
    fun `speech that is unavailable leaves the chat unread and frees the floor`() {
        speech.enabled = false
        readAutomatically("From Anna")
        postJan("From Jan")
        settle()

        assertEquals("the second chat got its turn", listOf("t1", "t2"), specs.map { it.ref })
        assertEquals(listOf(1, 1), listed().map { it.unreadCount })
        assertTrue(pendingIds().isEmpty())
        advance(90_000L)
        assertFalse("no card stays held", messageCardShown())
    }

    @Test
    fun `a read-out that drains without any audio counts as not heard`() {
        readAutomatically("From Anna")

        speech.lastHandle().fireDrained()
        settle()

        assertEquals("not played", listed().single().state)
        assertEquals(0, replies())
        postJan("From Jan")
        settle()
        assertEquals(1, timesSpoken("From Jan"))
    }

    @Test
    fun `a reply turn that keeps failing is given up and does not block the next chat`() {
        failTurns = true
        readAutomatically("From Anna")
        finishAndSettle()
        advance(60_000L)
        postJan("From Jan")
        settle()

        assertEquals(1, delivered.count { it.action == null && it.kind == InitiativeKind.MESSAGE_READING })
        assertEquals(1, timesSpoken("From Jan"))
    }

    @Test
    fun `a strip that cannot be shown still asks and reads`() {
        every { notifier.show(any()) } throws IllegalStateException("no window")
        mockkStatic(Log::class)
        try {
            every { Log.w(any<String>(), any<String>()) } returns 0
            postAnna()
            hearQuestion()

            assertTrue(answer(true))
            assertEquals(1, timesSpoken("Running late"))
        } finally {
            unmockkStatic(Log::class)
        }
    }

    @Test
    fun `an offer whose strip never expires is released after sixty idle seconds`() {
        postAnna()
        postJan()
        hearQuestion()

        advance(120_000L)

        assertTrue("Q-9: ${spokenText()}", "Message from Jan" in spokenText())
    }

    // --- Earlier messages and the card ---

    @Test
    fun `the summary strip waits while another chat has the floor`() {
        postAnna()
        connect(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("Earlier", from = "Jan"))))

        assertTrue(specs.none { it.kind == VisibleStripKind.EARLIER_MESSAGES })
        hearQuestion()
        assertTrue(answer(false))
        settle()
        assertEquals(1, specs.count { it.kind == VisibleStripKind.EARLIER_MESSAGES })
    }

    @Test
    fun `the message card stays during the exchange and counts down after its release`() {
        readAutomatically("Look at this")
        speech.lastHandle().fireStart()
        assertTrue(messageCardShown())
        finishSpeaking()
        sessionOpen = true
        advance(50_000L)
        assertTrue("held while the exchange lasts", messageCardShown())

        sessionOpen = false
        runToIdle()

        assertFalse("released with the floor", messageCardShown())
    }

    @Test
    fun `a new message of the same chat is added to the visible card`() {
        readAutomatically("First words")
        speech.lastHandle().fireStart()

        postAnna("Second words", tsMs = BASE_MS - 1_000L)

        assertEquals(listOf("First words", "Second words"), cardUpdates.last().content.lines.map { it.text })
        assertEquals(1, shownMessageCards().size)
    }

    // --- Privacy ---

    @Test
    fun `no message text in step ids triggers events or logs`() {
        val logged = mutableListOf<String>()
        mockkStatic(Log::class)
        try {
            every { Log.w(any<String>(), any<String>()) } answers { logged += secondArg<String>(); 0 }
            every { Log.w(any<String>(), any<String>(), any()) } answers { logged += secondArg<String>(); 0 }
            every { notifier.show(any()) } throws IllegalStateException("SENTINEL-BODY")
            readAutomatically("SENTINEL-BODY")
            val ids = pendingIds().toMutableList()
            finishAndSettle()

            val items: List<Initiative> = delivered.toList()
            ids += items.map { it.id }
            assertTrue("$ids", ids.none { "SENTINEL" in it })
            assertTrue(items.none { "SENTINEL" in it.triggerText || "SENTINEL" in it.triggerAttributes.toString() })
            assertTrue("$events", events.none { "SENTINEL" in it })
            assertTrue("the failure was logged", logged.isNotEmpty())
            assertTrue("$logged", logged.none { "SENTINEL" in it })
        } finally {
            unmockkStatic(Log::class)
        }
    }
}
