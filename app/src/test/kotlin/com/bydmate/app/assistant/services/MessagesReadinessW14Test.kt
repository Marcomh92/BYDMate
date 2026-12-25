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
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.P2Harness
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
 * Named readiness cases MSG-03, MSG-07..MSG-11, MSG-13, MSG-15, MSG-17, MSG-19 and SET-12
 * (read-out half) from plan W-14: Play interrupts a thinking or speaking turn cleanly and the
 * played/event/mark-read/"Reply?" effects land only after the read-out audio drained; an
 * interrupted read-out stays unread; ignored groups stay out of the backlog summary; the
 * "Reply?" prompt is re-validated before speaking and expires 30 s after the read-out; one
 * pending auto-read per chat; unknown-sender full numbers masked in every model-facing surface;
 * queued message events cleared at power-off; the Dutch domain boundary; emoji-only and
 * offline-voice-missing read-outs say so; `<context unread>` oldest first; quiet auto-read
 * marks played without mark-read or "Reply?".
 *
 * Logic verified: real [MessagesService] + real Stage over [MessagesServiceHarness] fakes.
 * The fake speech handle drains only when the test fires it, which is what makes the
 * before/after-audio assertions observable.
 */
class MessagesReadinessW14Test : MessagesServiceHarness() {

    /** Plays the latest read-out to its end: audio start first, as the real engine reports it. */
    private fun drainLatestReadOut() {
        val handle = speech.lastHandle()
        handle.spokenTexts().indices.forEach(handle::fireStart)
        handle.fireDrained()
    }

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

    private fun replyInitiatives() = submitted.filter { it.kind == InitiativeKind.MESSAGE_READING && it.readOut == null }

    // MSG-03: Play while the model is still thinking interrupts the turn; the late model
    // output is dropped and only the read-out is spoken.
    @Test
    fun `MSG-03 play while model is thinking interrupts cleanly and drops the late output`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Train is late"))))
        awaitListed()
        val ref = listed().single().ref
        val spec = specs.single()

        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        spec.onPlay?.invoke()
        // The model finishes after Play interrupted it: its reply must never be spoken.
        stage.onTurnOutput(turnOutput(), turnToken = token)

        val spoken = spokenText()
        assertTrue("the read-out is spoken: $spoken", spoken.contains("Train is late"))
        assertFalse("the interrupted turn reply must not be spoken: $spoken", spoken.contains("Done."))
        assertEquals("not played", listed().single().state)

