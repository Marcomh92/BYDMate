package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.phonelink.PhoneMediaResult
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Voice messages and pictures in the read step (message queue plan 3.2 and 3.3). */
class MessagesMediaStepsTest : MessagesServiceHarness() {

    private val phrases = PhraseCatalog()
    private val en = VoiceLanguage.EN
    private val intro = phrases.voiceMessageSent(en, "Anna")

    private fun readVoiceMessage(canMarkRead: Boolean = false) {
        settings.setMessagesAutoRead(true)
        post(thread(canMarkRead = canMarkRead, messages = listOf(voiceMsg())))
    }

    private fun imageMsg(text: String) = msg(text, media = PhoneMedia("p1", PhoneMediaKind.IMAGE))

    private fun picture() = PhoneMediaResult.Content(byteArrayOf(9), "image/jpeg", PhoneMediaKind.IMAGE)

    private fun replies() = speech.allTexts().count { it == REPLY }

    private fun recordingsPlayed() = speech.handles.sumOf { it.recordings().size }

    private fun assertPlayedAndReplyAsked() {
        finishAndSettle()
        assertEquals("played", listed().single().state)
        assertEquals(1, replies())
    }

    // --- Recording ---

    @Test
    fun `a voice message is announced and played in one read-out and then counts as played`() {
        settings.setMessagesPlayMarksRead(true)
        mediaAnswer = { recording() }
        readVoiceMessage(canMarkRead = true)

        val heard = speech.lastHandle().heard()
        assertEquals("sentence first, then the recording: $heard", 2, heard.size)
        assertEquals(intro, heard.first())
        assertEquals(1, speech.lastHandle().recordings().size)
        assertEquals(listOf("a1"), mediaCalls.toList())
        assertTrue("not marked read while playing", markReadCalls.isEmpty())

        assertPlayedAndReplyAsked()
        assertEquals(listOf("th1"), markReadCalls.toList())
    }

    @Test
    fun `a pending recording is asked again after the delay the phone names`() {
        mediaAnswer = { if (mediaCalls.size < 3) PhoneMediaResult.Pending(4_000L) else recording() }
        readVoiceMessage()
        assertEquals(1, mediaCalls.size)
        advance(3_500L)
        assertEquals("not before the delay", 1, mediaCalls.size)

        advance(8_000L)
        // The read-out follows the wait cue that filled the download.
        finishAndSettle()

        assertEquals(3, mediaCalls.size)
        assertEquals(1, recordingsPlayed())
    }

    @Test
    fun `a recording still pending after twenty seconds is reported as not downloaded`() {
        mediaAnswer = { PhoneMediaResult.Pending(null) }
        readVoiceMessage()
        advance(19_000L)
        assertEquals("still retrying", 0, timesSpoken(phrases.recordingNotDownloaded(en)))

        advance(4_000L)
        finishAndSettle()

        assertEquals(1, timesSpoken(phrases.recordingNotDownloaded(en)))
        val asked = mediaCalls.size
        assertPlayedAndReplyAsked()
        assertEquals("no requests after it gave up", asked, mediaCalls.size)
    }

    @Test
    fun `a download that never ends is given up after its limit and the wait is filled`() {
        mediaAnswer = { CompletableDeferred<PhoneMediaResult>().await() }
        readVoiceMessage()

        advance(10_000L)
        assertTrue("not silent while waiting: ${spokenText()}", phrases.waitCue(en) in spokenText())
        finishSpeaking()
        advance(55_000L)

        assertEquals(1, timesSpoken(phrases.recordingNotFetched(en)))
        assertEquals("only media_pending is 'not downloaded'", 0, timesSpoken(phrases.recordingNotDownloaded(en)))
        finishAndSettle()
        assertStaysUnread()
    }

    @Test
    fun `each reason why a recording cannot be had is said in one sentence before the reply question`() {
        val cases = listOf(
            PhoneMediaResult.NotFound to phrases.recordingNotFound(en),
            PhoneMediaResult.VoiceNotesPermissionMissing to phrases.recordingNoAccess(en),
            PhoneMediaResult.Unsupported to phrases.recordingUnsupported(en),
            PhoneMediaResult.Unreadable to phrases.recordingUnplayable(en),
        )
        settings.setMessagesAutoRead(true)
        cases.forEachIndexed { index, (result, phrase) ->
            mediaAnswer = { result }
            val before = timesSpoken(phrase)
            val repliesBefore = replies()
            post(
                thread(
                    threadId = "th$index",
                    sender = "Sender$index",
                    messages = listOf(voiceMsg(mediaId = "a$index")),
                ),
            )
            settle()

            assertEquals("$result", before + 1, timesSpoken(phrase))
            finishAndSettle()
            assertEquals("$result: reply question follows", repliesBefore + 1, replies())
            assertEquals("$result counts as played", 0, chat("Sender$index").unreadCount)
            runToIdle()
        }
    }

    @Test
    fun `a link problem is reported as not fetched and the message stays unread`() {
        settings.setMessagesPlayMarksRead(true)
        mediaAnswer = { PhoneMediaResult.LinkProblem(LinkFailure(LinkStatus.FAILED)) }
        readVoiceMessage(canMarkRead = true)
        settle()

        assertEquals(1, timesSpoken(phrases.recordingNotFetched(en)))
        assertEquals(0, timesSpoken(phrases.recordingNotDownloaded(en)))
        finishAndSettle()
        assertStaysUnread()
    }

