package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDeliveryOptions
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import java.util.TimeZone
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P11-T1 inbox on the head unit (plan Sections 4.6.1-4.6.5, AV-16, AV-18): thread states,
 * de-duplication, the last-ignition-off seen rule, AV-16 clearing through the content gate,
 * strip and backlog summary production, group modes, the word-for-word read-out (cleanup,
 * length cap, another-alphabet under the forced local voice), events, the `unread` feed and
 * the `messages_ai_text` policies at the event boundary. The Stage is real over the shared
 * kit fakes; the link, notifier, engine and initiative engine are recording doubles.
 */
abstract class MessagesServiceHarness {

    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    protected val postedFlow = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 64)
    protected val removedFlow = MutableSharedFlow<PhoneMessagesRemoved>(extraBufferCapacity = 64)
    protected val activeFlow = MutableSharedFlow<List<PhoneMessageThread>>(extraBufferCapacity = 64)

    protected val specs: MutableList<StripSpec> = Collections.synchronizedList(mutableListOf())
    protected val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected val submitted: MutableList<Initiative> = Collections.synchronizedList(mutableListOf())
    protected val cancelled: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected val markReadCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected val eventOrigins: MutableList<ContentOrigin> = Collections.synchronizedList(mutableListOf())
    protected val hiddenRefs: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Runs inside the fake engine's `submit`, on the submitting thread. */
    protected var submitHook: ((Initiative) -> Unit)? = null

    protected var wallNow: Long = BASE_MS
    protected lateinit var prefs: FakeSharedPreferences
    protected lateinit var settings: AssistantSettings
    protected lateinit var speech: FakeStageSpeech
    protected lateinit var transcript: RecordingTranscript
    protected lateinit var stage: Stage
    protected lateinit var contentGate: LinkContentGate
    protected lateinit var service: MessagesService

    @Before
    fun setUp() {
        specs.clear()
        events.clear()
        submitted.clear()
        cancelled.clear()
        markReadCalls.clear()
        eventOrigins.clear()
        hiddenRefs.clear()
        submitHook = null
        wallNow = BASE_MS
        prefs = FakeSharedPreferences()
        settings = AssistantSettings(prefs).also { it.setVoiceLanguage(VoiceLanguage.EN) }
        speech = FakeStageSpeech()
        transcript = RecordingTranscript()
        stage = newStage()
        contentGate = LinkContentGate(scope) { wallNow }
        service = newService()
        service.start()
    }

    private fun newStage(): Stage {
        val mono = FakeClock(startMs = 0L)
        return Stage(
            settings = settings,
            speech = speech,
            cardSurface = FakeCardSurface(),
            scheduler = VirtualStageScheduler(mono),
            transcript = transcript,
            clock = mono::nowMs,
            wallClock = { wallNow },
        )
    }

    private fun newService(): MessagesService {
        val linkMessages = mockk<LinkMessagesSource> {
            every { posted } returns postedFlow
            every { removed } returns removedFlow
            every { activeThreads } returns activeFlow
            coEvery { markRead(any()) } answers {
                markReadCalls += firstArg<String>()
                LinkResult.Ok(Unit)
            }
        }
        val notifier = mockk<Notifier> {
            every { show(any()) } answers { specs += firstArg<StripSpec>() }
            every { hideMessageRef(any()) } answers { hiddenRefs += firstArg<String>() }
        }
        val engine = mockk<AssistantEngine> {
            every { recordSurfaceEvent(any()) } answers {
                events += firstArg<ConversationEvent>().text
                eventOrigins += firstArg<ConversationEvent>().origin
            }
        }
        val initiatives = mockk<InitiativeEngine> {
            every { submit(any()) } answers {
                submitted += firstArg<Initiative>()
                submitHook?.invoke(firstArg<Initiative>())
                true
            }
            every { cancel(any(), any()) } answers {
                cancelled += firstArg<String>()
                true
            }
        }
        return MessagesService(
            settings = settings,
            linkMessages = linkMessages,
            notifier = notifier,
            stage = stage,
            contentGate = contentGate,
            engine = Provider { engine },
            initiatives = Provider { initiatives },
            scope = scope,
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource(
                { wallNow },
                { java.time.ZoneId.systemDefault() },
            ),
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Suppress("LongParameterList") // test factory
    protected fun thread(
        threadId: String = "th1",
        sender: String? = "Anna",
        app: String = "whatsapp",
        appLabel: String = "WhatsApp",
        group: Boolean = false,
        title: String = "",
        messages: List<PhoneMessage>,
        canReply: Boolean = true,
        canMarkRead: Boolean = false,
        number: String? = null,
    ): PhoneMessageThread = PhoneMessageThread(
        threadId = threadId,
        app = app,
        appLabel = appLabel,
        group = group,
        title = title,
        messages = messages,
        canReply = canReply,
        canMarkRead = canMarkRead,
        sender = sender?.let { PhoneMessageSender(name = it, number = number) },
    )

    protected fun msg(text: String, from: String = "Anna", tsMs: Long = BASE_MS - 60_000L): PhoneMessage =
        PhoneMessage(tsMs = tsMs, from = from, text = text)

    protected fun post(thread: PhoneMessageThread) {
        check(postedFlow.tryEmit(thread)) { "posted buffer full" }
    }

    protected fun listed() = service.list(EntityStore(), turnId = 1L)

    protected fun awaitListed(count: Int = 1) {
        P2Harness.awaitTrue(deadlineMs = 5_000) { listed().size == count }
    }

    protected fun spokenText(): String = speech.allTexts().joinToString(" ")

    /**
     * MSG-03: [MessagesService] commits played/record/markRead/askReply only from the
     * `onDrained` passed to `Stage.announceMessageReadOutOutcome`, which the real Stage
     * fires when the speech queue drains. [FakeStageSpeech] never drains on its own, so a
     * Play/read-aloud flow must fire the drain on the last handle for the commit to happen.
     */
    protected fun fireDrained() {
        // The engine reports the audio start before the drain; without one nothing was heard.
        val handle = speech.lastHandle()
        handle.spokenTexts().indices.forEach(handle::fireStart)
        handle.fireDrained()
    }
}

/** Inbox, strip, backlog and group-mode tests (plan Sections 4.6.1-4.6.3). */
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

        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.isNotEmpty() }

        val spec = specs.single()
        assertEquals(VisibleStripKind.MESSAGE, spec.kind)
        assertEquals("t1", spec.ref)
        assertEquals("Anna", spec.sender)
        assertEquals("WhatsApp", spec.app)
        assertEquals(2, spec.count)
        assertTrue("the strip must chime by default", spec.chime)
        assertEquals(listOf("new message t1 from Anna on WhatsApp, not played"), events.toList())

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
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }

        post(thread(messages = listOf(first)))
        post(thread(messages = listOf(msg("And another", tsMs = BASE_MS - 30_000L))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 2 }

        assertEquals(2, specs.last().count)
        assertEquals(2, events.count { it.startsWith("new message") })
        assertEquals(2, service.unread(wallNow).single().unreadCount)
    }

    @Test
    fun `dismiss keeps the thread listable as dismissed and out of unread`() {
        post(thread(messages = listOf(msg("Hello"))))
        awaitListed()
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
        awaitListed()
        val ref = listed().single().ref

        check(removedFlow.tryEmit(PhoneMessagesRemoved("th1", PhoneRemovedReason.READ)))
        P2Harness.awaitTrue(deadlineMs = 5_000) { events.any { it.contains("read on the phone") } }
        check(removedFlow.tryEmit(PhoneMessagesRemoved("th1", PhoneRemovedReason.READ)))
        check(removedFlow.tryEmit(PhoneMessagesRemoved("unknown", PhoneRemovedReason.READ)))

        assertEquals("read on phone", listed().single().state)
        assertTrue(service.unread(wallNow).isEmpty())
        assertEquals(1, events.count { it == "message ${ref.value} read on the phone" })
    }

    @Test
    fun `keep expiry drops the thread but its ref stays stable for the conversation`() {
        post(thread(messages = listOf(msg("Hello", tsMs = BASE_MS))))
        awaitListed()
        val ref = listed().single().ref

        wallNow = BASE_MS + 61 * 60_000L
        assertTrue("past the 60 minute keep the thread is gone", listed().isEmpty())

        post(thread(messages = listOf(msg("Back again", tsMs = wallNow))))
        awaitListed()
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
        awaitListed()

        // The thread is listable but seen: no strip, no event, nothing unread.
        assertTrue("no strip for seen messages", specs.isEmpty())
        assertTrue("no event for seen messages: $events", events.isEmpty())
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

        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }
        assertEquals(1, specs.single().count)
        assertEquals(1, events.count { it.startsWith("new message") })
    }

    @Test
    fun `av16 clear through the gate drops the inbox and cancels queued auto read outs`() {
        settings.setMessagesAutoRead(true)
        post(thread(messages = listOf(msg("Read me later"))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { submitted.any { it.readOut != null } }
        val queuedId = submitted.single { it.readOut != null }.id

        contentGate.clearAll()

        assertTrue(listed().isEmpty())
        assertTrue(service.unread(wallNow).isEmpty())
        assertTrue("the queued read-out must be cancelled on clear: $cancelled", cancelled.contains(queuedId))

        // De-duplication keys die with the inbox: the same message is new again.
        post(thread(messages = listOf(msg("Read me later"))))
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size >= 2 }
    }

    // --- Backlog summary at connect ---

    @Test
    fun `active catch up shows one silent summary strip and one backlog event`() {
        check(
            activeFlow.tryEmit(
                listOf(
                    thread(
                        threadId = "th1",
                        messages = listOf(
                            msg("One", tsMs = BASE_MS - 120_000L),
                            msg("Two", tsMs = BASE_MS - 60_000L),
                        ),
                    ),
                    thread(
                        threadId = "th2",
                        sender = "Jan",
                        messages = listOf(msg("Three", from = "Jan", tsMs = BASE_MS - 30_000L)),
                    ),
                ),
            ),
        )

        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }

        val spec = specs.single()
        assertEquals(VisibleStripKind.EARLIER_MESSAGES, spec.kind)
        assertEquals(3, spec.count)
        assertEquals("Anna, Jan", spec.sender)
        assertFalse("the backlog summary never chimes per message", spec.chime)
        assertEquals(
            listOf("while the phone was disconnected: 3 messages (Anna, Jan)"),
            events.toList(),
        )
        assertEquals(2, service.unread(wallNow).size)

        // Play on the summary reads every backlog thread aloud.
        spec.onPlay?.invoke()
        // MSG-03: the backlog threads commit as played only once the read-out drains.
        fireDrained()
        val spoken = spokenText()
        assertTrue(spoken, spoken.contains("One") && spoken.contains("Two"))
        assertTrue(spoken, spoken.contains("Three"))
        assertTrue(service.unread(wallNow).isEmpty())
    }

    @Test
    fun `backlog minutes zero turns the active catch up off entirely`() {
        settings.setMessagesBacklogMin(0)
        check(activeFlow.tryEmit(listOf(thread(messages = listOf(msg("Old one"))))))
        post(thread(threadId = "th2", messages = listOf(msg("Fresh one"))))

        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }
        assertEquals(VisibleStripKind.MESSAGE, specs.single().kind)
        assertEquals(1, listed().size)
        assertEquals("Anna", listed().single().sender)
    }

    // --- Group strip modes ---

    @Test
    fun `group silent mode shows the strip without the chime`() {
        settings.setMessagesGroups(MessagesGroups.SILENT)
        post(
            thread(
                group = true,
                title = "Family",
                sender = null,
                messages = listOf(msg("Dinner on Sunday", from = "Jan")),
            ),
        )

        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.size == 1 }
        assertFalse(specs.single().chime)
        assertEquals("Family", specs.single().sender)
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

        P2Harness.awaitTrue(deadlineMs = 5_000) { events.any { it.startsWith("new message") } }
        assertTrue("ignore mode must not show a strip", specs.isEmpty())
        assertTrue("ignore mode must not queue an auto read", submitted.none { it.readOut != null })
        assertEquals(1, service.unread(wallNow).size)
    }
}

