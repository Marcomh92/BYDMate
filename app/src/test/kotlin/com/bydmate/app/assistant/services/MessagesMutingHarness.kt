package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.phonelink.PhoneMessageThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The chats and steps the muting tests share. */
abstract class MessagesMutingHarness : MessagesServiceHarness() {

    protected fun anna(text: String, tsMs: Long = wallNow, threadId: String = "th1"): PhoneMessageThread =
        thread(threadId = threadId, messages = listOf(msg(text, tsMs = tsMs)))

    protected fun jan(text: String, tsMs: Long = wallNow): PhoneMessageThread =
        thread(threadId = "th2", sender = "Jan", messages = listOf(msg(text, from = "Jan", tsMs = tsMs)))

    protected fun family(text: String, tsMs: Long = wallNow): PhoneMessageThread = thread(
        threadId = "g1",
        sender = null,
        group = true,
        title = "Family",
        messages = listOf(msg(text, from = "Piet", tsMs = tsMs)),
    )

    protected fun muteAnna(duration: MuteDuration = MuteDuration.ONE_HOUR) {
        mutes.muteContact("Anna", emptyList(), duration)
        tick()
    }

    protected fun endAnHourMute() = sleep(HOUR_MS)

    protected fun messageStrips() = specs.filter { it.kind == VisibleStripKind.MESSAGE }

    protected fun assertNothingPresented() {
        assertTrue("strips: $specs", specs.isEmpty())
        assertEquals("", spokenText())
        assertTrue("events: ${messageEvents()}", messageEvents().isEmpty())
        assertTrue(service.unread(wallNow).isEmpty())
        assertTrue(service.unreadOfAllChats(wallNow).isEmpty())
    }

    protected fun announced(): String = specs.joinToString { it.sender }
}
