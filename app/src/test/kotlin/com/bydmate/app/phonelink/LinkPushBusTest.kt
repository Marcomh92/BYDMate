package com.bydmate.app.phonelink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Push fan-out (plan section 4.3.2) through [LinkPushBus] on virtual time.
 *
 * Logic verified: posted/removed/active/calendar/calls streams deliver published values in
 * order, a burst larger than the subscriber buffer is not dropped (the round-1 loss bug),
 * values published with no subscriber are discarded without blocking the publisher, and
 * the same thread arriving via messages.active carries the thread_id the messages.posted
 * delivery carried (single use is the MessagesService dedup rule, P11).
 * Bugs documented: none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkPushBusTest {

    private fun thread(id: String = "t-7f3a") = PhoneMessageThread(
        threadId = id,
        app = "com.whatsapp",
        appLabel = "WhatsApp",
        group = false,
        title = "Invented",
        messages = listOf(PhoneMessage(tsMs = 1L, from = "Invented", text = "invented text")),
        canReply = true,
        canMarkRead = true,
    )

    @Test
    fun `posted removed and active streams deliver in order`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        val posted = mutableListOf<PhoneMessageThread>()
        val removed = mutableListOf<PhoneMessagesRemoved>()
        val active = mutableListOf<List<PhoneMessageThread>>()
        val jobs = listOf(
            launch { bus.messagesPosted.collect { posted += it } },
            launch { bus.messagesRemoved.collect { removed += it } },
            launch { bus.messagesActive.collect { active += it } },
        )
        advanceUntilIdle()
        bus.publishMessagesPosted(thread("t-1"))
        bus.publishMessagesPosted(thread("t-2"))
        bus.publishMessagesRemoved(PhoneMessagesRemoved("t-1", PhoneRemovedReason.READ))
        bus.publishMessagesActive(listOf(thread("t-1"), thread("t-3")))
        // runCurrent (not advanceUntilIdle) also runs the bus forwarder on backgroundScope.
        runCurrent()
        assertEquals(listOf("t-1", "t-2"), posted.map { it.threadId })
        assertEquals(listOf(PhoneMessagesRemoved("t-1", PhoneRemovedReason.READ)), removed)
        assertEquals(listOf("t-1", "t-3"), active.single().map { it.threadId })
        jobs.forEach { it.cancel() }
    }

    @Test
    fun `a burst beyond the subscriber buffer is delivered without dropping`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        val received = mutableListOf<String>()
        val job = launch { bus.messagesPosted.collect { received += it.threadId } }
        advanceUntilIdle()
        // 200 posts with the subscriber not yet scheduled: none may be lost.
        repeat(200) { index -> bus.publishMessagesPosted(thread("t-$index")) }
        runCurrent()
        assertEquals(200, received.size)
        assertEquals((0 until 200).map { "t-$it" }, received)
        job.cancel()
    }

    @Test
    fun `publishing with no subscriber discards without blocking`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        bus.publishMessagesPosted(thread())
        bus.publishCalendarChanged()
        bus.publishCallState(PhoneCallStateEvent(PhoneCallState.RINGING, tsMs = 1L))
        bus.publishCallMissed(PhoneMissedCall(tsMs = 2L))
        advanceUntilIdle()
        // A later subscriber sees nothing replayed (replay = 0 by design).
        val seen = mutableListOf<PhoneMessageThread>()
        val job = launch { bus.messagesPosted.collect { seen += it } }
        advanceUntilIdle()
        assertTrue(seen.isEmpty())
        job.cancel()
    }

    @Test
    fun `calendar and call streams fan out`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        var calendarChanges = 0
        val states = mutableListOf<PhoneCallStateEvent>()
        val missed = mutableListOf<PhoneMissedCall>()
        val jobs = listOf(
            launch { bus.calendarChanged.collect { calendarChanges++ } },
            launch { bus.callState.collect { states += it } },
            launch { bus.callMissed.collect { missed += it } },
        )
        advanceUntilIdle()
        bus.publishCalendarChanged()
        bus.publishCalendarChanged()
        bus.publishCallState(PhoneCallStateEvent(PhoneCallState.RINGING, tsMs = 5L, number = "+31000000000"))
        bus.publishCallMissed(PhoneMissedCall(tsMs = 9L))
        runCurrent()
        assertEquals(2, calendarChanges)
        assertEquals(PhoneCallState.RINGING, states.single().state)
        assertEquals(9L, missed.single().tsMs)
        jobs.forEach { it.cancel() }
    }

    @Test
    fun `posted and active deliveries of one thread share its thread_id`() = runTest {
        val bus = LinkPushBus(backgroundScope)
        val postedIds = mutableListOf<String>()
        val activeIds = mutableListOf<String>()
        val jobs = listOf(
            launch { bus.messagesPosted.collect { postedIds += it.threadId } },
            launch { bus.messagesActive.collect { threads -> activeIds += threads.map { it.threadId } } },
        )
        advanceUntilIdle()
        bus.publishMessagesPosted(thread("t-7f3a"))
        bus.publishMessagesActive(listOf(thread("t-7f3a")))
        runCurrent()
        assertEquals(listOf("t-7f3a"), postedIds)
        assertEquals(listOf("t-7f3a"), activeIds)
        jobs.forEach { it.cancel() }
    }
}
