package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.messages.MessageTextCleanup
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Named readiness cases MSG-03, MSG-07..MSG-11, MSG-13, MSG-15, MSG-17, MSG-19, SET-03 and
 * SET-12 (read-out half) from plan W-14, with the message queue plan applied: played/event/
 * mark-read/"Reply?" effects land only after the read-out audio drained; an interrupted read-out
 * stays unread; a Play tap doesn't interrupt a busy assistant (Q-5); ignored groups stay out of
 * the backlog summary; one pending auto-read per chat; unknown-sender numbers masked in every
 * model-facing surface; "be quiet" reads nothing on its own (Q-10).
 */
class MessagesReadinessW14Test : MessagesServiceHarness() {

    private fun turnOutput(finalReply: String = "Done."): TurnOutput {
        val trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L).apply { turnStarted() }
        return TurnOutput(
            origin = TurnOrigin.VOICE,
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = finalReply,
            failure = null,
            surfaces = emptyList(),
            cardStager = null,
            confirmationProposals = emptyList(),
            toolOutcomes = emptyList(),
            events = emptyList(),
            suggestedEvents = emptyList(),
            endsTurn = false,
            startedCall = false,
            callAnnouncement = null,
            pendingDial = null,
            endConversation = false,
            listening = ListeningHint.STATEMENT,
            capabilityScope = null,
            trace = trace,
        )
    }

    private fun replies() = speech.allTexts().count { it == REPLY }

    @Test
    fun `MSG-03 play while the model is thinking does not interrupt the turn`() {
        post(thread(messages = listOf(msg("Train is late"))))
        finishSpeaking()
        advance(40_000L)
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        sessionOpen = true

        specs.single().onPlay?.invoke()
        stage.onTurnOutput(turnOutput(), turnToken = token)

        assertTrue("the turn's reply is still spoken: ${spokenText()}", spokenText().contains("Done."))
        assertFalse("nothing is read over the turn", spokenText().contains("Train is late"))

        finishSpeaking()
        sessionOpen = false
        advance(40_000L) // the follow-up window of the voice turn, then the hold tail
        assertTrue("the chat is read as soon as the assistant is free", spokenText().contains("Train is late"))
    }

    @Test
    fun `MSG-03 play commits only after the read-out audio drained`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Train is late"))))
        val ref = listed().single().ref
        finishSpeaking()

        specs.single().onPlay?.invoke()

        assertTrue("an idle assistant reads at once: ${spokenText()}", spokenText().contains("Train is late"))
        advance(2_000L)
        assertEquals("not played", listed().single().state)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue("phone must not be marked read before the audio finished", markReadCalls.isEmpty())
        assertEquals("no Reply? before the audio finished", 0, replies())

        finishAndSettle()
        assertEquals("played", listed().single().state)
        assertTrue(events.contains("message ${ref.value} played"))
        assertTrue(markReadCalls.contains("th1"))
        assertEquals(1, replies())
    }

    @Test
    fun `MSG-03 interrupted read-out stays unread with no played effects`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Train is late"))))
        val ref = listed().single().ref
        assertTrue(service.readAloud(ref))
        val handle = speech.lastHandle()
        handle.fireStart()

        bargeIn()
        // Even a late drain signal from the stopped handle must commit nothing.
        handle.fireDrained()
        settle()

        assertEquals("not played", listed().single().state)
        assertEquals(1, listed().single().unreadCount)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue(markReadCalls.isEmpty())
        assertEquals(0, replies())
    }

    @Test
    fun `MSG-07 ignored group backlog is excluded from the summary strip and its read-out`() {
        settings.setMessagesGroups(MessagesGroups.IGNORE)
        connect(
            thread(
                threadId = "th-group",
                group = true,
                title = "Family",
                sender = null,
                messages = listOf(msg("GROUP-SECRET dinner", from = "Jan")),
            ),
            thread(threadId = "th-normal", messages = listOf(msg("NORMAL-ONE hello"))),
        )

        val spec = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, spec.kind)
        assertEquals(1, spec.count)
        assertEquals("Anna", spec.sender)
        assertTrue("the ignored group still records its event: $events", events.any { it.startsWith("new message") })
        assertEquals(2, service.unread(wallNow).size)

        spec.onPlay?.invoke()
        runToIdle()
        assertTrue(spokenText().contains("NORMAL-ONE hello"))
        assertFalse("ignored group text must not be read out: ${spokenText()}", spokenText().contains("GROUP-SECRET"))
    }

    @Test
    fun `MSG-08 a dismissal before the reply prompt is spoken drops the prompt`() {
        post(thread(messages = listOf(msg("Hello there"))))
        val ref = listed().single().ref
        assertTrue(service.readAloud(ref))
        finishSpeaking()

        assertTrue(service.dismiss(ref))
        settle()

        assertEquals("no question about a dismissed chat", 0, replies())
        assertTrue(pendingIds().isEmpty())
    }

    @Test
    fun `MSG-09 auto-read burst while busy keeps one pending read-out with no repeats`() {
        settings.setMessagesAutoRead(true)
        sessionOpen = true
        post(thread(messages = listOf(msg("FIRST-BURST part", tsMs = BASE_MS - 60_000L))))
        post(thread(messages = listOf(msg("SECOND-BURST part", tsMs = BASE_MS - 30_000L))))

        assertEquals("one pending step per chat: ${pendingIds()}", 1, pendingIds().size)
        assertTrue(speech.allTexts().isEmpty())

        sessionOpen = false
        runToIdle()

        assertEquals(1, timesSpoken("FIRST-BURST"))
        assertEquals(1, timesSpoken("SECOND-BURST"))
    }

    @Test
    fun `MSG-09 an interrupted auto-read is offered again and does not block other chats`() {
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(msg("FIRST-INTERRUPTED part"))))
        speech.lastHandle().fireStart()

        bargeIn()
        settle()

        assertEquals("never read again by itself", 1, timesSpoken("FIRST-INTERRUPTED"))
        assertEquals("offered once more: ${spokenText()}", 1, timesSpoken(OFFER_ANNA))

        finishSpeaking()
        advance(40_000L)
        specs.last().onExpire?.invoke()
        post(thread(threadId = "th2", sender = "Jan", messages = listOf(msg("SECOND-CHAT part", from = "Jan"))))
        settle()

        assertEquals("the next chat is read by itself", 1, timesSpoken("SECOND-CHAT"))
    }

    @Test
    fun `MSG-10 unknown sender full number is masked in model views but usable on strip and speech`() {
        val number = "+31612345678"
        post(thread(sender = number, number = number, messages = listOf(msg("Hello from a stranger", from = number))))
        val ref = listed().single().ref

        val modelSurfaces = buildList {
            addAll(events.toList())
            add(service.unread(wallNow).single().toString())
            add(listed().single().sender)
            add(service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)!!.single().from)
            add(service.replyTarget(ref)!!.sender)
        }
        assertTrue("$modelSurfaces", modelSurfaces.any { it.contains("number ending 5678") })
        assertTrue("$modelSurfaces", modelSurfaces.none { it.contains("612345678") })
        assertEquals(number, specs.single().sender)

        assertTrue(service.readAloud(ref))
        assertTrue("speech may use the full number: ${spokenText()}", spokenText().contains("612345678"))
        finishAndSettle()
        assertTrue("$events", events.none { it.contains("612345678") })
        assertTrue(delivered.filter { it.text == REPLY }.none { it.triggerText.contains("612345678") })
    }

    // MSG-11: queued message events are dropped at power-off so they never surface in the next
    // drive's first turn; non-message events survive.
    @Test
    fun `MSG-11 queued message events are cleared while other events survive`() {
        val runner = mockk<TurnRunner>(relaxed = true)
        val drained = slot<List<ConversationEvent>>()
        coEvery { runner.run(any(), capture(drained)) } returns mockk<TurnOutput>(relaxed = true)
        val engine = AssistantEngine(runner)
        engine.recordSurfaceEvent(
            ConversationEvent.of(
                ConversationEvents.newMessage(EntityRef.of(EntityKind.THREAD, 1), "Anna", "WhatsApp"),
                BASE_MS,
            ),
        )
        engine.recordEvent("message t1 played", BASE_MS)
        engine.recordEvent("reminder r1 fired: invented (car start)", BASE_MS)

        engine.clearQueuedMessageEvents()

        runBlocking { engine.startTurn(TurnInput.voice("hello")) }
        assertEquals(listOf("reminder r1 fired: invented (car start)"), drained.captured.map { it.text })
    }

    @Test
    fun `MSG-13 Goed Bel boundary is not read as a link`() {
        val linkWordNl = PhraseCatalog().linkWord(VoiceLanguage.NL)
        val sentence = MessageTextCleanup.forReadOut(
            text = "Goed.Bel je?",
            language = VoiceLanguage.NL,
            maskCodes = true,
            shortCodeSender = false,
        )
        assertTrue("the sentence must survive unread as a link: $sentence", sentence.contains("Goed.Bel je?"))
        assertFalse(sentence.contains(linkWordNl))

        val linked = MessageTextCleanup.forReadOut(
            text = "Kijk op example.com vandaag",
            language = VoiceLanguage.NL,
            maskCodes = true,
            shortCodeSender = false,
        )
        assertTrue("a real domain becomes the link word: $linked", linked.contains(linkWordNl))
        assertFalse(linked.contains("example.com"))
    }

    @Test
    fun `MSG-15 emoji only message says there is nothing to read aloud`() {
        post(thread(messages = listOf(msg("\uD83D\uDC4D\uD83C\uDFFD\uD83D\uDC4D\uD83C\uDFFD"))))
        val ref = listed().single().ref
        bargeIn() // the driver asks for it, over the offer question

        assertFalse(service.readAloud(ref))

        val expected = PhraseCatalog().nothingToReadAloud(VoiceLanguage.EN)
        assertTrue(spokenText(), spokenText().contains(expected))
        assertEquals("not played", listed().single().state)
        assertFalse(events.any { it == "message ${ref.value} played" })
    }

    @Test
    fun `SET-12 missing offline voice is announced with no online fallback`() {
        // Spoken output is on: with it off nothing is missing (L8, MessagesTakeoverTest).
        prefs.seed(SettingsRepository.KEY_TTS_ENABLED, true)
        settings.setMessagesOfflineVoice(true)
        speech.enabled = false
        post(thread(messages = listOf(msg("Hello there"))))
        val ref = listed().single().ref

        assertFalse(service.readAloud(ref))

        assertTrue("no online speech may be queued: ${speech.allTexts()}", speech.allTexts().isEmpty())
        val expected = PhraseCatalog().offlineVoiceMissing(VoiceLanguage.EN)
        assertTrue("${transcript.replyLines}", transcript.replyLines.contains(expected))
        assertEquals("not played", listed().single().state)
        assertFalse(events.any { it == "message ${ref.value} played" })
    }

    // MSG-17: <context unread> orders oldest chats first. The earlier-messages summary queues
    // nothing without Play, so no chat holds the floor (Q-13 would otherwise narrow the feed).
    @Test
    fun `MSG-17 unread feed is oldest first`() {
        fun from(name: String, ago: Long) = thread(
            threadId = "th-$name",
            sender = name,
            messages = listOf(msg("one", from = name, tsMs = BASE_MS - ago)),
        )
        connect(from("Late", 10_000L), from("Early", 120_000L), from("Mid", 60_000L))

        assertEquals(listOf("Early", "Mid", "Late"), service.unread(wallNow).map { it.sender })
    }

    @Test
    fun `MSG-19 while quiet a new message is only shown`() {
        settings.setMessagesAutoRead(true)
        settings.setMessagesPlayMarksRead(true)
        initiatives.setBeQuiet()
        post(thread(canMarkRead = true, messages = listOf(msg("Quiet hello"))))
        settle()

        assertFalse("Q-10: no chime", specs.single().chime)
        assertTrue("Q-10: no question and no read-out: ${spokenText()}", speech.allTexts().isEmpty())
        assertEquals("not played", listed().single().state)
        assertTrue(markReadCalls.isEmpty())
    }

    @Test
    fun `SET-03 clearing link content stops the playing read-out and commits nothing`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Do not commit me"))))
        val ref = listed().single().ref
        assertTrue(service.readAloud(ref))
        val handle = speech.lastHandle()
        handle.fireStart()
        assertTrue(messageCardShown())
        val stops = speech.stopCalls

        service.clearLinkContent()

        assertTrue("the running read-out is stopped", speech.stopCalls > stops)
        assertFalse("the card is withdrawn at once", messageCardShown())
        // A late drain from the stopped handle must not resurrect the commit.
        handle.fireDrained()
        settle()
        assertTrue(service.unread(wallNow).isEmpty())
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue(markReadCalls.isEmpty())
        assertEquals(0, replies())
    }
}
