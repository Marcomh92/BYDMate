package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.phonelink.PhoneRemovedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Muting in the message inbox (rules M-1 and M-6 to M-10 of the message text display and muting
 * plan), through the real Stage, exchange and initiative engine. The phone of the harness answers
 * `messages.active` as the link contract says: a thread counts by its newest message.
 */
class MessagesMutingTest : MessagesMutingHarness() {

    // --- A muted chat (M-1) ---

    @Test
    fun `a muted chat is stored without strip question event or unread entry`() {
        muteAnna()

        arrive(anna("Are you there"))
        settle()

        assertNothingPresented()
        val stored = listed().single()
        assertEquals("Are you there", stored.messages.single().text)
        assertNotNull(service.resolve(stored.ref, com.bydmate.app.assistant.entities.EntityStore(), 1L))
    }

    @Test
    fun `a muted chat is not read out by automatic reading`() {
        settings.setMessagesAutoRead(true)
        muteAnna()

        arrive(anna("Are you there"))
        runToIdle()

        assertNothingPresented()
        assertTrue(shownMessageCards().isEmpty())
    }

    @Test
    fun `the driver can still ask for the messages of a muted chat`() {
        muteAnna()
        arrive(anna("Running late"))

        assertTrue(service.readAloud(listed().single().ref))
        tick()

        assertEquals(1, timesSpoken("Running late"))
    }

    @Test
    fun `a removal on the phone of a muted chat gives no event line`() {
        muteAnna()
        arrive(anna("Running late"))

        removeOnPhone("th1", PhoneRemovedReason.READ)

        assertTrue(messageEvents().isEmpty())
    }

