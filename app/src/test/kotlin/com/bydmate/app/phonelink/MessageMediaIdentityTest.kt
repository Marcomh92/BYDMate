package com.bydmate.app.phonelink

import com.bydmate.app.assistant.services.MessagesServiceHarness
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.Assert.assertEquals
import org.junit.Test

/** LP.9: `media` is not part of a message's identity (thread, `ts_ms`, text). */
class MessageMediaIdentityTest : MessagesServiceHarness() {

    @Test
    fun `the same message seen again with media is not a new message`() {
        val plain = msg("Photo")
        post(thread(messages = listOf(plain)))
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }

        post(thread(messages = listOf(plain.copy(media = PhoneMedia("m1", PhoneMediaKind.IMAGE)))))
        post(thread(messages = listOf(msg("Next", tsMs = plain.tsMs + 1))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 2 }

        assertEquals(2, service.unread(wallNow).single().unreadCount)
    }
}