        drainLatestReadOut()
        assertEquals("played", listed().single().state)
        assertTrue(events.contains("message ${ref.value} played"))
        assertTrue(markReadCalls.contains("th1"))
        assertEquals(1, replyInitiatives().size)
    }

    // MSG-03: Play while a turn reply is speaking stops it; played/event/mark-read/"Reply?"
    // follow only after the read-out audio finished.
    @Test
    fun `MSG-03 play while speaking interrupts and commits only after the audio drained`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Train is late"))))
        awaitListed()
        val ref = listed().single().ref
        val spec = specs.single()

        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        stage.onTurnOutput(turnOutput(), turnToken = token)
        assertTrue(spokenText().contains("Done."))
        val stopsBefore = speech.stopCalls

        spec.onPlay?.invoke()

        assertTrue("Play must stop the running speech", speech.stopCalls > stopsBefore)
        assertTrue("first handle superseded by the read-out", speech.handles.first().superseded)
        assertEquals("not played", listed().single().state)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue("phone must not be marked read before the audio finished", markReadCalls.isEmpty())
        assertTrue("no Reply? before the audio finished", replyInitiatives().isEmpty())

        drainLatestReadOut()
        assertEquals("played", listed().single().state)
        assertTrue(events.contains("message ${ref.value} played"))
        assertTrue(markReadCalls.contains("th1"))
        assertEquals(1, replyInitiatives().size)
    }

    // MSG-03: an interrupted read-out stays unread — no played state, event, mark-read or
    // "Reply?" when its drained callback can no longer fire.
    @Test
    fun `MSG-03 interrupted read-out stays unread with no played effects`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Train is late"))))
        awaitListed()
        val ref = listed().single().ref

        specs.single().onPlay?.invoke()
        assertEquals("not played", listed().single().state)

        stage.interrupt()
        // Even a late drain signal from the stopped handle must commit nothing.
        drainLatestReadOut()

        assertEquals("not played", listed().single().state)
        assertEquals(1, service.unread(wallNow).single().unreadCount)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue(markReadCalls.isEmpty())
        assertTrue(replyInitiatives().isEmpty())
    }

    // MSG-07: an ignored group contributes neither count, senders nor spoken text to the
    // pre-connection backlog summary (its own new-message event is still recorded).
    @Test
    fun `MSG-07 ignored group backlog is excluded from the summary strip and its read-out`() {
        settings.setMessagesGroups(MessagesGroups.IGNORE)
        check(
            activeFlow.tryEmit(
                listOf(
                    thread(
                        threadId = "th-group",
                        group = true,
                        title = "Family",
                        sender = null,
                        messages = listOf(msg("GROUP-SECRET dinner", from = "Jan", tsMs = W14_BASE_MS - 60_000L)),
                    ),
                    thread(
                        threadId = "th-normal",
                        messages = listOf(msg("NORMAL-ONE hello", tsMs = W14_BASE_MS - 30_000L)),
                    ),
                ),
            ),
        )

        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }
        val spec = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, spec.kind)
        assertEquals(1, spec.count)
        assertEquals("Anna", spec.sender)
        assertTrue("the ignored group still records its new-message event: $events", events.any { it.startsWith("new message") })
        assertEquals(2, service.unread(wallNow).size)

        spec.onPlay?.invoke()
        val spoken = spokenText()
        assertTrue(spoken.contains("NORMAL-ONE hello"))
        assertFalse("ignored group text must not be read out: $spoken", spoken.contains("GROUP-SECRET"))
    }

    // MSG-08: the "Reply?" prompt expires 30 s after the read-out and is re-checked right
    // before speaking (a dismissal in between invalidates it).
    @Test
    fun `MSG-08 reply prompt expires 30s after read-out and is rechecked before speaking`() {
        post(thread(messages = listOf(msg("Hello there"))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))
        drainLatestReadOut()

        val reply = replyInitiatives().single()
        assertEquals(wallNow + 30_000L, reply.expiresAtMs)
        assertTrue("valid while the thread awaits an answer", reply.isStillValid?.invoke() == true)

        assertTrue(service.dismiss(ref))
        assertFalse(
            "after dismissal the prompt must fail its pre-speech re-check",
            reply.isStillValid?.invoke() == true,
        )
    }

    // MSG-09: a burst supersedes the queued auto-read; exactly one pending read-out per chat,
    // built from the current unplayed set so nothing repeats.
    @Test
    fun `MSG-09 auto-read burst keeps one pending read-out per chat with no repeats`() {
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(msg("FIRST-BURST part", tsMs = W14_BASE_MS - 60_000L))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { submitted.filter { it.readOut != null }.size == 1 }
        val firstId = submitted.single { it.readOut != null }.id

        post(thread(messages = listOf(msg("SECOND-BURST part", tsMs = W14_BASE_MS - 30_000L))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { submitted.filter { it.readOut != null }.size == 2 }

        assertTrue("the superseded queued read-out is cancelled: $cancelled", cancelled.contains(firstId))
        val pending = submitted.filter { it.readOut != null && it.id !in cancelled }
        assertEquals(1, pending.size)
        val spoken = pending.single().readOut!!.spoken
        assertEquals(1, spoken.split("FIRST-BURST").size - 1)
        assertEquals(1, spoken.split("SECOND-BURST").size - 1)
    }

    // MSG-09 / lane-b F1: an auto-read interrupted mid-speech (barge-in) never marks its
    // messages played, and its interrupted callback clears the in-flight state so the
    // next message still gets an auto-read instead of being blocked forever.
    @Test
    fun `MSG-09 interrupted auto-read stays unread and does not block the next auto-read`() {
        settings.setMessagesAutoRead(true)
        settings.setMessagesPlayMarksRead(true)
        post(
            thread(
                canMarkRead = true,
                messages = listOf(msg("FIRST-INTERRUPTED part", tsMs = W14_BASE_MS - 60_000L)),
            ),
        )
        P2Harness.awaitTrue(deadlineMs = 5_000) { submitted.filter { it.readOut != null }.size == 1 }
        val first = submitted.single { it.readOut != null }

        // Deliver like SystemTurnDeliverer: the Stage speaks, then onDelivered(false)
        // attaches the drained/interrupted callbacks.
        assertTrue(stage.announceMessageReadOut(first.readOut!!.spoken, first.readOut!!.displayed))
        first.readOut!!.onDelivered?.invoke(false)

        stage.interrupt()

        assertEquals(
            "the interrupted read-out stays unread",
            1,
            service.unread(wallNow).single().unreadCount,
        )
        // Exact played-event line only: the new-message event itself ends in "not played".
        val ref = listed().single().ref
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue(markReadCalls.isEmpty())

        post(thread(messages = listOf(msg("SECOND-AFTER-INTERRUPT part", tsMs = W14_BASE_MS - 30_000L))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { submitted.filter { it.readOut != null }.size == 2 }

        val second = submitted.filter { it.readOut != null }.last()
        assertFalse("the follow-up read-out is pending, not cancelled: $cancelled", cancelled.contains(second.id))
        assertTrue(
            "the follow-up reads the still-unplayed set: ${second.readOut!!.spoken}",
            second.readOut!!.spoken.contains("FIRST-INTERRUPTED") &&
                second.readOut!!.spoken.contains("SECOND-AFTER-INTERRUPT"),
        )
    }

    // MSG-10: the full number of an unknown sender is masked in every model-facing surface
    // (events, unread feed, listed entity, text lines, reply target); strip and speech may
    // still use it.
    @Test
    fun `MSG-10 unknown sender full number is masked in model views but usable on strip and speech`() {
        val number = "+31612345678"
        post(
            thread(
                sender = number,
                number = number,
                messages = listOf(msg("Hello from a stranger", from = number)),
            ),
        )
        awaitListed()
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.isNotEmpty() }
        val ref = listed().single().ref

        val modelSurfaces = buildList {
            addAll(events.toList())
            add(service.unread(wallNow).single().toString())
            add(listed().single().sender)
            add(service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)!!.single().from)
            add(service.replyTarget(ref)!!.sender)
        }
        assertTrue(
            "masked form expected somewhere: $modelSurfaces",
            modelSurfaces.any { it.contains("number ending 5678") },
        )
        assertTrue(
            "the full digits must reach no model surface: $modelSurfaces",
            modelSurfaces.none { it.contains("612345678") },
        )
        assertEquals(number, specs.single().sender)

        assertTrue(service.readAloud(ref))
        drainLatestReadOut()
        assertTrue("speech may use the full number: ${spokenText()}", spokenText().contains("612345678"))
    }

    // MSG-11: queued message events are dropped at power-off so they never surface in the
    // next drive's first turn; non-message events survive. Behavioural: the events the
    // next real [AssistantEngine.startTurn] hands to the runner are asserted (no source
    // grep, no reflection). The DI collector that calls clearQueuedMessageEvents() on
    // PowerState.OFF cannot be driven without Hilt; the clear behaviour it triggers is
    // what this test pins.
    @Test
    fun `MSG-11 queued message events are cleared while other events survive`() {
        val runner = mockk<TurnRunner>(relaxed = true)
        val drained = slot<List<ConversationEvent>>()
        coEvery { runner.run(any(), capture(drained)) } returns mockk<TurnOutput>(relaxed = true)
        val engine = AssistantEngine(runner)
        engine.recordSurfaceEvent(
            ConversationEvent.of(
                ConversationEvents.newMessage(EntityRef.of(EntityKind.THREAD, 1), "Anna", "WhatsApp"),
                W14_BASE_MS,
            ),
        )
        engine.recordEvent("message t1 played", W14_BASE_MS)
        engine.recordEvent("reminder r1 fired: invented (car start)", W14_BASE_MS)

        engine.clearQueuedMessageEvents()

        runBlocking { engine.startTurn(TurnInput.voice("hello")) }
        assertEquals(
            listOf("reminder r1 fired: invented (car start)"),
            drained.captured.map { it.text },
        )
    }

    // MSG-13: "Goed.Bel je?" is not a domain (the TLD boundary blocks it); a real domain is
    // replaced by the link word.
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

    // MSG-15: an emoji-only message has nothing speakable; the readout says so instead of
    // staying silent, and nothing is marked played.
    @Test
    fun `MSG-15 emoji only message says there is nothing to read aloud`() {
        val emojiOnly = "\uD83D\uDC4D\uD83C\uDFFD\uD83D\uDC4D\uD83C\uDFFD"
        post(thread(messages = listOf(msg(emojiOnly))))
        awaitListed()
        val ref = listed().single().ref

        assertFalse(service.readAloud(ref))

        val expected = PhraseCatalog().nothingToReadAloud(VoiceLanguage.EN)
        assertTrue(
            "the nothing-to-read phrase must be spoken: ${spokenText()}",
            spokenText().contains(expected),
        )
        assertEquals("not played", listed().single().state)
        assertFalse(events.any { it == "message ${ref.value} played" })
    }

    // SET-12: with the offline voice forced but unavailable, the read-out says so and never
    // silently falls back to an online voice (no speech handle is created at all).
    @Test
    fun `SET-12 missing offline voice is announced with no online fallback`() {
        // Spoken output is on: with it off nothing is missing (L8, MessagesTakeoverTest).
        prefs.seed(SettingsRepository.KEY_TTS_ENABLED, true)
        settings.setMessagesOfflineVoice(true)
        speech.enabled = false
        post(thread(messages = listOf(msg("Hello there"))))
        awaitListed()
        val ref = listed().single().ref

        assertFalse(service.readAloud(ref))

        assertTrue("no online speech may be queued: ${speech.allTexts()}", speech.allTexts().isEmpty())
        val expected = PhraseCatalog().offlineVoiceMissing(VoiceLanguage.EN)
        assertTrue(
            "the driver must be told the offline voice is missing: ${transcript.replyLines}",
            transcript.replyLines.contains(expected),
        )
        assertEquals("not played", listed().single().state)
        assertFalse(events.any { it == "message ${ref.value} played" })
    }

    // MSG-17: <context unread> orders oldest chats first.
    @Test
    fun `MSG-17 unread feed is oldest first`() {
        post(thread(threadId = "th-late", sender = "Late", messages = listOf(msg("late one", from = "Late", tsMs = W14_BASE_MS - 10_000L))))
        post(thread(threadId = "th-early", sender = "Early", messages = listOf(msg("early one", from = "Early", tsMs = W14_BASE_MS - 120_000L))))
        post(thread(threadId = "th-mid", sender = "Mid", messages = listOf(msg("mid one", from = "Mid", tsMs = W14_BASE_MS - 60_000L))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { service.unread(wallNow).size == 3 }

        assertEquals(
            listOf("Early", "Mid", "Late"),
            service.unread(wallNow).map { it.sender },
        )
    }

    // MSG-19: while quiet, a silently delivered auto-read marks the messages played and
    // records the event, but marks nothing read on the phone and asks no "Reply?".
    @Test
    fun `MSG-19 quiet auto-read marks played without mark-read or reply prompt`() {
        settings.setMessagesAutoRead(true)
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Quiet hello"))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { submitted.any { it.readOut != null } }
        val ref = listed().single().ref

        submitted.single { it.readOut != null }.readOut!!.onDelivered?.invoke(true)

        assertEquals("played", listed().single().state)
        assertTrue(events.contains("message ${ref.value} played"))
        assertTrue("quiet handling must not mark read on the phone: $markReadCalls", markReadCalls.isEmpty())
        assertTrue("quiet handling must not ask Reply?: $submitted", replyInitiatives().isEmpty())
    }

    // SET-03: clearing link content (messages switched off / ignition off) stops a
    // read-out that is still speaking; a late drain signal commits nothing — no played
    // state, event, mark-read or "Reply?".
    @Test
    fun `SET-03 clearing link content stops the playing read-out and commits nothing`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Do not commit me"))))
        awaitListed()
        val ref = listed().single().ref
        assertTrue(service.readAloud(ref))
        assertEquals("not played", listed().single().state)

        service.clearLinkContent()
        // A late drain from the stopped handle must not resurrect the commit.
        drainLatestReadOut()

        assertTrue("the inbox is cleared: ${service.unread(wallNow)}", service.unread(wallNow).isEmpty())
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertTrue(markReadCalls.isEmpty())
        assertTrue(replyInitiatives().isEmpty())
    }

    private companion object {
        const val W14_BASE_MS: Long = 1_785_000_000_000L
    }
}
