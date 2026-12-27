package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteKind
import com.bydmate.app.assistant.signals.IgnitionEdge
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.signals.IgnitionTransition
import com.bydmate.app.assistant.testkit.FakeIgnitionSource
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.di.AssistantV3MessagesModule
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mute store (rules M-2 to M-5, M-7 to M-9 and M-11 of the message text display and muting
 * plan): durations, persistence over one preferences instance, matching, expiry and what reaches
 * logs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageMutesTest {

    private var now = T0
    private val prefs = FakeSharedPreferences()
    private val settings = AssistantSettings(prefs)
    private val phoneTime = FakePhoneTimeSource({ now }, { ZoneId.of("UTC") })

    private fun mutes() = MessageMutes(settings, phoneTime)

    private fun contact(
        name: String = "Anna",
        threadId: String? = "th1",
        vararg numbers: String,
    ) = ChatIdentity(threadId, false, name, numbers.map { MuteNumber(it, null) })

    private fun group(threadId: String, title: String = "Family") = ChatIdentity(threadId, true, title, emptyList())

    // --- Durations and expiry (M-2, M-4) ---

    @Test
    fun `a timed mute lasts exactly its duration`() {
        val lengths = mapOf(
            MuteDuration.ONE_HOUR to HOUR,
            MuteDuration.FOUR_HOURS to 4 * HOUR,
            MuteDuration.TWELVE_HOURS to 12 * HOUR,
        )
        for ((duration, length) in lengths) {
            now = T0
            prefs.edit().clear().apply()
            val store = mutes()
            store.muteChat(contact(), duration)

            assertEquals("$duration end", T0 + length, store.active.value.single().untilMs)
            now = T0 + length - 1
            assertTrue("$duration one ms before its end", store.isMuted(contact()))
            now = T0 + length
            assertFalse("$duration at its end", store.isMuted(contact()))
            store.refresh()
            assertTrue("$duration leaves the list", store.active.value.isEmpty())
        }
    }

    @Test
    fun `trip and permanent mutes have no end time`() {
        val store = mutes()
        store.muteChat(contact("Anna", "th1"), MuteDuration.TRIP)
        store.muteChat(contact("Jan", "th2"), MuteDuration.ALWAYS)

        now += 40 * 24 * HOUR
        store.refresh()

        assertEquals(listOf(null, null), store.active.value.map { it.untilMs })
        assertTrue(store.isMuted(contact("Anna", "th1")))
        assertTrue(store.isMuted(contact("Jan", "th2")))
    }

    @Test
    fun `there is no permanent mute for everyone`() {
        val store = mutes()

        val error = runCatching { store.muteEveryone(MuteDuration.ALWAYS, null) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertFalse(store.isMuted(contact()))
        assertFalse(MuteDuration.ALWAYS in MuteDuration.FOR_EVERYONE)
    }

    @Test
    fun `the clock ends a timed mute without anyone asking`() = runTest {
        val start = T0
        val store = MessageMutes(
            settings,
            FakePhoneTimeSource({ start + testScheduler.currentTime }, { ZoneId.of("UTC") }),
            backgroundScope,
        )
        store.muteChat(contact(), MuteDuration.ONE_HOUR)

        advanceTimeBy(HOUR - 1)
        runCurrent()
        assertEquals(1, store.active.value.size)
        advanceTimeBy(1)
        runCurrent()

        assertTrue(store.active.value.isEmpty())
        assertNotNull(store.dueDelivery())
    }

    @Test
    fun `a mute whose end passed during deep sleep ends within a minute of waking`() = runTest {
        var slept = 0L
        val store = MessageMutes(
            settings,
            FakePhoneTimeSource({ T0 + slept + testScheduler.currentTime }, { ZoneId.of("UTC") }),
            backgroundScope,
        )
        store.muteChat(contact(), MuteDuration.TWELVE_HOURS)

        slept = 13 * HOUR
        advanceTimeBy(60_000L)
        runCurrent()

        assertTrue(store.active.value.isEmpty())
    }

    // --- Restart and trip end (M-3, M-4) ---

    @Test
    fun `timed and permanent mutes survive a restart and a trip mute becomes an ended mute`() {
        mutes().apply {
            muteChat(contact("Anna", "th1"), MuteDuration.FOUR_HOURS)
            muteChat(contact("Jan", "th2"), MuteDuration.ALWAYS)
            muteChat(contact("Piet", "th3"), MuteDuration.TRIP)
        }
        now += HOUR

        val restarted = mutes()

        assertEquals(listOf("Anna", "Jan"), restarted.active.value.map { it.name })
        assertEquals(T0 + 4 * HOUR, restarted.active.value.first().untilMs)
        assertFalse(restarted.isMuted(contact("Piet", "th3")))
        val due = checkNotNull(restarted.dueDelivery()) { "the trip mute owes its delivery" }
        assertEquals(T0, due.sinceMs)
        assertTrue(restarted.isOwed(contact("Piet", "th3"), T0 + 1, due.muteIds))
        assertFalse("after the restart", restarted.isOwed(contact("Piet", "th3"), now + 1, due.muteIds))
        assertNotNull("still due after a second restart", mutes().dueDelivery())
    }

    @Test
    fun `a timed mute that ran out while the app was down is due after the restart`() {
        mutes().muteChat(contact(), MuteDuration.ONE_HOUR)
        now += 3 * HOUR

        val restarted = mutes()

        assertTrue(restarted.active.value.isEmpty())
        assertFalse(restarted.isMuted(contact()))
        assertTrue(restarted.isOwed(contact(), T0 + HOUR))
        assertFalse("after its end", restarted.isOwed(contact(), T0 + HOUR + 1))
    }

    @Test
    fun `the end of the trip ends trip mutes only`() {
        val store = mutes()
        store.muteChat(contact("Anna", "th1"), MuteDuration.TRIP)
        store.muteChat(contact("Jan", "th2"), MuteDuration.ONE_HOUR)
        store.muteChat(contact("Piet", "th3"), MuteDuration.ALWAYS)

        store.endTripMutes()

        assertEquals(listOf("Jan", "Piet"), store.active.value.map { it.name })
        assertFalse(store.isMuted(contact("Anna", "th1")))
        assertNotNull(store.dueDelivery())
    }

    @Test
    fun `an ordinary car off ends the trip mutes of the app's store`() = runTest {
        // The real ignition source: it publishes no OFF edge for an ordinary off.
        val ignition = FakeIgnitionSource().source
        val store = AssistantV3MessagesModule.provideMessageMutes(
            settings,
            phoneTime,
            backgroundScope,
            Provider { ignition },
        )
        ignition.onTick(fakeDiPars(powerState = 2), 0L, T0)
        runCurrent()
        store.muteChat(contact(), MuteDuration.TRIP)
        store.muteChat(contact("Jan", "th2"), MuteDuration.ONE_HOUR)

        ignition.onTick(fakeDiPars(powerState = 0), 1_000L, T0 + 1_000L)
        runCurrent()
        assertTrue("still inside the off hold", store.isMuted(contact()))
        ignition.onTick(fakeDiPars(powerState = 0), 1_000L + IgnitionSource.OFF_HOLD_MS, T0 + 11_000L)
        runCurrent()

        assertFalse(store.isMuted(contact()))
        assertTrue(store.isMuted(contact("Jan", "th2")))
    }

    @Test
    fun `a slept-through car off ends the trip mutes of the app's store`() = runTest {
        val edges = MutableSharedFlow<IgnitionTransition>()
        val ignition = mockk<IgnitionSource> {
            every { this@mockk.edges } returns edges
            every { powered } returns MutableStateFlow(true)
        }
        val store = AssistantV3MessagesModule.provideMessageMutes(
            settings,
            phoneTime,
            backgroundScope,
            Provider { ignition },
        )
        runCurrent()
        store.muteChat(contact(), MuteDuration.TRIP)

        edges.emit(IgnitionTransition(IgnitionEdge.START, 1L))
        runCurrent()
        assertTrue(store.isMuted(contact()))
        edges.emit(IgnitionTransition(IgnitionEdge.OFF, 2L))
        runCurrent()

        assertFalse(store.isMuted(contact()))
    }

    @Test
    fun `an OFF edge that comes late ends the trip mute when the car went off`() {
        val store = mutes()
        store.muteChat(contact(), MuteDuration.TRIP)
        val offAt = T0 + HOUR
        settings.setLastOffPhoneMs(offAt)
        now = offAt + 2 * HOUR

        store.endTripMutes()

        assertTrue(store.isOwed(contact(), offAt))
        assertFalse("sent after the car went off", store.isOwed(contact(), offAt + 1))
    }

    @Test
    fun `a restart ends the trip mute when the car went off`() {
        mutes().muteChat(contact(), MuteDuration.TRIP)
        val offAt = T0 + HOUR
        settings.setLastOffPhoneMs(offAt)
        now = offAt + 8 * HOUR

        val restarted = mutes()

        assertTrue(restarted.isOwed(contact(), offAt))
        assertFalse("sent after the car went off", restarted.isOwed(contact(), offAt + 1))
    }

    @Test
    fun `an ignition off from before the trip mute does not end it in the past`() {
        settings.setLastOffPhoneMs(T0 - HOUR)
        val store = mutes()
        store.muteChat(contact(), MuteDuration.TRIP)
        now += HOUR

        store.endTripMutes()

        assertTrue(store.isOwed(contact(), now))
    }

    // --- Stored value (M-11) ---

    @Test
    fun `an unreadable stored list reads as no mutes and can be written again`() {
        for (raw in listOf("{", "not json", "{\"a\":1}", "[1]", "[{\"kind\":\"contact\",\"duration\":\"1h\"}]")) {
            settings.setMessagesMutes(raw)

            val store = mutes()

            assertTrue("$raw reads as empty", store.active.value.isEmpty())
            assertNull("$raw owes nothing", store.dueDelivery())
            store.muteChat(contact(), MuteDuration.ALWAYS)
            assertTrue("$raw is replaced", mutes().isMuted(contact()))
        }
    }

    @Test
    fun `an entry of an unknown kind or duration is skipped and the others stay`() {
        mutes().muteChat(contact(), MuteDuration.ALWAYS)
        val good = settings.messagesMutes().removeSurrounding("[", "]")
        val unknownKind = """{"id":"x","kind":"channel","duration":"1h","start":1}"""
        val unknownDuration = """{"id":"y","kind":"everyone","duration":"2w","start":1}"""
        settings.setMessagesMutes("[$unknownKind,$good,$unknownDuration]")

        val store = mutes()

        assertEquals(listOf("Anna"), store.active.value.map { it.name })
        assertFalse(store.isMuted(contact("Jan", "th2")))
    }

    @Test
    fun `no name or number shows in the text form of anything a log could take`() {
        val store = mutes()
        store.muteChat(contact("Anna Visser", "th1", "0612345678"), MuteDuration.ALWAYS)
        val chat = contact("Anna Visser", "th1", "0612345678")

        val texts = listOf(store.active.value.toString(), chat.toString(), chat.numbers.single().toString())

        for (text in texts) {
            assertFalse(text, "Anna" in text)
            assertFalse(text, "0612345678" in text)
        }
    }

    // --- Matching (M-5) ---

    @Test
    fun `the same thread matches also when the name changed`() {
        val store = mutes()
        store.muteChat(contact("Anna", "th1"), MuteDuration.ALWAYS)

        assertTrue(store.isMuted(contact("Anna V.", "th1")))
    }

    @Test
    fun `a national number matches the international one of the same phone`() {
        val store = mutes()
        store.muteContact("Anna", listOf("06 1234 5678"), MuteDuration.ALWAYS)

        assertTrue(store.isMuted(contact("Mum", "sms-7", "+31612345678")))
    }

    @Test
    fun `two people with one name and different numbers are not the same`() {
        val store = mutes()
        store.muteContact("Anna", listOf("+31612345678"), MuteDuration.ALWAYS)

        assertFalse(store.isMuted(contact("Anna", "th9", "+31687654321")))
    }

    @Test
    fun `two senders that have a word instead of a number are different contacts`() {
        val store = mutes()
        store.muteChat(contact("DHL", "sms-1", "DHL"), MuteDuration.ALWAYS)

        assertTrue(store.isMuted(contact("DHL", "sms-9", "DHL")))
        assertFalse(store.isMuted(contact("PostNL", "sms-2", "PostNL")))
    }

    @Test
    fun `without a number on one side the name matches ignoring case accents and spaces`() {
        val store = mutes()
        store.muteContact("Ren\u00e9e  de Vries", emptyList(), MuteDuration.ALWAYS)

        assertTrue(store.isMuted(contact(" renee DE   vries ", "th5", "+31612345678")))
        assertFalse(store.isMuted(contact("Renee", "th6")))
    }

    @Test
    fun `a muted contact with a number is found by name where the chat has no number`() {
        val store = mutes()
        store.muteContact("Anna", listOf("+31612345678"), MuteDuration.ALWAYS)

        assertTrue(store.isMuted(contact("anna", "whatsapp-1")))
    }

    @Test
    fun `an empty name matches nobody`() {
        val store = mutes()
        store.muteContact("  ", emptyList(), MuteDuration.ALWAYS)

        assertFalse(store.isMuted(contact("", "th1")))
    }

    @Test
    fun `a group matches by its thread only`() {
        val store = mutes()
        store.muteChat(group("g1", "Family"), MuteDuration.ALWAYS)

        assertTrue(store.isMuted(group("g1", "Family renamed")))
        assertFalse("another group of the same title", store.isMuted(group("g2", "Family")))
        assertFalse("a contact of the same name", store.isMuted(contact("Family", "th1")))
    }

    @Test
    fun `a muted contact does not mute a group`() {
        val store = mutes()
        store.muteChat(contact("Anna", "th1"), MuteDuration.ALWAYS)

        assertFalse(store.isMuted(group("g1", "Anna")))
    }

    @Test
    fun `muting everyone covers contacts and groups`() {
        val store = mutes()
        store.muteEveryone(MuteDuration.ONE_HOUR, null)

        assertTrue(store.isMuted(contact("Jan", "th2")))
        assertTrue(store.isMuted(group("g1")))
        assertEquals(MuteKind.EVERYONE, store.active.value.single().kind)
        assertEquals("", store.active.value.single().name)
    }

    // --- Replacing (M-7) ---

    @Test
    fun `muting a chat again replaces its mute`() {
        val store = mutes()
        store.muteChat(contact("Anna", "th1", "+31612345678"), MuteDuration.ALWAYS)
        now += HOUR

        store.muteContact("Anna", listOf("0612345678"), MuteDuration.ONE_HOUR)

        assertEquals(MuteDuration.ONE_HOUR, store.active.value.single().duration)
        now += HOUR
        assertFalse("the permanent mute is gone", store.isMuted(contact("Anna", "th1", "+31612345678")))
        assertTrue("the replaced window is still owed", store.isOwed(contact(), T0 + 1))
    }

    @Test
    fun `muting everyone again replaces that mute and leaves chat mutes`() {
        val store = mutes()
        store.muteChat(contact(), MuteDuration.ALWAYS)
        store.muteEveryone(MuteDuration.TWELVE_HOURS, null)
        store.muteEveryone(MuteDuration.ONE_HOUR, null)

        assertEquals(listOf(MuteKind.EVERYONE, MuteKind.CONTACT), store.active.value.map { it.kind })
        assertEquals(MuteDuration.ONE_HOUR, store.active.value.first().duration)
        now += HOUR
        assertTrue(store.isMuted(contact()))
        assertFalse(store.isMuted(contact("Jan", "th2")))
    }

    // --- Ended mutes (M-8, M-9) ---

    @Test
    fun `removing a mute by hand ends it now`() {
        val store = mutes()
        store.muteChat(contact(), MuteDuration.ALWAYS)
        now += HOUR

        store.unmute(store.active.value.single().id)

        assertTrue(store.active.value.isEmpty())
        assertEquals(T0, store.dueDelivery()?.sinceMs)
        assertTrue(store.isOwed(contact(), now))
        assertFalse(store.isOwed(contact(), now + 1))
    }

    @Test
    fun `with catch-up off an ended mute owes nothing and its window counts as seen`() {
        settings.setMessagesMuteCatchUp(false)
        val store = mutes()
        store.muteChat(contact(), MuteDuration.ONE_HOUR)
        now += HOUR
        store.refresh()

        assertNull(store.dueDelivery())
        assertTrue(store.isSettledSeen(contact(), T0))
        assertTrue(store.isSettledSeen(contact(), T0 + HOUR))
        assertFalse(store.isSettledSeen(contact(), T0 - 1))
        assertFalse(store.isSettledSeen(contact(), T0 + HOUR + 1))
        assertFalse(store.isSettledSeen(contact("Jan", "th2"), T0))
        assertTrue("also after a restart", mutes().isSettledSeen(contact(), T0 + 1))
    }

    @Test
    fun `a delivery not made within a day of the end is given up`() {
        val store = mutes()
        store.muteChat(contact(), MuteDuration.ONE_HOUR)
        now = T0 + HOUR + 24 * HOUR
        store.refresh()
        assertNotNull("24 hours after the end", store.dueDelivery())

        now += 1

        assertNull(store.dueDelivery())
        assertNull("also after a restart", mutes().dueDelivery())
    }

    @Test
    fun `a delivered mute is gone`() {
        val store = mutes()
        store.muteChat(contact(), MuteDuration.ONE_HOUR)
        now += HOUR
        val due = checkNotNull(store.dueDelivery())

        store.markDelivered(due.muteIds)

        assertNull(store.dueDelivery())
        assertNull(mutes().dueDelivery())
    }

    private companion object {
        const val T0 = 1_797_000_000_000L
        const val HOUR = 3_600_000L
    }
}
