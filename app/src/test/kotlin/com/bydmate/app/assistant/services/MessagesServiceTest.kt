package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.voice.VoiceLanguage
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 inbox on the head unit (plan Sections 4.6.1-4.6.5, AV-16, AV-18): thread states,
 * de-duplication, the last-ignition-off seen rule, AV-16 clearing through the content gate,
 * strip and backlog summary production and group modes. Strips of messages now come through the
 * message queue (message queue plan 2.3), so they appear when the engine delivers the step.
 */
class MessagesServiceTest : MessagesServiceHarness() {

    // --- Inbox, strip, events and unread ---

    @Test
    fun `new message shows a text free strip records the event and feeds unread`() {
        post(
            thread(
                messages = listOf(
                    msg("See you at the station", tsMs = BASE_MS - 120_000L),
                    msg("Train is late", tsMs = BASE_MS - 60_000L),
                ),
            ),
        )

        val spec = specs.single()
        assertEquals(VisibleStripKind.MESSAGE, spec.kind)
        assertEquals("t1", spec.ref)
        assertEquals("Anna", spec.sender)
        assertEquals("WhatsApp", spec.app)
        assertEquals(2, spec.count)
        assertTrue("the strip must chime by default", spec.chime)
        assertEquals(listOf("new message t1 from Anna on WhatsApp, not played"), messageEvents())

        val unread = service.unread(wallNow)
        assertEquals(1, unread.size)
        assertEquals("t1", unread.single().ref.value)
        assertEquals("Anna", unread.single().sender)
        assertEquals("WhatsApp", unread.single().app)
        assertEquals(2, unread.single().unreadCount)
        assertEquals("not played", unread.single().state)
    }

    @Test
    fun `duplicate delivery of the same message is deduped by thread time and text`() {
        val first = msg("Same again", tsMs = BASE_MS - 60_000L)
        post(thread(messages = listOf(first)))
        assertEquals(1, specs.size)

        post(thread(messages = listOf(first)))
        post(thread(messages = listOf(msg("And another", tsMs = BASE_MS - 30_000L))))

        assertEquals("the repeat raised no strip, the new message updated it", 2, specs.size)
        assertEquals(2, specs.last().count)
        assertEquals(2, messageEvents().count { it.startsWith("new message") })
        assertEquals(2, service.unread(wallNow).single().unreadCount)
    }

    @Test
    fun `dismiss keeps the thread listable as dismissed and out of unread`() {
        post(thread(messages = listOf(msg("Hello"))))
        val ref = listed().single().ref

        assertTrue(service.dismiss(ref))
        assertTrue(service.dismiss(ref))

        val thread = listed().single()
        assertEquals("dismissed", thread.state)
        assertEquals(0, thread.unreadCount)
        assertTrue(service.unread(wallNow).isEmpty())
        assertEquals(1, events.count { it == "message ${ref.value} dismissed by the driver" })
    }

    @Test
    fun `a phone side read marks the thread handled on the phone once`() {
        post(thread(messages = listOf(msg("Hello"))))
        val ref = listed().single().ref

        removeOnPhone("th1", PhoneRemovedReason.READ)
        removeOnPhone("th1", PhoneRemovedReason.READ)
        removeOnPhone("unknown", PhoneRemovedReason.READ)

        assertEquals("read on phone", listed().single().state)
        assertTrue(service.unread(wallNow).isEmpty())
        assertEquals(1, events.count { it == "message ${ref.value} read on the phone" })
    }

    @Test
    fun `keep expiry drops the thread but its ref stays stable for the conversation`() {
        post(thread(messages = listOf(msg("Hello", tsMs = BASE_MS))))
        val ref = listed().single().ref

        wallNow = BASE_MS + 61 * 60_000L
        assertTrue("past the 60 minute keep the thread is gone", listed().isEmpty())

        post(thread(messages = listOf(msg("Back again", tsMs = wallNow))))
        assertEquals(ref, listed().single().ref)
        assertEquals("t1", listed().single().ref.value)
    }

    // --- Restart seen rule and AV-16 ---