/** Read-out, voice, `messages_ai_text` policies and lifecycle tests (Sections 4.6.4-4.6.9). */
class MessagesServiceReadOutTest : MessagesServiceHarness() {

    // --- Read-out ---

    @Test
    fun `read aloud speaks the framed cleaned text marks played and asks reply`() {
        post(
            thread(
                messages = listOf(
                    msg("Your verification code is 482916. See https://example.com/x now", tsMs = BASE_MS - 60_000L),
                ),
            ),
        )
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))
        // MSG-03: played/record/markRead/askReply commit on drain, not at Play time.
        fireDrained()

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
        assertTrue(
            "with play-marks-read off by default the phone must not be marked read: $markReadCalls",
            markReadCalls.isEmpty(),
        )

        val reply = submitted.single { it.kind == InitiativeKind.MESSAGE_READING && it.readOut == null }
        assertEquals("Reply?", reply.text)
        assertTrue("a template question opens the question window", reply.asksQuestion)
        assertEquals(ref.value, reply.triggerAttributes["ref"])
        assertFalse(
            "the trigger summary must not carry message text or the code: ${reply.triggerText}",
            reply.triggerText.contains("482916") || reply.triggerText.contains("example.com"),
        )
    }

    @Test
    fun `read aloud cuts at the char cap and says the rest is on the phone`() {
        settings.setMessagesReadChars(200)
        // The sentinel sits strictly past the 200-char cap ("start-" is 6 chars), so a
        // correct cut keeps 6 + 194 chars of body and can never speak the tail.
        val text = "start-" + "x".repeat(220) + " UNIQUE-TAIL " + "y".repeat(200)
        post(thread(messages = listOf(msg(text))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertTrue(spoken.take(300), spoken.contains("The rest is on your phone."))
        assertTrue("the kept body is exactly the 200 char prefix: ${spoken.take(60)}", spoken.contains("x".repeat(194)))
        assertFalse("one char past the cap must not be spoken", spoken.contains("x".repeat(195)))
        assertFalse("text past the cap must not be spoken", spoken.contains("UNIQUE-TAIL"))
        assertTrue("spoken stays near the cap plus the frame: ${spoken.length}", spoken.length < 320)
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
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertEquals(1, spoken.split("Jan in Family:").size - 1)
        assertEquals(1, spoken.split("Piet in Family:").size - 1)
        assertTrue(spoken, spoken.contains("First from Jan") && spoken.contains("Second from Jan"))
    }

    @Test
    fun `cyrillic message under the forced local dutch voice becomes the another alphabet phrase`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setMessagesOfflineVoice(true)
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        post(thread(messages = listOf(msg(cyrillic))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertTrue("the another alphabet phrase must be spoken: $spoken", spoken.contains("ander alfabet"))
        assertFalse("the unreadable script must not be handed to the local voice: $spoken", spoken.contains(cyrillic))
    }

    @Test
    fun `cyrillic message under the assistant voice is read as sent`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        // An online assistant voice: the default tts source is the local offline engine,
        // which would (correctly) refuse the Cyrillic script instead - see the forced
        // local test above. Seeding the source models the Gemini assistant voice.
        prefs.seed(AssistantSettings.KEY_TTS_SOURCE, "gemini")
        assertEquals("gemini", settings.ttsSource())
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        post(thread(messages = listOf(msg(cyrillic))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertTrue(spoken, spoken.contains(cyrillic))
        assertFalse(spoken.contains("ander alfabet"))
    }

    @Test
    fun `read aloud that the stage cannot speak marks nothing played and records no event`() {
        speech.enabled = false
        post(thread(messages = listOf(msg("Hello"))))
        awaitListed()
        val ref = listed().single().ref

        assertFalse(service.readAloud(ref))

        assertEquals("not played", listed().single().state)
        assertEquals(1, service.unread(wallNow).single().unreadCount)
        // The new-message event itself says "not played", so match the played event exactly.
        assertFalse(events.any { it == "message ${ref.value} played" })
    }

    @Test
    fun `play marks read on the phone only when the setting is on`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = true, messages = listOf(msg("Hello"))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))
        // MSG-03: mark-read is part of the onDrained commit.
        fireDrained()
        P2Harness.awaitTrue(deadlineMs = 5_000) { markReadCalls.contains("th1") }
    }

    @Test
    fun `play does not mark read on the phone when the thread cannot be marked read`() {
        settings.setMessagesPlayMarksRead(true)
        post(thread(canMarkRead = false, messages = listOf(msg("Hello"))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))
        fireDrained()

        assertEquals("played", listed().single().state)
        assertTrue("canMarkRead false must keep the phone untouched: $markReadCalls", markReadCalls.isEmpty())
    }

    // --- messages_ai_text policies at the event boundary ---

    @Test
    fun `on request policy keeps message text out of events but textMessages returns it masked`() {
        assertEquals(MessagesAiText.ON_REQUEST, settings.messagesAiText())
        post(thread(messages = listOf(msg("SENTINEL-ALPHA code 123456"))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue("events carried text: $events", events.none { it.contains("SENTINEL-ALPHA") })
        val unreadText = service.unread(wallNow).joinToString("\n") { it.toString() }
        assertFalse("the unread feed must carry no message text under on_request: $unreadText", unreadText.contains("SENTINEL-ALPHA"))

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
        post(thread(messages = listOf(msg("SENTINEL-ALPHA code 123456"))))
        awaitListed()

        val line = events.single { it.startsWith("new message") }
        assertTrue(line, line.contains("SENTINEL-ALPHA"))
        assertTrue(line, line.contains("a code"))
        assertFalse("codes stay masked even under always: $line", line.contains("123456"))

        // The played event carries the masked text under always too.
        val ref = listed().single().ref
        assertTrue(service.readAloud(ref))
        // MSG-03: the played event is recorded from the onDrained commit.
        fireDrained()
        val played = events.single { it.startsWith("message ${ref.value} played") }
        assertTrue(played, played.contains("SENTINEL-ALPHA"))
        assertTrue(played, played.contains("a code"))
        assertFalse("codes stay masked in the played event: $played", played.contains("123456"))
    }

    @Test
    fun `short code sender text is masked for the model without a keyword`() {
        post(
            thread(
                sender = null,
                messages = listOf(msg("482916", from = "4829")),
            ),
        )
        awaitListed()
        val ref: EntityRef = listed().single().ref

        val lines = service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)

        assertEquals("a code", lines!!.single().text)
    }

    // --- Request-log privacy (plan Section 6.2: "with request-log assertions") ---

    /** One never-called read tool: TestToolRegistry rejects an empty tool set. */
    private fun runnerFixture(llm: ScriptedLlm): RunnerFixture =
        RunnerFixture(tools = listOf(fakeTool("noop")), llm = llm)

    /**
     * Runs one voice turn over a [RunnerFixture] whose conversation already holds the
     * service events captured so far, and returns every string the model request carried.
     * This is the exact assembly [com.bydmate.app.assistant.core.TurnRunner] performs:
     * events drain into `<events>` (the `<context unread>` seam is pinned separately below).
     */
    private suspend fun requestTextAfterTurn(llm: ScriptedLlm): String {
        val fixture = runnerFixture(llm)
        fixture.store.acquire().recordEvents(events.map { ConversationEvent.of(it, wallNow) })
        fixture.runner.run(TurnInput.voice("Any messages?"))
        return llm.requests.flatMap { it.messages }.joinToString("\n") { message ->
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
        post(thread(messages = listOf(msg("SENTINEL-ALPHA code 123456"))))
        awaitListed()
        val llm = ScriptedLlm()
        llm.enqueueText("Two from Anna.")
        val request = requestTextAfterTurn(llm)

        assertTrue("the event line itself reaches the request: $request", request.contains("new message t1 from Anna on WhatsApp, not played"))
        assertFalse("on_request must keep the text out of the llm request", request.contains("SENTINEL-ALPHA"))
        assertFalse(request.contains("123456"))
    }

    @Test
    fun `always policy sends the masked text to the llm request`() = runTest {
        settings.setMessagesAiText(MessagesAiText.ALWAYS)
        post(thread(messages = listOf(msg("SENTINEL-ALPHA code 123456"))))
        awaitListed()
        val llm = ScriptedLlm()
        llm.enqueueText("Two from Anna.")
        val request = requestTextAfterTurn(llm)

        assertTrue("always must put the masked text into the llm request: $request", request.contains("SENTINEL-ALPHA"))
        assertTrue(request.contains("a code"))
        assertFalse("codes stay masked in the request even under always", request.contains("123456"))
    }

    @Test
    fun `never policy sends no message text to the llm request`() = runTest {
        settings.setMessagesAiText(MessagesAiText.NEVER)
        post(thread(messages = listOf(msg("SENTINEL-ALPHA code 123456"))))
        awaitListed()
        val llm = ScriptedLlm()
        llm.enqueueText("Two from Anna.")
        val request = requestTextAfterTurn(llm)

        assertTrue(request.contains("new message t1 from Anna on WhatsApp, not played"))
        assertFalse("never must keep the text out of the llm request", request.contains("SENTINEL-ALPHA"))
    }

    @Test
    fun `unread context names ref sender and count but never the message text`() {
        post(thread(messages = listOf(msg("SENTINEL-ALPHA secret body"))))
        awaitListed()
        val assembler = ContextAssembler(
            settings = settings,
            unreadThreads = UnreadThreadsSource { now -> service.unread(now) },
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(
                { wallNow },
                java.time.ZoneId.of(TimeZone.getTimeZone("UTC").id),
            ),
        )

        val turn = assembler.turnMessage(TurnInput.voice("Any messages?").driverInput(), nowMs = wallNow)

        assertTrue("the unread attribute must name the thread: $turn", turn.contains("unread=\"t1 Anna (WhatsApp, 1)\""))
        assertFalse("the unread attribute must never carry message text: $turn", turn.contains("SENTINEL-ALPHA"))
    }

    // --- Reply? SYSTEM turn delivery (plan Section 6.2) ---

    @Test
    fun `reply prompt delivers as a template system turn with a question window and no model call`() = runTest {
        post(thread(messages = listOf(msg("SENTINEL-ALPHA code 123456"))))
        awaitListed()
        val ref = listed().single().ref
        assertTrue(service.readAloud(ref))
        // MSG-03: askReply is part of the onDrained commit.
        fireDrained()
        val reply = submitted.single { it.kind == InitiativeKind.MESSAGE_READING && it.readOut == null }
        assertEquals(ref.value, reply.triggerAttributes["ref"])

        val llm = ScriptedLlm()
        val fixture = runnerFixture(llm)
        val deliverer = SystemTurnDeliverer(fixture.engine, stage)
        val trace = TurnTrace(ActionOrigin.SYSTEM) { wallNow }

        val result = deliverer.deliver(reply, trace, InitiativeDeliveryOptions())

        assertTrue("the stage must accept the template turn", result.delivered)
        assertTrue("a template turn makes no model call: ${llm.requests}", llm.requests.isEmpty())
        val history = fixture.store.current()!!.history
        val trigger = history.filterIsInstance<LlmMessage.User>().single { it.content.contains("<system_trigger") }.content
        assertTrue(
            "the recorded trigger is the message_played system turn: $trigger",
            trigger.contains("<system_trigger kind=\"message_played\" ref=\"t1\">"),
        )
        assertFalse("the trigger must not carry message text or the code: $trigger", trigger.contains("SENTINEL-ALPHA") || trigger.contains("123456"))
        val spoken = history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Reply?", spoken.content)
        assertTrue("the reply prompt is recorded as spoken", spoken.spoken)
        assertTrue("the stage speaks the reply prompt", speech.allTexts().any { it == "Reply?" })

        // The same turn input carries the QUESTION listening hint the Stage turns into
        // the 15 s question window (QUESTION_LISTEN_MS; window mechanics are StageTest's).
        val secondFixture = runnerFixture(llm)
        val output = secondFixture.runner.run(reply.toTurnInput())
        assertEquals(ListeningHint.QUESTION, output.listening)
        assertTrue("still no model call for the template turn", llm.requests.isEmpty())
    }

    // --- Remaining read-out and lifecycle edges ---

    @Test
    fun `auto read is not queued when the read out would be the another alphabet phrase`() {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setMessagesOfflineVoice(true)
        settings.setMessagesAutoRead(true)
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        post(thread(messages = listOf(msg(cyrillic))))

        // The strip appearing proves ingestion completed the notify path, which is where
        // the auto-read decision is made synchronously.
        P2Harness.awaitTrue(deadlineMs = 5_000) { specs.isNotEmpty() }
        assertTrue("another alphabet text must never queue an auto read: $submitted", submitted.none { it.readOut != null })
    }

    @Test
    fun `english forced local cyrillic message becomes the english another alphabet phrase`() {
        settings.setMessagesOfflineVoice(true)
        val cyrillic = "\u041F\u0440\u0438\u0432\u0435\u0442"
        post(thread(messages = listOf(msg(cyrillic))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertTrue("the english another alphabet phrase must be spoken: $spoken", spoken.contains("A message in another alphabet. It's on your phone."))
        assertFalse(spoken.contains(cyrillic))
    }

    @Test
    fun `read aloud cuts at the default 400 char cap`() {
        val text = "x".repeat(430) + " UNIQUE-TAIL-400 " + "y".repeat(50)
        post(thread(messages = listOf(msg(text))))
        awaitListed()
        val ref = listed().single().ref

        assertTrue(service.readAloud(ref))

        val spoken = spokenText()
        assertTrue("the default cap keeps 400 chars of body: ${spoken.take(80)}", spoken.contains("x".repeat(400)))
        assertFalse("one char past the default cap must not be spoken", spoken.contains("x".repeat(401)))
        assertFalse(spoken.contains("UNIQUE-TAIL-400"))
        assertTrue(spoken.contains("The rest is on your phone."))
    }

    @Test
    fun `prune link content drops messages older than two hours at the exact boundary`() {
        val old = msg("Old body SENTINEL-OLD", tsMs = BASE_MS)
        val newer = msg("Newer body", tsMs = BASE_MS + 3_600_000L)
        post(thread(messages = listOf(old, newer)))
        awaitListed()
        val ref = listed().single().ref

        // Exactly two hours old is not "older than" two hours: nothing is pruned yet.
        service.pruneLinkContent(BASE_MS + 2 * 3_600_000L, 2 * 3_600_000L)
        assertEquals(2, service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)!!.size)

        // One millisecond later the old message and its de-duplication key are gone.
        service.pruneLinkContent(BASE_MS + 2 * 3_600_000L + 1L, 2 * 3_600_000L)
        val remaining = service.textMessages(ref, VoiceLanguage.EN, maskCodes = true)!!
        assertEquals(1, remaining.size)
        assertEquals("Newer body", remaining.single().text)
    }
}

private const val BASE_MS: Long = 1_785_000_000_000L
