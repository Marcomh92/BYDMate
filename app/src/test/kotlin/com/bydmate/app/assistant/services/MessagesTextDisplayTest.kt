package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.phonelink.PhoneMediaResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When message text is on screen (rules T-1 to T-4 of the message text display and muting plan):
 * what the inbox and exchange put on the strip and on the read-out card.
 */
class MessagesTextDisplayTest : MessagesServiceHarness() {

    private fun show(mode: MessageTextDisplay) = settings.setMessagesTextDisplay(mode)

    private fun stripText(): String? = specs.last().messageText?.value

    private fun photo(caption: String, tsMs: Long = BASE_MS - 60_000L) =
        msg(caption, tsMs = tsMs, media = PhoneMedia("p1", PhoneMediaKind.IMAGE))

    private fun picture() = PhoneMediaResult.Content(byteArrayOf(1, 2, 3), "image/jpeg", PhoneMediaKind.IMAGE)

    private fun readAll() {
        assertTrue(service.readAloud(listed().single().ref))
        tick()
        speech.lastHandle().fireStart()
    }

    // --- Strip (T-2) ---

    @Test
    fun `text on arrival puts the message under the offer and not in the visible strip entry`() {
        show(MessageTextDisplay.ON_ARRIVAL)

        post(thread(messages = listOf(msg("The shop closes at six"))))

        assertEquals("The shop closes at six", stripText())
        val entry = specs.single().visibleEntry().toString()
        assertFalse(entry, "shop" in entry)
        assertFalse("the spec's text form hides it", "shop" in specs.single().toString())
    }

    @Test
    fun `the offer strip shows the three newest messages with the newest last`() {
        show(MessageTextDisplay.ON_ARRIVAL)
        val messages = (1..6).map { msg("line $it", tsMs = BASE_MS - 60_000L + it) }

        post(thread(messages = messages.reversed()))

        assertEquals("line 4\nline 5\nline 6", stripText())
    }

    @Test
    fun `each message takes one line of the strip text`() {
        show(MessageTextDisplay.ON_ARRIVAL)

        post(
            thread(
                messages = listOf(
                    msg("milk\nbread\neggs\nsoap", tsMs = BASE_MS - 60_000L),
                    msg("see you", tsMs = BASE_MS - 30_000L),
                ),
            ),
        )

        val lines = checkNotNull(stripText()).split("\n")
        assertEquals(lines.toString(), 2, lines.size)
        assertEquals("see you", lines.last())
    }

    @Test
    fun `a group strip names the author of each line`() {
        show(MessageTextDisplay.ON_ARRIVAL)

        post(
            thread(
                group = true,
                title = "Family",
                sender = null,
                messages = listOf(
                    msg("Dinner at six", from = "Piet", tsMs = BASE_MS - 60_000L),
                    msg("I am in", from = "Kim", tsMs = BASE_MS - 30_000L),
                ),
            ),
        )

        assertEquals("Piet: Dinner at six\nKim: I am in", stripText())
    }

    @Test
    fun `a photo without a caption and a voice message add no line`() {
        show(MessageTextDisplay.ON_ARRIVAL)

        post(thread(messages = listOf(photo("\uD83D\uDCF7 Photo"), voiceMsg(tsMs = BASE_MS - 50_000L))))

        assertNull(specs.single().messageText)
    }

    @Test
    fun `a captioned photo shows its caption`() {
        show(MessageTextDisplay.ON_ARRIVAL)

        post(thread(messages = listOf(photo("Look at this view"))))

        assertEquals("Look at this view", stripText())
    }

    @Test
    fun `a new message of the offered chat updates the strip text`() {
        show(MessageTextDisplay.ON_ARRIVAL)
        post(thread(messages = listOf(msg("first", tsMs = BASE_MS - 60_000L))))

        post(thread(messages = listOf(msg("second", tsMs = BASE_MS - 30_000L))))

        assertEquals("first\nsecond", stripText())
    }

    @Test
    fun `with automatic reading the strip stays without text`() {
        show(MessageTextDisplay.ON_ARRIVAL)
        settings.setMessagesAutoRead(true)

        post(thread(messages = listOf(msg("The shop closes at six"))))
        speech.lastHandle().fireStart()

        assertNull(specs.single().messageText)
        assertEquals(listOf("The shop closes at six"), shownMessageCards().single().content.lines.map { it.text })
    }

    @Test
    fun `when read and never give a strip without text`() {
        for ((index, mode) in listOf(MessageTextDisplay.WHEN_READ, MessageTextDisplay.NEVER).withIndex()) {
            show(mode)
            specs.clear()

            post(thread(threadId = "th$index", sender = "S$index", messages = listOf(msg("hidden $index"))))
            runToIdle()

            assertTrue("$mode showed a strip", specs.isNotEmpty())
            assertTrue("$mode: $specs", specs.all { it.messageText == null })
        }
    }

    @Test
    fun `the default is when read`() {
        post(thread(messages = listOf(msg("The shop closes at six"))))

        assertEquals(MessageTextDisplay.WHEN_READ, settings.messagesTextDisplay())
        assertNull(specs.single().messageText)
        readAll()
        assertEquals(listOf("The shop closes at six"), shownMessageCards().single().content.lines.map { it.text })
    }

    // --- Card (T-3) ---

    @Test
    fun `never gives a card with sender app and time but no text and no picture`() {
        show(MessageTextDisplay.NEVER)
        mediaAnswer = { picture() }
        post(thread(messages = listOf(photo("Look at this view"))))

        readAll()

        val card = shownMessageCards().single().content
        assertEquals("Anna", card.sender)
        assertEquals("WhatsApp", card.app)
        assertEquals(BASE_MS - 60_000L, card.sentAtMs)
        assertTrue(card.lines.isEmpty())
        assertNull(card.image)
        assertTrue("the picture is not even fetched", mediaCalls.isEmpty())
        assertTrue("still read aloud", "Look at this view" in spokenText())
    }

    @Test
    fun `never adds no text or picture for messages that join a card on screen`() {
        show(MessageTextDisplay.NEVER)
        mediaAnswer = { picture() }
        post(thread(messages = listOf(msg("first", tsMs = BASE_MS - 60_000L))))
        readAll()

        post(thread(messages = listOf(photo("second words", tsMs = BASE_MS - 30_000L))))
        runToIdle()

        val contents = (shownMessageCards() + cardUpdates).map { it.content }
        assertTrue("a card was shown", contents.isNotEmpty())
        assertTrue(contents.all { it.lines.isEmpty() && it.image == null })
        assertTrue(mediaCalls.isEmpty())
    }
}
