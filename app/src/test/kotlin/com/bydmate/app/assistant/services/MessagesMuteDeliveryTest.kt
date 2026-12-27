package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.phonelink.PhoneMessageThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The delivery after a mute (rules M-8 and M-9 of the message text display and muting plan): when it
 * has to wait, what the car had not seen, content clearing, races and the merge with the backlog.
 */
class MessagesMuteDeliveryTest : MessagesMutingHarness() {

    // --- When the delivery has to wait (M-9) ---

    @Test
    fun `a failed request is made again after 30 seconds`() {
        muteAnna()
        arrive(anna("Running late"))
        phoneAnswers = false
        endAnHourMute()
        val failed = activeRequests.size
        assertTrue(failed >= 1)

        phoneAnswers = true
        advance(31_000L)
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `after its retries a delivery waits for the next session`() {
        muteAnna()
        arrive(anna("Running late"))
        phoneAnswers = false
        endAnHourMute()
        sleep(10 * 60_000L)
        advance(120_000L)
        val tried = activeRequests.size
        assertTrue("tried $tried times", tried in 2..3)
        advance(120_000L)
        assertEquals("no endless retrying", tried, activeRequests.size)

        phoneAnswers = true
        sessionReady()
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `with the car off nothing is asked and the next session delivers`() {
        muteAnna()
        arrive(anna("Running late"))
        carOff = true

        endAnHourMute()

        assertTrue(activeRequests.isEmpty())
        assertTrue(specs.isEmpty())
        carOff = false
        sessionReady()
        settle()
        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `a delivery still waiting a day after the mute ended is given up`() {
        muteAnna()
        arrive(anna("Running late"))
        carOff = true
        endAnHourMute()

        sleep(24 * HOUR_MS)
        carOff = false
        sessionReady()
        settle()

        assertTrue(activeRequests.isEmpty())
        assertTrue(specs.isEmpty())
    }

    @Test
    fun `a group set to ignore is not presented at the end of a mute`() {
        mutes.muteEveryone(MuteDuration.ONE_HOUR, null)
        arrive(family("Dinner at six"))
        arrive(anna("Running late"))
        settings.setMessagesGroups(MessagesGroups.IGNORE)

        endAnHourMute()
        settle()

        assertEquals(listOf("Anna"), messageStrips().map { it.sender })
        assertEquals(1, specs.size)
    }

    // --- What the car had not seen, clearing, races ---

    private fun kim(text: String, tsMs: Long = wallNow): PhoneMessageThread =
        thread(threadId = "th3", sender = "Kim", messages = listOf(msg(text, from = "Kim", tsMs = tsMs)))

    /** The phone shows it, but its push never reached the car. */
    private fun onlyOnPhone(thread: PhoneMessageThread) {
        phoneShows += thread
    }

    @Test
    fun `an unseen recent message of an unmuted chat is announced by the catch-up`() {
        muteAnna()
        arrive(anna("Running late"))
        sleep(HOUR_MS - 3 * 60_000L)
        onlyOnPhone(jan("Just now"))

        sleep(3 * 60_000L)
        settle()

        assertTrue(announced(), specs.any { "Jan" in it.sender })
    }

    @Test
    fun `an unseen old message of an unmuted chat is kept unread and joins its next offer`() {
        muteAnna(MuteDuration.FOUR_HOURS)
        sleep(30 * 60_000L)
        onlyOnPhone(jan("Old one"))

        sleep(4 * HOUR_MS)
        settle()

        assertTrue("not announced: ${announced()}", specs.isEmpty())
        assertEquals(1, listed().single { it.sender == "Jan" }.unreadCount)

        arrive(jan("New one"))
        settle()

        assertEquals("Jan", specs.last().sender)
        assertEquals(2, specs.last().count)
    }

    @Test
    fun `an unseen message of a chat under another mute is held by the catch-up`() {
        muteAnna(MuteDuration.ONE_HOUR)
        mutes.muteContact("Jan", emptyList(), MuteDuration.FOUR_HOURS)
        arrive(anna("Running late"))
        sleep(HOUR_MS - 3 * 60_000L)
        onlyOnPhone(jan("Just now"))

        sleep(3 * 60_000L)
        settle()

        assertTrue(announced(), specs.none { "Jan" in it.sender })
        assertTrue(service.unreadOfAllChats(wallNow).none { it.sender == "Jan" })
    }

    private fun assertNotRepeatedAfterClearing(handle: () -> Unit) {
        muteAnna()
        arrive(anna("Running late"))
        handle()
        runToIdle()
        specs.clear()

        // Car off and on, or the link down for ten minutes: the content gate clears the inbox.
        service.clearLinkContent()
        connect(*phoneShows.toTypedArray())
        endAnHourMute()
        sessionReady()
        settle()
        service.clearLinkContent()
        connect(*phoneShows.toTypedArray())
        sessionReady()
        settle()

        assertTrue(announced(), specs.isEmpty())
    }

    @Test
    fun `a message heard during a mute is not repeated after the content was cleared`() =
        assertNotRepeatedAfterClearing {
            service.readAloud(listed().single().ref)
            tick()
        }

    @Test
    fun `a message dismissed during a mute is not repeated after the content was cleared`() =
        assertNotRepeatedAfterClearing { service.dismiss(listed().single().ref) }

    @Test
    fun `interrupting the read-out of a muted chat brings no strip or question`() {
        muteAnna()
        arrive(anna("Running late"))
        service.readAloud(listed().single().ref)
        tick()
        speech.lastHandle().fireStart()

        bargeIn()
        runToIdle()

        assertTrue(announced(), specs.isEmpty())
        assertEquals(0, timesSpoken(OFFER_ANNA))
        assertEquals(0, timesSpoken(REPLY))
        assertTrue(!stage.isListeningWindowOpen())
    }

    @Test
    fun `muting everyone while a summary waits for the floor brings its messages back`() {
        arrive(anna("Running late"))
        val waiting = arrayOf(jan("Call me"), kim("Hello"))
        phoneShows += waiting
        connect(*waiting)

        muteOnStrip(specs.first { it.sender == "Anna" }, MuteScope.EVERYONE, MuteDuration.ONE_HOUR)
        runToIdle()
        specs.clear()

        endAnHourMute()
        sessionReady()
        settle()

        val back = specs.joinToString { it.sender }
        assertTrue("came back: $back", "Jan" in back && "Kim" in back)
    }

    @Test
    fun `a message sent just before a mute and pushed after it is delivered at its end`() {
        val sentAt = wallNow
        sleep(5 * 60_000L)
        muteAnna()

        arrive(anna("Running late", tsMs = sentAt))
        assertTrue(specs.isEmpty())
        endAnHourMute()
        settle()

        assertEquals("Anna", announced())
    }

    @Test
    fun `muting a waiting chat from settings holds what was waiting and delivers it later`() {
        arrive(anna("Running late"))
        arrive(jan("Call me"))
        sleep(5 * 60_000L)

        mutes.muteContact("Jan", emptyList(), MuteDuration.ONE_HOUR)
        runToIdle()
        assertEquals("Anna", announced())

        endAnHourMute()
        settle()

        assertEquals("Anna, Jan", announced())
    }

    /** Anna's mute ran out without a phone, and Jan and Kim wrote meanwhile. */
    private fun reconnectAfterMute(): Array<PhoneMessageThread> {
        muteAnna()
        arrive(anna("Running late"))
        phoneAnswers = false
        endAnHourMute()
        advance(120_000L)
        val backlog = arrayOf(jan("Call me"), kim("Hello"))
        phoneShows += backlog
        return backlog
    }

    @Test
    fun `connect backlog and catch-up give one summary whose Play covers all chats`() {
        val backlog = reconnectAfterMute()

        phoneAnswers = true
        connect(*backlog)
        sessionReady()
        settle()

        val summary = specs.last()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, summary.kind)
        assertEquals(3, summary.count)
        for (name in listOf("Anna", "Jan", "Kim")) assertTrue(summary.sender, name in summary.sender)

        checkNotNull(summary.onPlay).invoke()
        tick()
        runToIdle()
        runToIdle()

        for (text in listOf("Running late", "Call me", "Hello")) assertEquals(text, 1, timesSpoken(text))
    }

    @Test
    fun `when the catch-up fails the backlog summary remains`() {
        val backlog = reconnectAfterMute()

        connect(*backlog)
        sessionReady()
        settle()

        val summary = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, summary.kind)
        assertEquals("Jan, Kim", summary.sender)
        assertTrue("not taken off the screen", hiddenRefs.none { it == summary.ref })
    }

    // --- Catch-up first, then the connect backlog ---

    /** Anna's mute ran out without a phone; the session's catch-up then offers her chat on its own. */
    private fun offerAnnaByCatchUp() {
        muteAnna()
        arrive(anna("Running late"))
        phoneAnswers = false
        endAnHourMute()
        advance(120_000L)
        phoneAnswers = true
        sessionReady()
        settle()
        assertEquals(VisibleStripKind.MESSAGE, specs.single().kind)
    }

    private fun connectBacklog() {
        val backlog = arrayOf(jan("Call me"), kim("Hello"))
        phoneShows += backlog
        connect(*backlog)
    }

    private fun assertSummaryOfAllPlaysEveryMessage() {
        val summary = specs.last { it.kind == VisibleStripKind.EARLIER_MESSAGES }
        for (name in listOf("Anna", "Jan", "Kim")) assertTrue(summary.sender, name in summary.sender)

        checkNotNull(summary.onPlay).invoke()
        tick()
        runToIdle()
        runToIdle()

        for (text in listOf("Running late", "Call me", "Hello")) assertEquals(text, 1, timesSpoken(text))
    }

    @Test
    fun `a backlog after the catch-up of one chat withdraws its offer for one summary`() {
        offerAnnaByCatchUp()

        connectBacklog()
        settle()

        assertEquals(VisibleStripKind.EARLIER_MESSAGES, specs.last().kind)
        assertEquals(3, specs.last().count)
        assertSummaryOfAllPlaysEveryMessage()
    }

    @Test
    fun `a backlog during the offer question stops it and no yes reads the chat`() {
        offerAnnaByCatchUp()
        finishSpeaking()
        assertTrue(stage.isListeningWindowOpen())

        connectBacklog()
        settle()

        assertTrue("the offer question is closed", !stage.isListeningWindowOpen())
        assertTrue("the withdrawn question takes no answer", !answer(true))
        assertEquals(0, timesSpoken("Running late"))
        assertSummaryOfAllPlaysEveryMessage()
    }

    @Test
    fun `no message is lost when the withdrawn offer was already being answered`() {
        offerAnnaByCatchUp()
        finishSpeaking()
        val accept = checkNotNull(claimYes()) { "the offer takes the answer" }

        connectBacklog()
        stage.interrupt()
        accept()
        runToIdle()

        assertSummaryOfAllPlaysEveryMessage()
    }
}