    @Test
    fun `the backlog at connect leaves muted chats out`() {
        muteAnna()

        connect(anna("Secret", tsMs = BASE_MS - 60_000L), jan("Hi", tsMs = BASE_MS - 30_000L))

        val summary = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, summary.kind)
        assertEquals(1, summary.count)
        assertEquals("Jan", summary.sender)
        assertEquals(listOf("Jan"), service.unread(wallNow).map { it.sender })
        assertTrue(messageEvents().none { "Anna" in it })
    }

    // --- Muting from the strip (M-6) ---

    @Test
    fun `muting from the strip dismisses the chat and stops its open question`() {
        arrive(anna("Running late"))
        finishSpeaking()
        assertTrue(stage.isListeningWindowOpen())

        muteOnStrip(specs.single(), MuteScope.CHAT, MuteDuration.TRIP)
        settle()

        assertEquals("dismissed", listed().single().state)
        assertTrue("t1" in hiddenRefs)
        assertTrue("the question window is closed", !stage.isListeningWindowOpen())
        answer(true)
        runToIdle()
        assertEquals(0, timesSpoken("Running late"))
        assertEquals("Anna", mutes.active.value.single().name)
    }

    @Test
    fun `muting one chat on its strip leaves the waiting chat to be offered`() {
        arrive(anna("Running late"))
        arrive(jan("Call me"))

        muteOnStrip(specs.single(), MuteScope.CHAT, MuteDuration.ONE_HOUR)
        settle()

        assertEquals("Jan", specs.last().sender)
        assertEquals(1, service.unreadOfAllChats(wallNow).size)
    }

    @Test
    fun `muting everyone holds the waiting chats and brings them back at the end`() {
        arrive(anna("Running late", tsMs = wallNow - 20 * 60_000L))
        arrive(jan("Call me", tsMs = wallNow - 10 * 60_000L))
        assertEquals(1, specs.size)

        muteOnStrip(specs.single(), MuteScope.EVERYONE, MuteDuration.ONE_HOUR)
        runToIdle()

        assertEquals("nobody else is announced during the mute", 1, specs.size)
        assertEquals(0, timesSpoken("Jan"))
        assertTrue(service.unread(wallNow).isEmpty())

        sleep(HOUR_MS)
        sessionReady()
        settle()

        assertEquals(listOf("Anna", "Jan"), specs.map { it.sender })
        assertEquals(1, specs.last().count)
        assertEquals("the dismissed chat stays dismissed", listOf("Jan"), service.unreadOfAllChats(wallNow).map { it.sender })
    }

    // --- Catch-up on (M-8) ---

    @Test
    fun `one chat with messages from the mute gets its normal strip and question`() {
        muteAnna()
        arrive(anna("Running late"))

        endAnHourMute()
        settle()

        val spec = specs.single()
        assertEquals(VisibleStripKind.MESSAGE, spec.kind)
        assertEquals("Anna", spec.sender)
        assertEquals(1, timesSpoken(OFFER_ANNA))
        assertEquals(1, service.unreadOfAllChats(wallNow).single().unreadCount)
    }

    @Test
    fun `several chats with messages from the mute get one summary`() {
        mutes.muteEveryone(MuteDuration.ONE_HOUR, null)
        arrive(anna("Running late"))
        arrive(jan("Call me"))
        arrive(jan("Please"))

        endAnHourMute()
        settle()

        val summary = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, summary.kind)
        assertEquals(3, summary.count)
        assertEquals("Anna, Jan", summary.sender)
        assertNull("no mute control on the summary", summary.onMute)
    }

    @Test
    fun `removing a mute by hand delivers what it held`() {
        muteAnna(MuteDuration.ALWAYS)
        arrive(anna("Running late"))

        mutes.unmute(mutes.active.value.single().id)
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `the end of the trip delivers what a trip mute held`() {
        muteAnna(MuteDuration.TRIP)
        arrive(anna("Running late"))

        mutes.endTripMutes()
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `a message the inbox already dropped by keep time is still delivered`() {
        settings.setMessagesKeepMin(15)
        muteAnna()
        arrive(anna("Running late"))
        sleep(30 * 60_000L)
        assertTrue("dropped by its keep time", listed().isEmpty())

        sleep(30 * 60_000L)
        settle()

        assertEquals("Anna", specs.single().sender)
        assertEquals("Running late", listed().single().messages.single().text)
        assertEquals(listOf("Anna"), service.unread(wallNow).map { it.sender })
    }

    @Test
    fun `a message heard on request during the mute is not announced again`() {
        muteAnna()
        arrive(anna("Running late"))
        service.readAloud(listed().single().ref)
        tick()
        runToIdle()

        endAnHourMute()
        settle()

        assertTrue("strips: $specs", specs.isEmpty())
        assertEquals(1, timesSpoken("Running late"))
    }

    /** Anna is muted, writes, and the driver has the message read out. */
    private fun hearWhileMuted() {
        muteAnna()
        arrive(anna("Running late"))
        service.readAloud(listed().single().ref)
        tick()
        runToIdle()
        assertEquals(1, timesSpoken("Running late"))
    }

    private fun assertNotRepeatedAfterReconnect() {
        connect(*phoneShows.toTypedArray())
        sessionReady()
        endAnHourMute()
        sessionReady()
        settle()

        assertTrue(announced(), specs.isEmpty())
        assertEquals(1, timesSpoken("Running late"))
    }

    @Test
    fun `a message heard during a mute is not repeated after the car was off and on`() {
        hearWhileMuted()

        carOff = true
        settings.setLastOffPhoneMs(wallNow)
        contentGate.clearAll()
        sleep(5 * 60_000L)
        carOff = false

        assertNotRepeatedAfterReconnect()
    }

    @Test
    fun `a message heard during a mute is not repeated after the link was down`() {
        hearWhileMuted()

        phoneAnswers = false
        sleep(11 * 60_000L)
        contentGate.clearAll()
        phoneAnswers = true

        assertNotRepeatedAfterReconnect()
    }

    @Test
    fun `a chat dismissed during the mute is not announced at its end`() {
        muteAnna()
        arrive(anna("Running late"))
        assertTrue(service.dismiss(listed().single().ref))

        endAnHourMute()
        settle()

        assertTrue(specs.isEmpty())
    }

    @Test
    fun `a message announced before the mute is not announced again`() {
        arrive(anna("Running late"))
        assertEquals(1, specs.size)
        muteAnna()

        endAnHourMute()
        settle()

        assertEquals(1, specs.size)
    }

    @Test
    fun `a message that is gone from the phone is not announced at the end`() {
        muteAnna()
        arrive(anna("Running late"))
        phoneShows.clear()

        endAnHourMute()
        settle()

        assertEquals("asked back to the start of the mute", 61, activeRequests.single())
        assertTrue(specs.isEmpty())
    }

    @Test
    fun `the connect backlog and the catch-up announce a message once`() {
        muteAnna()
        arrive(anna("Running late"))
        phoneAnswers = false
        endAnHourMute()

        phoneAnswers = true
        connect(*phoneShows.toTypedArray())
        sessionReady()
        settle()
        sleep(60_000L)

        assertEquals("strips: $specs", 1, specs.size)
        assertEquals(1, specs.single().count)
    }

    @Test
    fun `the catch-up works with the connect backlog switched off`() {
        settings.setMessagesBacklogMin(0)
        muteAnna()
        arrive(anna("Running late"))

        endAnHourMute()
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `a mute that ran out while the app was down is delivered after the restart`() {
        muteAnna()
        arrive(anna("Running late"))
        phoneAnswers = false

        restart()
        endAnHourMute()
        phoneAnswers = true
        sessionReady()
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `messages from before the last ignition off are delivered when their trip mute ends`() {
        muteAnna(MuteDuration.TRIP)
        arrive(anna("Running late"))
        sleep(60_000L)
        settings.setLastOffPhoneMs(wallNow)
        service.clearLinkContent()

        restart()
        sessionReady()
        settle()

        assertEquals("Anna", specs.single().sender)
        assertEquals(1, specs.single().count)
    }

    // --- Still muted (M-10) ---

    @Test
    fun `a chat covered by another mute stays silent until that one ends too`() {
        muteAnna(MuteDuration.ONE_HOUR)
        mutes.muteEveryone(MuteDuration.FOUR_HOURS, null)
        arrive(anna("Running late"))

        sleep(HOUR_MS)
        settle()
        assertNothingPresented()

        sleep(3 * HOUR_MS)
        settle()

        assertEquals("Anna", specs.single().sender)
    }

    @Test
    fun `a message from before a later mute is delivered when that later mute ends`() {
        muteAnna(MuteDuration.ONE_HOUR)
        arrive(anna("Running late"))
        sleep(30 * 60_000L)
        mutes.muteEveryone(MuteDuration.FOUR_HOURS, null)

        sleep(30 * 60_000L)
        settle()
        assertTrue("still covered by the mute for everyone", specs.isEmpty())
        sleep(4 * HOUR_MS)
        settle()

        assertEquals("never heard, still on the phone", listOf("Anna"), specs.map { it.sender })
    }

    // --- Catch-up off (M-8) ---

    @Test
    fun `with catch-up off the messages of the mute are seen and never announced`() {
        settings.setMessagesMuteCatchUp(false)
        settings.setMessagesKeepMin(120)
        muteAnna()
        val held = anna("Running late")
        arrive(held)

        endAnHourMute()
        sessionReady()
        settle()
        post(held)
        connect(held)
        settle()

        assertNothingPresented()
        assertTrue(activeRequests.isEmpty())
        assertEquals("Running late", listed().single().messages.single().text)
    }

    @Test
    fun `with catch-up off a cleared inbox does not announce the muted messages again`() {
        settings.setMessagesMuteCatchUp(false)
        muteAnna()
        val held = anna("Running late")
        arrive(held)
        endAnHourMute()
        service.clearLinkContent()

        restart()
        post(held)
        connect(held)
        settle()

        assertNothingPresented()
    }

    @Test
    fun `with catch-up off only a new message is announced, without the muted ones`() {
        settings.setMessagesMuteCatchUp(false)
        muteAnna()
        arrive(anna("Muted one"))
        endAnHourMute()

        arrive(anna("Fresh one"))

        assertEquals(1, specs.single().count)
        assertEquals(1, service.unread(wallNow).single().unreadCount)
    }

    @Test
    fun `with catch-up off the waiting chats of a mute for everyone are never announced`() {
        settings.setMessagesMuteCatchUp(false)
        arrive(anna("Running late", tsMs = wallNow - 20 * 60_000L))
        val waiting = jan("Call me", tsMs = wallNow - 10 * 60_000L)
        arrive(waiting)
        muteOnStrip(specs.single(), MuteScope.EVERYONE, MuteDuration.ONE_HOUR)

        endAnHourMute()
        post(waiting)
        settle()

        assertEquals(listOf("Anna"), specs.map { it.sender })
        assertTrue(service.unread(wallNow).isEmpty())
    }
}