    @Test
    fun `messages at or before the last ignition off raise no strip no event and stay listable`() {
        settings.setLastOffPhoneMs(BASE_MS)
        wallNow = BASE_MS + 5 * 60_000L
        post(
            thread(
                messages = listOf(
                    msg("Before the drive", tsMs = BASE_MS - 1_000L),
                    msg("Exactly at switch off", tsMs = BASE_MS),
                ),
            ),
        )
        settle()

        assertTrue("no strip for seen messages", specs.isEmpty())
        assertTrue("no event for seen messages: $events", events.isEmpty())
        assertTrue("nothing is offered or read: ${spokenText()}", speech.allTexts().isEmpty())
        assertTrue(service.unread(wallNow).isEmpty())
        val thread = listed().single()
        assertEquals("played", thread.state)
        assertEquals(0, thread.unreadCount)
        assertEquals(2, thread.messages.size)
    }

    @Test
    fun `a mixed batch only raises the strip for the post off message`() {
        settings.setLastOffPhoneMs(BASE_MS)
        wallNow = BASE_MS + 5 * 60_000L
        post(
            thread(
                messages = listOf(
                    msg("Yesterday already", tsMs = BASE_MS - 60_000L),
                    msg("Just now", tsMs = BASE_MS + 30_000L),
                ),
            ),
        )

        assertEquals(1, specs.single().count)
        assertEquals(1, messageEvents().count { it.startsWith("new message") })
    }

    @Test
    fun `av16 clear through the gate drops the inbox and cancels queued auto read outs`() {
        settings.setMessagesAutoRead(true)
        sessionOpen = true
        post(thread(messages = listOf(msg("Read me later"))))
        assertEquals("the read-out waits for the session to end", 1, pendingIds().size)

        contentGate.clearAll()
        sessionOpen = false
        settle()

        assertTrue(listed().isEmpty())
        assertTrue(service.unread(wallNow).isEmpty())
        assertTrue("the queued read-out must be cancelled on clear: ${pendingIds()}", pendingIds().isEmpty())
        assertTrue("nothing of the cleared message is heard: ${spokenText()}", speech.allTexts().isEmpty())

        // De-duplication keys die with the inbox: the same message is new again.
        post(thread(messages = listOf(msg("Read me later"))))
        assertTrue(spokenText(), spokenText().contains("Read me later"))
    }

    // --- Backlog summary at connect ---

    @Test
    fun `active catch up shows one silent summary strip and one backlog event`() {
        connect(
            thread(
                threadId = "th1",
                messages = listOf(msg("One", tsMs = BASE_MS - 120_000L), msg("Two", tsMs = BASE_MS - 60_000L)),
            ),
            thread(threadId = "th2", sender = "Jan", messages = listOf(msg("Three", from = "Jan", tsMs = BASE_MS - 30_000L))),
        )

        val spec = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, spec.kind)
        assertEquals(3, spec.count)
        assertEquals("Anna, Jan", spec.sender)
        assertFalse("the backlog summary never chimes per message", spec.chime)
        assertEquals(listOf("while the phone was disconnected: 3 messages (Anna, Jan)"), events.toList())
        assertEquals(2, service.unread(wallNow).size)
        settle()
        assertTrue("without Play nothing is read or asked: ${spokenText()}", speech.allTexts().isEmpty())

        // Q-12: Play queues the chats in order, each with its own exchange.
        spec.onPlay?.invoke()
        assertTrue(spokenText(), spokenText().contains("One Two"))
        assertFalse("the second chat waits for the first exchange", spokenText().contains("Three"))

        finishAndSettle()
        assertTrue(spokenText().contains(REPLY))
        assertFalse("the reply question still belongs to the first chat", spokenText().contains("Three"))

