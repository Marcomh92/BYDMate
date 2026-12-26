package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnDriverInput
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Take-over fixes of the messages lane (C4, D2, D4, D5, L7, L8, L10), each through the real
 * [MessagesService], Stage and initiative engine of [MessagesServiceHarness]. The former D3 cases
 * are in [MessagesExchangeThreadingTest].
 */
class MessagesTakeoverTest : MessagesServiceHarness() {

    private fun postAndAwait(text: String = "Ik ben er om acht uur", canMarkRead: Boolean = false) {
        post(thread(canMarkRead = canMarkRead, messages = listOf(msg(text))))
        awaitListed()
    }

    private fun backlog() = arrayOf(
        thread(threadId = "th1", messages = listOf(msg("Een"))),
        thread(threadId = "th2", sender = "Jan", messages = listOf(msg("Twee", from = "Jan"))),
    )

    private fun originsByEvent() = events.toList().zip(eventOrigins.toList())

    // --- C4: only message text is third-party content ---

    @Test
    fun `C4 event lines without message text and the reply prompt are phone content`() {
        settings.setMessagesAiText(MessagesAiText.ON_REQUEST)
        connect(*backlog())
        post(thread(threadId = "th3", group = true, title = "Familie", sender = null, messages = listOf(msg("Drie"))))
        val ref = chat("Familie").ref
        assertTrue(service.readAloud(ref))
        finishAndSettle()
        assertTrue(service.dismiss(ref))

        assertEquals("backlog, arrival, played, dismissed: $events", 4, messageEvents().size)
        assertTrue("$events", originsByEvent().all { it.second == ContentOrigin.PHONE })
        assertEquals(ContentOrigin.PHONE, delivered.single { it.text == REPLY }.origin)
    }

    @Test
    fun `C4 event lines that carry message text stay third-party`() {
        settings.setMessagesAiText(MessagesAiText.ALWAYS)
        connect(*backlog())
        post(thread(threadId = "th3", sender = "Piet", messages = listOf(msg("Drie", from = "Piet"))))
        assertTrue(service.readAloud(chat("Piet").ref))
        finishSpeaking()

        val withText = originsByEvent().filter { (line, _) -> listOf("Een", "Drie").any { line.contains(it) } }
        assertEquals("backlog, arrival, played: $events", 3, withText.size)
        assertTrue("$events", withText.all { it.second == ContentOrigin.THIRD_PARTY })
    }

    // --- D2: last-off is compared on the phone clock ---

    @Test
    fun `D2 a car clock three hours ahead does not hide messages sent after switch-off`() {
        settings.setLastOffAtMs(BASE_MS + 3 * 3_600_000L) // car-clock stamp, for the car's own use
        settings.setLastOffPhoneMs(BASE_MS)
        wallNow = BASE_MS + 60_000L
        post(thread(messages = listOf(msg("voor", tsMs = BASE_MS - 1_000L), msg("na", tsMs = BASE_MS + 30_000L))))
        connect(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("ook na", from = "Jan", tsMs = BASE_MS + 40_000L))))

        assertEquals(listOf(1, 1), listed().map { it.unreadCount })
        assertTrue("$events", events.any { it.startsWith("new message t1") })
        // The backlog is of a waiting chat, so its event follows when the floor is free (Q-13).
        specs.first().onExpire?.invoke()
        runToIdle()
        assertTrue("$events", events.any { it.startsWith("while the phone was disconnected: 1 ") })
    }

    // --- D4: the reply question doesn't expire any more (Q-6) ---

    @Test
    fun `D4 the reply prompt survives a long call and is asked once the assistant is free`() {
        postAndAwait()
        assertTrue(service.readAloud(listed().single().ref))
        finishSpeaking()
        callActive = true
        advance(5 * 60_000L)
        assertFalse("never asked during the call", speech.allTexts().contains(REPLY))

        callActive = false
        settle()

        assertEquals("asked exactly once after the call", 1, speech.allTexts().count { it == REPLY })
    }

    // --- D5: an unknown number on the strip never reaches the request ---

    @Test
    fun `D5 the screen context of a strip from an unknown number holds no full number`() {
        val number = "+31612345678"
        val assembler = RunnerFixture(realTools(FakePorts())).assembler
        val strips = listOf(
            StripSpec.message(settings = null, sender = number, ref = "t1"),
            StripSpec(kind = VisibleStripKind.MISSED_CALL, sender = number),
        )

        for (spec in strips) {
            val message = assembler.turnMessage(
                TurnDriverInput.Utterance("wie was dat?"),
                strip = spec.visibleEntry(),
            )

            assertTrue("the strip is in the request: $message", message.contains("strip"))
            // H2: a strip on screen alone makes the turn phone content.
            assertTrue(PhoneContentPolicy.contextCarriesPhoneData(message))
            assertFalse("full number sent to the model: $message", message.contains("612345678"))
            assertEquals("the drawn strip keeps the number", number, spec.sender)
        }
    }

    // --- L7: Play with nothing left to read ---

    private fun startOtherSpeech(): Pair<Int, Int> {
        assertTrue(stage.announceAppPhrase("Het is achttien graden."))
        return speech.stopCalls to speech.handles.size
    }

    @Test
    fun `L7 play on the backlog strip after its chats were dismissed interrupts nothing`() {
        connect(*backlog())
        val refs = listed().map { it.ref }
        refs.forEach { assertTrue(service.dismiss(it)) }
        hiddenRefs.clear()
        val (stops, handles) = startOtherSpeech()

        specs.single().onPlay?.invoke()

        assertEquals("running speech is not interrupted", stops, speech.stopCalls)
        assertEquals("nothing new is spoken", handles, speech.handles.size)
        assertEquals("the stale strip is removed", refs.map { it.value }.toSet(), hiddenRefs.toSet())
    }

    @Test
    fun `L7 play on the strip of an expired chat interrupts nothing`() {
        postAndAwait()
        finishSpeaking()
        advance(40_000L)
        wallNow = BASE_MS + 61 * 60_000L
        assertTrue(listed().isEmpty())
        val (stops, handles) = startOtherSpeech()

        specs.single().onPlay?.invoke()

        assertEquals("running speech is not interrupted", stops, speech.stopCalls)
        assertEquals("nothing new is spoken", handles, speech.handles.size)
    }

    // --- L8 and L10: read-outs that never read the message ---

    @Test
    fun `L8 with spoken output off the offline voice is not reported missing`() {
        prefs.seed(SettingsRepository.KEY_TTS_ENABLED, false)
        settings.setMessagesOfflineVoice(true)
        speech.enabled = false
        postAndAwait()

        assertFalse(service.readAloud(listed().single().ref))

        val missing = PhraseCatalog().offlineVoiceMissing(VoiceLanguage.EN)
        assertFalse("nothing is missing: ${transcript.replyLines}", missing in transcript.replyLines)
    }

    @Test
    fun `L10 the another alphabet phrase leaves the message unread here and on the phone`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setMessagesOfflineVoice(true)
        settings.setMessagesPlayMarksRead(true)
        postAndAwait(text = "Привет, я опоздаю", canMarkRead = true)
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))
        runToIdle()

        assertEquals(1, listed().single().unreadCount)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue("never read, so not marked read on the phone: $markReadCalls", markReadCalls.isEmpty())
        assertTrue("no reply question for a message not read", delivered.none { it.action == null })
    }
}
