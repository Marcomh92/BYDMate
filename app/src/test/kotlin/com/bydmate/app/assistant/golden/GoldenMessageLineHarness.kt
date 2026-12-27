package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.messages.MessageProposalHandler
import com.bydmate.app.assistant.capabilities.messages.MessagesTool
import com.bydmate.app.assistant.capabilities.messages.SendMessageTool
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.fakeWriteRunner
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.stage.CallDialer
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ListeningOutputSink
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.stage.StageTimer
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.assistant.voice.SessionOpenResult
import com.bydmate.app.assistant.voice.VoiceSessionPort
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMediaResult
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.phonelink.PhoneSendStatus
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripHost
import com.bydmate.app.ui.assistant.strip.StripTapListener
import com.bydmate.app.ui.assistant.strip.StripView
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceRecording
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.TimeZone
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/**
 * End-to-end wire of the message queue: the real MessagesService, Notifier, Stage, voice bridge,
 * turn engine and initiative engine (with the hold inputs production wires), over a fake
 * speaker, microphone and phone. Everything runs on one virtual clock. [timeline] records what
 * the driver hears and sees, in order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("TooManyFunctions", "LargeClass") // one wiring plus the driver's and the phone's actions
class GoldenMessageLineHarness(configure: (AssistantSettings) -> Unit = {}) {
    private val tasks = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(tasks)
    val scope = CoroutineScope(SupervisorJob() + dispatcher)

    val mono = FakeClock(startMs = 0L)
    val wall = FakeClock(startMs = WALL_T0)
    private val timers = VirtualStageScheduler(mono)
    private val prefs = FakeSharedPreferences()
    val settings = AssistantSettings(prefs)
    val llm = ScriptedLlm()
    val phrases = PhraseCatalog()

    /** What the driver hears and sees, one entry per event: `say`, `recording`, `chime`, `strip`... */
    val timeline = mutableListOf<String>()

    /** Text of every queue that was not forced to the local voice. */
    val spokenOnline = mutableListOf<String>()

    private fun note(entry: String) {
        timeline += entry
    }

    private inner class Speaker : StageSpeech {
        private var current: Handle? = null

        val isAudible: Boolean get() = current?.isDone == false

        override fun start(listener: SpeechEventListener): SpeechQueueHandle? = open(listener, local = false)

        override fun startReadOut(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle? =
            open(listener, local)

        private fun open(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle? {
            // The production sink gives no queue while speech is switched off.
            if (!settings.ttsEnabled()) return null
            current?.takeIf { !it.isDone }?.cut()
            return Handle(listener, local).also { current = it }
        }

        override fun stop() {
            current?.cut()
        }

        inner class Handle(private val listener: SpeechEventListener, private val local: Boolean) : SpeechQueueHandle {
            private val messages = mutableListOf<Pair<String, Long>>()
            private var open = StringBuilder()
            private var recording = false
            private val pending = mutableListOf<StageTimer>()
            var isDone = false
                private set

            override fun enqueue(text: String): Boolean {
                if (isDone) return false
                if (!local) spokenOnline += text
                open.append(text)
                return true
            }

            override fun enqueueRecording(recording: VoiceRecording): Boolean {
                this.recording = true
                return !isDone
            }

            override fun endMessage() {
                if (recording) {
                    messages += RECORDING to RECORDING_MS
                } else if (open.isNotEmpty()) {
                    messages += open.toString() to maxOf(MIN_SPEECH_MS, open.length * MS_PER_CHAR)
                }
                recording = false
                open = StringBuilder()
            }

            override fun finish() {
                endMessage()
                var at = 0L
                messages.forEachIndexed { index, (text, duration) ->
                    pending += timers.schedule(at) {
                        note(if (text == RECORDING) RECORDING else "say: $text")
                        listener.onMessageAudioStart(index)
                    }
                    at += duration
                    pending += timers.schedule(at) { listener.onMessageAudioEnd(index) }
                }
                pending += timers.schedule(at) {
                    isDone = true
                    listener.onDrained()
                }
            }

            fun cut() {
                if (isDone) return
                isDone = true
                pending.forEach { it.cancel() }
                note("cut")
            }
        }
    }

    private val speaker = Speaker()

    private inner class Microphone : VoiceSessionPort {
        override val utterances = MutableSharedFlow<String>(extraBufferCapacity = 64)
        override val sessionEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
        override val bargeIns = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
        override val driverSpeaking = MutableStateFlow(false)
        override var isSessionOpen = false
            private set

        override fun openSession(mode: ListeningMode, windowMs: Long): SessionOpenResult {
            open()
            return SessionOpenResult.OPENED
        }

        override fun applyListening(output: ListeningOutput) {
            if (output == ListeningOutput.Close) close()
        }

        fun open() {
            if (!isSessionOpen) note("mic open")
            isSessionOpen = true
        }

        fun close() {
            if (!isSessionOpen) return
            isSessionOpen = false
            note("mic closed")
            // Production reports the end of the session asynchronously.
            timers.schedule(0L) { sessionEnded.tryEmit(Unit) }
        }
    }

    private val mic = Microphone()
    val isMicOpen: Boolean get() = mic.isSessionOpen

    private var bridgeRef: AssistantVoiceBridge? = null
    var isCallActive = false
        private set
    var isNavPromptPlaying = false
    var isReversing = false
    private var isCarOff = false

    val surface = FakeCardSurface()

    /** Every content change of a card on screen, in order. */
    val updatedCards = mutableListOf<CardSpec>()
    private val cards = object : CardSurface by surface {
        override fun updateCard(card: CardSpec) {
            updatedCards += card
        }
    }
    val transcript = RecordingTranscript()

    val stage = Stage(
        settings = settings,
        speech = speaker,
        cardSurface = cards,
        scheduler = timers,
        transcript = transcript,
        listeningOutput = object : ListeningOutputSink {
            override fun onListeningOutput(output: ListeningOutput) {
                bridgeRef?.applyListening(output)
            }
        },
        callDialer = CallDialer { },
        onSurfaceEvent = { event -> bridgeRef?.onSurfaceEvent(event) },
        onReplyPresented = { event -> bridgeRef?.onReplyPresented(event) },
        liveContext = LiveContextProvider.Empty,
        clock = mono::nowMs,
        wallClock = wall::nowMs,
        callActive = { isCallActive },
    )

    private inner class Strips : StripHost {
        override var listener: StripTapListener? = null
        var current: StripView? = null

        override fun dispatch(action: Runnable) = action.run()

        override fun show(view: StripView, onResult: (Boolean) -> Unit) {
            val previous = current
            if (previous?.presentationId != view.presentationId) {
                note("strip: ${view.sender} (${view.count})")
            }
            current = view
            onResult(true)
        }

        override fun hide() {
            if (current != null) note("strip hidden")
            current = null
        }
    }

    private val strips = Strips()

    private val notifier = Notifier(
        host = strips,
        gate = stage.stripGate,
        scheduler = timers,
        chime = { note("chime") },
        clock = mono::nowMs,
        isCarOff = { isCarOff },
    )

    // --- Phone ---

    private val posted = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 64)
    private val removed = MutableSharedFlow<PhoneMessagesRemoved>(extraBufferCapacity = 64)
    private val active = MutableSharedFlow<List<PhoneMessageThread>>(extraBufferCapacity = 64)

    /** Answers of `messages.media` by media id, used in order; the last one repeats. */
    val media = HashMap<String, MutableList<PhoneMediaResult>>()
    val mediaRequests = mutableListOf<String>()
    val markedRead = mutableListOf<String>()

    /** Replies that reached the phone, as thread id to text. */
    val replies = mutableListOf<Pair<String, String>>()

    private val linkMessages: LinkMessagesSource = mockk {
        every { posted } returns this@GoldenMessageLineHarness.posted
        every { removed } returns this@GoldenMessageLineHarness.removed
        every { activeThreads } returns active
        every { sessionReady } returns MutableSharedFlow<Unit>()
        coEvery { media(any()) } answers {
            val id = firstArg<String>()
            mediaRequests += id
            val answers = this@GoldenMessageLineHarness.media[id] ?: error("no media scripted for $id")
            if (answers.size > 1) answers.removeAt(0) else answers.first()
        }
        coEvery { markRead(any()) } answers {
            val threadId = firstArg<String>()
            markedRead += threadId
            // The phone drops the notification it was told to mark read, a moment later.
            phoneRemoves(threadId, PhoneRemovedReason.READ)
            LinkResult.Ok(Unit)
        }
        coEvery { reply(any(), any(), any()) } answers {
            val threadId = secondArg<String>()
            replies += threadId to thirdArg<String>()
            phoneRemoves(threadId, PhoneRemovedReason.REPLIED)
            LinkResult.Ok(PhoneSendStatus.SENT)
        }
    }

    private lateinit var engine: AssistantEngine
    private lateinit var initiatives: InitiativeEngine

    val service = MessagesService(
        settings = settings,
        linkMessages = linkMessages,
        notifier = notifier,
        stage = stage,
        contentGate = LinkContentGate(scope, wall::nowMs),
        engine = Provider { engine },
        initiatives = Provider { initiatives },
        scope = scope,
        phoneTime = FakePhoneTimeSource(wall::nowMs, { java.time.ZoneId.of("UTC") }),
        registerAnswers = { answers -> bridgeRef!!.setMessageAnswers(answers) },
        withdrawQuestion = { bridgeRef!!.withdrawMessageQuestion() },
        elapsedMs = mono::nowMs,
    )

    private val ports = FakePorts()

    private val assembler = ContextAssembler(
        settings = settings,
        earlierToday = EarlierTodayStore(prefs, clock = wall::nowMs, timeZone = UTC),
        screenState = stage,
        powertrainProvider = { Powertrain.ELECTRIC },
        carPassportProvider = { "" },
        phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, UTC),
        unreadThreads = service,
    )

    private val capabilities = CapabilityAvailability(calendar = true, messages = true, linkCalls = true)

    private var conversations = 0
    private val store = ConversationStore(
        settings = settings,
        screenState = stage,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = wall::nowMs, timeZone = UTC),
        clock = mono::nowMs,
        wallClock = wall::nowMs,
        idGenerator = { "conv-${++conversations}" },
        resolveCapabilities = { capabilities },
        onSessionStart = { registry.updateAvailability(it) },
    )

    private val ownTools: List<Tool> = listOf(
        MessagesTool(messages = service, settings = settings),
        SendMessageTool(
            messages = service,
            linkMessages = linkMessages,
            linkContacts = mockk<LinkContactsSource>(relaxed = true),
            settings = settings,
        ),
        ConfirmTool(
            fakeWriteRunner(
                ProposalHandlers(
                    setOf(
                        MessageProposalHandler(
                            messages = service,
                            linkMessages = linkMessages,
                            linkSms = mockk<LinkSmsSource>(),
                            settings = settings,
                            stage = stage,
                            engine = Provider { engine },
                        ),
                    ),
                ),
                settings = settings,
                stage = stage,
                engine = Lazy { engine },
                bridge = Lazy { bridgeRef!! },
                scope = scope,
                io = dispatcher,
            ),
        ),
    )

    private val tools: List<Tool> =
        realTools(ports, settings = settings, stage = stage)
            .filterNot { real -> ownTools.any { it.name == real.name } } + ownTools
    private val registry = TestToolRegistry.build(tools)

    private val turnRunner = TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = TestToolRegistry.executor(registry, clock = mono),
        settings = settings,
        clock = mono::nowMs,
        wallClock = wall::nowMs,
        visibleCardCloser = stage,
    )

    val bridge: AssistantVoiceBridge
    private val signals = FakeCarSignals().apply { powered(0L) }

    init {
        settings.setVoiceLanguage(VoiceLanguage.EN)
        prefs.edit().putBoolean(SettingsRepository.KEY_TTS_ENABLED, true).apply()
        configure(settings)
        engine = AssistantEngine(turnRunner)
        bridge = AssistantVoiceBridge(
            engine = engine,
            stage = stage,
            store = store,
            confirmationCards = ConfirmationCardFactory(),
            settings = settings,
            scope = scope,
        )
        bridgeRef = bridge
        val deliverer = SystemTurnDeliverer(engine = engine, stage = stage, voiceBridge = bridge)
        initiatives = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM) { mono.nowMs() },
            clock = wall::nowMs,
            elapsedClock = mono::nowMs,
            // The hold inputs of AssistantV3InitiativeModule.
            holdInputs = {
                val kind = stage.visibleCard()?.kind
                InitiativeHoldInputs(
                    voiceSessionActive = mic.isSessionOpen || mic.driverSpeaking.value ||
                        stage.isSpeaking() || deliverer.isDriverTurnRunning,
                    callActive = isCallActive,
                    navigationPromptPlaying = isNavPromptPlaying,
                    reverseGear = isReversing,
                    listOrConfirmationVisible = kind == VisibleCardKind.LIST || kind == VisibleCardKind.CONFIRMATION,
                )
            },
            signals = signals,
        )
        stage.addQuestionUnavailableListener { initiatives.onQuestionListenUnavailable() }
        stage.addQuestionWindowClosedListener { initiatives.onQuestionWindowClosed() }
        scope.launch { mic.utterances.collect { initiatives.clearOpenQuestion() } }
        registry.updateAvailability(capabilities)
        bridge.attachSession(mic)
        initiatives.start(scope)
        service.start()
    }

    val initiativeEngine: InitiativeEngine get() = initiatives

    // --- Time ---

    fun advance(ms: Long) {
        var left = ms
        while (left > 0L) {
            val step = minOf(left, STEP_MS)
            mono.advance(step)
            wall.advance(step)
            timers.runDue()
            tasks.advanceTimeBy(step)
            tasks.runCurrent()
            timers.runDue()
            stopSilentSession(step)
            left -= step
        }
    }

    private var silentMs = 0L

    /** VoiceController ends a session without a listening window after 30 s of silence. */
    private fun stopSilentSession(step: Long) {
        val isSilent = mic.isSessionOpen && !mic.driverSpeaking.value && !speaker.isAudible &&
            !stage.isListeningWindowOpen()
        silentMs = if (isSilent) silentMs + step else 0L
        if (silentMs >= SILENCE_AUTOSTOP_MS) mic.close()
    }

    /** Lets time pass until [condition] holds; fails with the timeline after [limitMs]. */
    fun awaitThat(what: String, limitMs: Long = 90_000L, condition: () -> Boolean) {
        var waited = 0L
        while (!condition()) {
            if (waited >= limitMs) fail("$what did not happen within ${limitMs}ms:\n${dump()}")
            advance(STEP_MS)
            waited += STEP_MS
        }
    }

    fun dump(): String = timeline.joinToString("\n") { "  $it" }

    // --- The driver ---

    val spoken: List<String>
        get() = timeline.filter { it.startsWith("say: ") || it == RECORDING }.map { it.removePrefix("say: ") }

    fun heardCount(fragment: String): Int = spoken.count { fragment in it }

    fun awaitSpoken(fragment: String, times: Int = 1, limitMs: Long = 90_000L) {
        awaitThat("\"$fragment\" (x$times) being spoken", limitMs) { heardCount(fragment) >= times }
    }

    /** Waits until the speaker is silent. */
    fun awaitSilence() {
        awaitThat("the speaker falling silent") { !speaker.isAudible }
    }

    /** Waits until the question [fragment] was spoken to the end and the microphone listens. */
    fun awaitQuestion(fragment: String, times: Int = 1) {
        awaitSpoken(fragment, times)
        awaitSilence()
        advance(STEP_MS)
        assertTrue("the microphone listens after \"$fragment\":\n${dump()}", mic.isSessionOpen)
    }

    /**
     * The push-to-talk button, as VoiceController handles it: over audible speech it cuts the
     * speech and listens; on a silent open session it ends the session; else it opens one.
     */
    fun pressTalk() {
        when {
            speaker.isAudible -> {
                mic.bargeIns.tryEmit(Unit)
                mic.open()
            }
            mic.isSessionOpen -> mic.close()
            else -> mic.open()
        }
        tasks.runCurrent()
        advance(STEP_MS)
    }

    /** The driver wants to say something: presses until the assistant listens. */
    fun startTalking() {
        if (speaker.isAudible || !mic.isSessionOpen) pressTalk()
    }

    /** The driver answers into an open microphone. */
    fun say(text: String) {
        assertTrue("the microphone is closed, \"$text\" is not heard:\n${dump()}", mic.isSessionOpen)
        mic.driverSpeaking.value = true
        advance(500L)
        mic.driverSpeaking.value = false
        note("driver: $text")
        check(mic.utterances.tryEmit(text))
        tasks.runCurrent()
        advance(STEP_MS)
    }

    /** Half a second of noise the recognizer takes for speech. */
    fun noise() {
        mic.driverSpeaking.value = true
        advance(500L)
        mic.driverSpeaking.value = false
        tasks.runCurrent()
    }

    fun switchSpeechOff() {
        prefs.edit().putBoolean(SettingsRepository.KEY_TTS_ENABLED, false).apply()
    }

    /** True while a notification strip is on screen. */
    val strip: String? get() = strips.current?.sender

    fun tapPlay() {
        strips.listener!!.onPlayTapped()
        advance(STEP_MS)
    }

    /** The text drawn on the strip on screen, or null. */
    val stripText: String? get() = strips.current?.text?.value

    fun tapMute(scope: MuteScope, duration: MuteDuration) {
        strips.listener!!.onMuteTapped(strips.current!!.presentationId, scope, duration)
        advance(STEP_MS)
    }

    fun tapClose() {
        strips.listener!!.onCloseTapped()
        advance(STEP_MS)
    }

    /** A typed request or a card tap: a turn without a voice session. */
    fun typeRequest(text: String) {
        note("driver types: $text")
        bridge.startTapTurn(TurnInput.typed(text))
        tasks.runCurrent()
        advance(STEP_MS)
    }

    fun startCall() {
        isCallActive = true
        note("call started")
        bridge.stopForCall()
        advance(STEP_MS)
    }

    fun endCall() {
        isCallActive = false
        note("call ended")
        stage.onCallEnded()
        advance(STEP_MS)
    }

    fun switchOff() {
        note("ignition off")
        isCarOff = true
        initiatives.onSignalEvent(com.bydmate.app.assistant.signals.CarSignalEvent.Off(mono.nowMs()))
        service.clearLinkContent()
        advance(STEP_MS)
    }

    // --- The phone ---

    private var sentAt = WALL_T0 - 60_000L

    fun thread(
        sender: String,
        texts: List<String>,
        group: String? = null,
        attachment: PhoneMedia? = null,
    ): PhoneMessageThread = PhoneMessageThread(
        threadId = (group ?: sender).lowercase(),
        app = "whatsapp",
        appLabel = "WhatsApp",
        group = group != null,
        title = group.orEmpty(),
        messages = texts.map { PhoneMessage(tsMs = ++sentAt, from = sender, text = it, media = attachment) },
        canReply = true,
        canMarkRead = true,
        sender = if (group == null) PhoneMessageSender(name = sender) else null,
    )

    /** A new message on the phone. */
    fun receive(
        sender: String,
        text: String,
        group: String? = null,
        attachment: PhoneMedia? = null,
    ) {
        check(posted.tryEmit(thread(sender, listOf(text), group, attachment)))
        tasks.runCurrent()
        advance(STEP_MS)
    }

    /** The unread chats the phone reports right after connecting. */
    fun connectWithUnread(threads: List<PhoneMessageThread>) {
        check(active.tryEmit(threads))
        tasks.runCurrent()
        advance(STEP_MS)
    }

    fun phoneRemoves(threadId: String, reason: PhoneRemovedReason) {
        timers.schedule(200L) { removed.tryEmit(PhoneMessagesRemoved(threadId, reason)) }
    }

    // --- The screen ---

    fun messageCard(): MessageCard? {
        val gone = surface.hidden.map { it.first }.toSet()
        return surface.shownCards.filterIsInstance<MessageCard>().lastOrNull { it.id !in gone }
    }

    /** Every chat with unread messages; `<context unread>` would hide all but the floor chat. */
    fun unreadSenders(): List<String> =
        service.list(EntityStore(), turnId = 1L).filter { it.unreadCount > 0 }.map { it.sender }.sorted()

    fun requestText(): String = llmRequestText(llm)

    fun close() {
        scope.cancel()
    }

    companion object {
        const val RECORDING = "<voice message>"
        const val WALL_T0 = 1_797_000_000_000L
        private const val STEP_MS = 100L
        private const val SILENCE_AUTOSTOP_MS = 30_000L
        private const val MS_PER_CHAR = 50L
        private const val MIN_SPEECH_MS = 1_500L
        private const val RECORDING_MS = 4_000L
        private val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    }
}