        runToIdle()
        assertTrue(spokenText(), spokenText().indexOf("Three") > spokenText().indexOf(REPLY))
        assertTrue(service.unread(wallNow).isEmpty())
    }

    @Test
    fun `backlog minutes zero turns the active catch up off entirely`() {
        settings.setMessagesBacklogMin(0)
        connect(thread(messages = listOf(msg("Old one"))))
        post(thread(threadId = "th2", messages = listOf(msg("Fresh one"))))

        assertEquals(VisibleStripKind.MESSAGE, specs.single().kind)
        assertEquals(1, listed().size)
        assertEquals("Anna", listed().single().sender)
    }

    // --- Group strip modes ---

    @Test
    fun `group silent mode shows the strip without chime and without spoken offer`() {
        settings.setMessagesGroups(MessagesGroups.SILENT)
        settings.setMessagesAutoRead(false)
        post(
            thread(
                group = true,
                title = "Family",
                sender = null,
                messages = listOf(msg("Dinner on Sunday", from = "Jan")),
            ),
        )

        assertFalse(specs.single().chime)
        assertEquals("Family", specs.single().sender)
        assertTrue("Q-10: a silent group gets no spoken offer: ${spokenText()}", speech.allTexts().isEmpty())
    }

    @Test
    fun `group ignore mode records the event but shows no strip and queues no auto read`() {
        settings.setMessagesGroups(MessagesGroups.IGNORE)
        settings.setMessagesAutoRead(true)
        post(
            thread(
                group = true,
                title = "Family",
                sender = null,
                messages = listOf(msg("Dinner on Sunday", from = "Jan")),
            ),
        )
        settle()

        assertTrue(events.any { it.startsWith("new message") })
        assertTrue("ignore mode must not show a strip", specs.isEmpty())
        assertTrue("ignore mode must not queue an auto read", pendingIds().isEmpty() && speech.allTexts().isEmpty())
        assertEquals(1, service.unread(wallNow).size)
    }
}

/** Read-out, voice, `messages_ai_text` policies and lifecycle tests (Sections 4.6.4-4.6.9). */
class MessagesServiceReadOutTest : MessagesServiceHarness() {

    private fun postAndRef(vararg texts: String): EntityRef {
        post(
            thread(messages = texts.mapIndexed { index, text -> msg(text, tsMs = BASE_MS - 60_000L + index) }),
        )
        return listed().single().ref
    }

    private fun readOutHandleWith(marker: String) = speech.handles.single { handle ->
        handle.spokenTexts().any { it.contains(marker) }
    }

    // --- Read-out ---

    @Test
    fun `read aloud speaks the framed cleaned text marks played and asks reply`() {
        val ref = postAndRef("Your verification code is 482916. See https://example.com/x now")

        assertTrue(service.readAloud(ref))
        assertEquals("nothing is played before the audio ended", "not played", listed().single().state)
        finishAndSettle()

        val spoken = spokenText()
        assertTrue("frame names sender and app: $spoken", spoken.contains("Anna on WhatsApp:"))
        assertTrue("url became the link word: $spoken", spoken.contains("a link"))
        assertFalse("the raw url must not be spoken: $spoken", spoken.contains("example.com"))
        assertTrue("the code is masked: $spoken", spoken.contains("a code"))
        assertFalse("the raw code must not be spoken: $spoken", spoken.contains("482916"))
        assertTrue("the rest of the sentence stays: $spoken", spoken.contains("now"))

        val thread = listed().single()
        assertEquals("played", thread.state)
        assertEquals(0, thread.unreadCount)
        assertTrue(events.contains("message ${ref.value} played"))
        assertTrue("with play-marks-read off the phone is not marked read: $markReadCalls", markReadCalls.isEmpty())

        val reply = delivered.single { it.kind == InitiativeKind.MESSAGE_READING && it.action == null }
        assertEquals(REPLY, reply.text)
        assertTrue("a template question opens the question window", reply.asksQuestion)
        assertEquals(ref.value, reply.triggerAttributes["ref"])
        assertFalse(
            "the trigger summary must not carry message text or the code: ${reply.triggerText}",
            reply.triggerText.contains("482916") || reply.triggerText.contains("example.com"),
        )
    }

    @Test
    fun `read aloud stops at the char cap and asks to continue before the rest`() {
        settings.setMessagesReadChars(300)
        // No sentence end or space: the cut falls exactly at the cap.
        val text = "start-" + "x".repeat(340) + " UNIQUE-TAIL " + "y".repeat(80)
        val ref = postAndRef(text)

        assertTrue(service.readAloud(ref))
        val first = readOutHandleWith("start-").spokenTexts().joinToString(" ")
        assertTrue("the first part is the 300 character prefix", first.endsWith("start-" + "x".repeat(294)))
        assertFalse(first.contains("UNIQUE-TAIL"))
        assertFalse("not cut by the phone, so nothing is only there", first.contains("The rest is on your phone."))

        finishAndSettle()
        assertTrue(spokenText(), spokenText().contains("Shall I continue?"))
        assertEquals("the message is not played before its last part", 1, service.unread(wallNow).single().unreadCount)

        finishSpeaking()
        assertTrue(answer(true))
        assertTrue("the next part goes on where the first stopped", spokenText().contains("x".repeat(46) + " UNIQUE-TAIL"))
        finishAndSettle()
        assertEquals("played", listed().single().state)
    }