    private fun assertStaysUnread() {
        assertEquals("unread in the car", 1, listed().single().unreadCount)
        assertTrue("unread on the phone: $markReadCalls", markReadCalls.isEmpty())
    }

    @Test
    fun `a recording that cannot be played is said so and counts as played`() {
        speech.playsRecordings = false
        mediaAnswer = { recording() }
        readVoiceMessage()

        finishSpeaking() // the sentence; the recording fails
        assertEquals(1, timesSpoken(phrases.recordingUnplayable(en)))
        finishAndSettle()

        assertEquals("played", listed().single().state)
        assertEquals(1, replies())
    }

    @Test
    fun `a failing media request still ends the step and crashes nothing`() {
        settings.setMessagesPlayMarksRead(true)
        mediaAnswer = { error("link layer failure") }
        readVoiceMessage(canMarkRead = true)
        settle()

        assertTrue("unhandled: $crashes", crashes.isEmpty())
        assertEquals("the driver hears why", 1, timesSpoken(phrases.recordingNotFetched(en)))
        finishAndSettle()
        assertStaysUnread()
    }

    @Test
    fun `clearing while the recording downloads cancels it and nothing is heard later`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { download.await() }
        readVoiceMessage()
        assertTrue(messageCardShown() || speech.allTexts().isEmpty())

        service.clearLinkContent()
        download.complete(recording())
        advance(10_000L)

        assertTrue("nothing is heard after clearing: ${spokenText()}", speech.allTexts().isEmpty())
        assertEquals(0, recordingsPlayed())
        assertFalse(messageCardShown())
        assertTrue(pendingIds().isEmpty())
    }

    @Test
    fun `the driver speaking during the download aborts it and leaves the message unread`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { if (mediaCalls.size == 1) download.await() else recording() }
        // The answer port is connected with the first floor.
        readVoiceMessage()

        sessionOpen = true
        assertFalse(answer(null))
        download.complete(recording())
        advance(5_000L)

        assertEquals(0, recordingsPlayed())
        assertEquals("not played", listed().single().state)
        sessionOpen = false
        settle()
        assertTrue("offered once more: ${spokenText()}", OFFER_ANNA in spokenText())
        assertEquals("never played by itself", 0, recordingsPlayed())
    }

    @Test
    fun `a call during the download aborts it and offers the message after the call`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { download.await() }
        readVoiceMessage()

        callActive = true
        advance(1_000L)
        download.complete(recording())
        advance(5_000L)
        assertEquals("nothing is played into the call", 0, recordingsPlayed())

        callActive = false
        settle()
        assertTrue(spokenText(), OFFER_ANNA in spokenText())
        assertEquals("not played", listed().single().state)
    }

    // Q-2: nothing of the queue starts while the assistant is busy, unrelated speech included.
    @Test
    fun `a recording that arrives while a reminder is spoken does not cut it off`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { download.await() }
        readVoiceMessage()
        initiatives.submit(Initiative(id = "r1", kind = InitiativeKind.REMINDER, text = "Buy milk"))
        advance(1_000L)
        assertTrue("the reminder is being spoken: ${spokenText()}", "Buy milk" in spokenText())
        val reminder = speech.lastHandle()

        download.complete(recording())
        tick()

        assertFalse("the reminder was cut off by the voice message", reminder.superseded)
    }

    // --- Pictures ---

    @Test
    fun `a picture never delays the read-out and fills the card when it arrives`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { download.await() }
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(imageMsg("Look at the view"))))

        assertEquals("read while the picture is coming", 1, timesSpoken("Look at the view"))
        speech.lastHandle().fireStart()
        assertEquals(MessageImage.Loading, shownMessageCards().single().content.image)

        download.complete(picture())

        assertTrue(cardUpdates.last().content.image is MessageImage.Picture)
    }

    @Test
    fun `a picture that cannot be loaded takes the placeholder off the card`() {
        mediaAnswer = { PhoneMediaResult.NotFound }
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(imageMsg("Look at the view"))))
        speech.lastHandle().fireStart()

        val last = cardUpdates.lastOrNull()?.content ?: shownMessageCards().last().content
        assertEquals(null, last.image)
    }

    @Test
    fun `a photo without a caption is announced as a photo`() {
        mediaAnswer = { picture() }
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(imageMsg("\uD83D\uDCF7 Photo"))))

        assertEquals(1, timesSpoken(phrases.photoSent(en, "Anna")))
        assertEquals("the placeholder text is not read", 0, timesSpoken("Anna on WhatsApp"))
        assertPlayedAndReplyAsked()
    }

    @Test
    fun `clearing while a picture loads keeps it off the screen`() {
        val download = CompletableDeferred<PhoneMediaResult>()
        mediaAnswer = { download.await() }
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(imageMsg("Look at the view"))))
        speech.lastHandle().fireStart()
        val updates = cardUpdates.size

        service.clearLinkContent()
        download.complete(picture())
        advance(1_000L)

        assertEquals(updates, cardUpdates.size)
        assertFalse(messageCardShown())
    }
}