    @Test
    fun `read aloud cuts at the default 600 char cap`() {
        val ref = postAndRef("x".repeat(660) + " UNIQUE-TAIL-600 " + "y".repeat(50))

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertTrue("the default cap keeps 600 chars of body", spoken.contains("x".repeat(600)))
        assertFalse("one char past the default cap must not be spoken", spoken.contains("x".repeat(601)))
        assertFalse(spoken.contains("UNIQUE-TAIL-600"))
    }

    @Test
    fun `read up to full reads the whole message without a continue question`() {
        settings.setMessagesReadChars(AssistantSettings.MESSAGES_READ_CHARS_FULL)
        val ref = postAndRef("x".repeat(2_600) + " END-OF-IT")

        assertTrue(service.readAloud(ref))
        assertTrue("full must not mean one character", spokenText().contains("END-OF-IT"))
        finishAndSettle()

        assertFalse(spokenText().contains("Shall I continue?"))
        assertEquals("played", listed().single().state)
    }

    @Test
    fun `group read aloud names each sender once per run inside the group`() {
        post(
            thread(
                group = true,
                title = "Family",
                sender = null,
                messages = listOf(
                    msg("First from Jan", from = "Jan", tsMs = BASE_MS - 120_000L),
                    msg("Second from Jan", from = "Jan", tsMs = BASE_MS - 60_000L),
                    msg("From Piet", from = "Piet", tsMs = BASE_MS - 30_000L),
                ),
            ),
        )

        assertTrue(service.readAloud(listed().single().ref))

        val spoken = spokenText()
        assertEquals(1, timesSpoken("Jan in Family:"))
        assertEquals(1, timesSpoken("Piet in Family:"))
        assertTrue(spoken, spoken.contains("First from Jan") && spoken.contains("Second from Jan"))
    }

    @Test
    fun `cyrillic message under the forced local dutch voice becomes the another alphabet phrase`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setMessagesOfflineVoice(true)
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        val ref = postAndRef(cyrillic)
        bargeIn() // the driver asks for it, over the offer question

        assertTrue(service.readAloud(ref))
        finishSpeaking()

        val spoken = spokenText()
        assertTrue("the another alphabet phrase must be spoken: $spoken", spoken.contains("ander alfabet"))
        assertFalse("the unreadable script must not be handed to the local voice: $spoken", spoken.contains(cyrillic))
    }

    @Test
    fun `cyrillic message under the assistant voice is read as sent`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        // An online assistant voice: the default tts source is the local offline engine.
        prefs.seed(AssistantSettings.KEY_TTS_SOURCE, "gemini")
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        val ref = postAndRef(cyrillic)

        assertTrue(service.readAloud(ref))

        assertTrue(spokenText(), spokenText().contains(cyrillic))
        assertFalse(spokenText().contains("ander alfabet"))
    }

    @Test
    fun `read aloud that the stage cannot speak marks nothing played and records no event`() {
        speech.enabled = false
        val ref = postAndRef("Hello")

        assertFalse(service.readAloud(ref))
        settle()

        assertEquals("not played", listed().single().state)
        assertEquals(1, service.unread(wallNow).single().unreadCount)
        assertFalse(events.any { it == "message ${ref.value} played" })
        assertFalse("the card of a read-out nobody heard is released", messageCardStillHeld())
    }

    private fun messageCardStillHeld(): Boolean {
        advance(90_000L)
        return messageCardShown()
    }

    @Test
    fun `play marks read on the phone only after the read-out ended and the setting is on`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Hello"))))

        assertTrue(service.readAloud(listed().single().ref))
        advance(2_000L)
        assertTrue("not marked read while it is still being read: $markReadCalls", markReadCalls.isEmpty())
        finishSpeaking()

        assertEquals(listOf("th1"), markReadCalls.toList())
    }

    @Test
    fun `play does not mark read on the phone when the thread cannot be marked read`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = false, messages = listOf(msg("Hello"))))

        assertTrue(service.readAloud(listed().single().ref))
        finishSpeaking()

        assertEquals("played", listed().single().state)
        assertTrue("canMarkRead false must keep the phone untouched: $markReadCalls", markReadCalls.isEmpty())
    }

    // --- messages_ai_text policies at the event boundary ---

    @Test
    fun `on request policy keeps message text out of events but textMessages returns it masked`() {
        assertEquals(MessagesAiText.ON_REQUEST, settings.messagesAiText())
        val ref = postAndRef("SENTINEL-ALPHA code 123456")
        assertTrue(service.readAloud(ref))
        runToIdle()

        assertTrue("events carried text: $events", events.none { it.contains("SENTINEL-ALPHA") })
        val unreadText = service.unread(wallNow).joinToString("\n") { it.toString() }
        assertFalse(unreadText, unreadText.contains("SENTINEL-ALPHA"))

        val lines = service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)
        assertNotNull(lines)
        val text = lines!!.single().text
        assertTrue(text.contains("SENTINEL-ALPHA"))
        assertTrue(text.contains("a code"))
        assertFalse(text.contains("123456"))
    }

    @Test
    fun `always policy puts the masked text into the event lines`() {
        settings.setMessagesAiText(MessagesAiText.ALWAYS)
        val ref = postAndRef("SENTINEL-ALPHA code 123456")

        val line = events.single { it.startsWith("new message") }
        assertTrue(line, line.contains("SENTINEL-ALPHA"))
        assertTrue(line, line.contains("a code"))
        assertFalse("codes stay masked even under always: $line", line.contains("123456"))

        assertTrue(service.readAloud(ref))
        finishSpeaking()

        val played = events.single { it.startsWith("message ${ref.value} played") }
        assertTrue(played, played.contains("SENTINEL-ALPHA"))
        assertTrue(played, played.contains("a code"))
        assertFalse("codes stay masked in the played event: $played", played.contains("123456"))
    }

    @Test
    fun `short code sender text is masked for the model without a keyword`() {
        post(thread(sender = null, messages = listOf(msg("482916", from = "4829"))))

        val lines = service.textMessages(listed().single().ref, VoiceLanguage.EN, maskCodes = true)

        assertEquals("a code", lines!!.single().text)
    }

    // --- Request-log privacy (plan Section 6.2: "with request-log assertions") ---

    /** Runs one voice turn over a conversation holding the captured events; returns the request. */
    private suspend fun requestTextAfterTurn(): String {
        val requestLlm = ScriptedLlm()
        requestLlm.enqueueText("Two from Anna.")
        val fixture = RunnerFixture(tools = listOf(fakeTool("noop")), llm = requestLlm)
        fixture.store.acquire().recordEvents(events.map { ConversationEvent.of(it, wallNow) })
        fixture.runner.run(TurnInput.voice("Any messages?"))
        return requestLlm.requests.flatMap { it.messages }.joinToString("\n") { message ->
            when (message) {
                is LlmMessage.User -> message.content
                is LlmMessage.Assistant -> message.content.orEmpty()
                is LlmMessage.Tool -> message.content
                is LlmMessage.System -> message.content
            }
        }
    }

    @Test
    fun `on request policy sends no message text to the llm request`() = runTest {
        postAndRef("SENTINEL-ALPHA code 123456")

        val request = requestTextAfterTurn()

        assertTrue(request, request.contains("new message t1 from Anna on WhatsApp, not played"))
        assertFalse("on_request must keep the text out of the llm request", request.contains("SENTINEL-ALPHA"))
        assertFalse(request.contains("123456"))
    }

    @Test
    fun `always policy sends the masked text to the llm request`() = runTest {
        settings.setMessagesAiText(MessagesAiText.ALWAYS)
        postAndRef("SENTINEL-ALPHA code 123456")

        val request = requestTextAfterTurn()

        assertTrue(request, request.contains("SENTINEL-ALPHA"))
        assertTrue(request.contains("a code"))
        assertFalse("codes stay masked in the request even under always", request.contains("123456"))
    }

    @Test
    fun `never policy sends no message text to the llm request`() = runTest {
        settings.setMessagesAiText(MessagesAiText.NEVER)
        postAndRef("SENTINEL-ALPHA code 123456")

        val request = requestTextAfterTurn()

        assertTrue(request.contains("new message t1 from Anna on WhatsApp, not played"))
        assertFalse("never must keep the text out of the llm request", request.contains("SENTINEL-ALPHA"))
    }

    @Test
    fun `unread context names ref sender and count but never the message text`() {
        postAndRef("SENTINEL-ALPHA secret body")
        val assembler = ContextAssembler(
            settings = settings,
            unreadThreads = UnreadThreadsSource { now -> service.unread(now) },
            phoneTime = FakePhoneTimeSource.of({ wallNow }, ZoneId.of("UTC")),
        )

        val turn = assembler.turnMessage(TurnInput.voice("Any messages?").driverInput(), nowMs = wallNow)

        assertTrue("the unread attribute must name the thread: $turn", turn.contains("unread=\"t1 Anna (WhatsApp, 1)\""))
        assertFalse("the unread attribute must never carry message text: $turn", turn.contains("SENTINEL-ALPHA"))
    }

    // --- Reply? SYSTEM turn delivery (plan Section 6.2) ---

    @Test
    fun `reply prompt delivers as a template system turn with a question window and no model call`() {
        val ref = postAndRef("SENTINEL-ALPHA code 123456")
        assertTrue(service.readAloud(ref))
        finishAndSettle()

        assertTrue("a template turn makes no model call: ${llm.requests}", llm.requests.isEmpty())
        val history = assistant.store.current()!!.history
        val trigger = history.filterIsInstance<LlmMessage.User>().single { it.content.contains("<system_trigger") }.content
        assertTrue(trigger, trigger.contains("<system_trigger kind=\"message_played\" ref=\"t1\">"))
        assertFalse(trigger, trigger.contains("SENTINEL-ALPHA") || trigger.contains("123456"))
        val spoken = history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals(REPLY, spoken.content)
        assertTrue("the reply prompt is recorded as spoken", spoken.spoken)
        assertTrue("the stage speaks the reply prompt", speech.allTexts().any { it == REPLY })

        finishSpeaking()
        assertTrue("the question window opens after the prompt", stage.isListeningWindowOpen())
    }

    // --- Remaining read-out and lifecycle edges ---

    @Test
    fun `auto read in another alphabet the local voice cannot read stays silent and unread`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setMessagesOfflineVoice(true)
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(msg("\u041F\u0440\u0438\u0432\u0435\u0442"))))
        settle()

        assertEquals("the strip still tells that there is a message", 1, specs.size)
        assertTrue("automatic reading says nothing about it: ${spokenText()}", speech.allTexts().isEmpty())
        assertEquals(1, service.unread(wallNow).single().unreadCount)
        assertTrue(pendingIds().isEmpty())
    }

    @Test
    fun `english forced local cyrillic message becomes the english another alphabet phrase`() {
        settings.setMessagesOfflineVoice(true)
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        val ref = postAndRef(cyrillic)
        bargeIn() // the driver asks for it, over the offer question

        assertTrue(service.readAloud(ref))
        finishSpeaking()

        val spoken = spokenText()
        assertTrue(spoken, spoken.contains("A message in another alphabet. It's on your phone."))
        assertFalse(spoken.contains(cyrillic))
    }

    @Test
    fun `prune link content drops messages older than two hours at the exact boundary`() {
        val old = msg("Old body SENTINEL-OLD", tsMs = BASE_MS)
        val newer = msg("Newer body", tsMs = BASE_MS + 3_600_000L)
        post(thread(messages = listOf(old, newer)))
        val ref = listed().single().ref

        // Exactly two hours old is not "older than" two hours: nothing is pruned yet.
        service.pruneLinkContent(BASE_MS + 2 * 3_600_000L, 2 * 3_600_000L)
        assertEquals(2, service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)!!.size)

        service.pruneLinkContent(BASE_MS + 2 * 3_600_000L + 1L, 2 * 3_600_000L)
        val remaining = service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)!!
        assertEquals("Newer body", remaining.single().text)
    }
}
