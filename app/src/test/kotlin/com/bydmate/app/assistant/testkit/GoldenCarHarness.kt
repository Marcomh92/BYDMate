package com.bydmate.app.assistant.testkit

import android.content.Context
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.capabilities.calendar.CalendarChangeTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.CalendarTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteHandler
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteStore
import com.bydmate.app.assistant.capabilities.messages.MessageProposalHandler
import com.bydmate.app.assistant.capabilities.messages.MessagesTool
import com.bydmate.app.assistant.capabilities.messages.SendMessageTool
import com.bydmate.app.assistant.capabilities.phone.CallHistoryTool
import com.bydmate.app.assistant.capabilities.reminders.ReminderPlaceResolver
import com.bydmate.app.assistant.capabilities.reminders.ReminderProposalHandler
import com.bydmate.app.assistant.capabilities.reminders.ReminderTool
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.cards.CardAvailability
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.EntityDetailUpgrader
import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.SessionTranscriptStore
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.FakeToolPorts
import com.bydmate.app.assistant.fakes.fakeCoreTools
import com.bydmate.app.assistant.fakes.fakeWriteRunner
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import com.bydmate.app.assistant.ports.PhoneLinkStatePort
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.services.BeQuietSink
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.services.CallEventSink
import com.bydmate.app.assistant.services.CallHistoryService
import com.bydmate.app.assistant.services.IncomingCallAnnouncer
import com.bydmate.app.assistant.services.LinkCalendarPort
import com.bydmate.app.assistant.services.LinkCallControlGateway
import com.bydmate.app.assistant.services.LinkCallLogGateway
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.services.PbapCallHistoryRead
import com.bydmate.app.assistant.services.PbapCallHistorySource
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.stage.CallDialer
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ListeningOutputSink
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.phonelink.FakePhoneServer
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCallType
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** Zone of the golden car scenarios (plan Section 5). */
val CAR_ZONE: ZoneId = ZoneId.of("Europe/Amsterdam")

/** Epoch ms of [day] December 2026, [hour]:[minute] in [CAR_ZONE]. */
fun carAt(day: Int, hour: Int, minute: Int = 0): Long =
    ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, CAR_ZONE).toInstant().toEpochMilli()

/** Friday 18 December 2026, 08:41 Europe/Amsterdam. */
val CAR_NOW_MS: Long = carAt(18, 8, 41)

/**
 * [StageSpeech] whose audio timeline runs to completion inside the calls: audio starts on
 * `enqueue`, ends on `endMessage`/`finish` and the queue drains on `finish`, so question and
 * confirmation windows open without a manual timeline.
 */
class GoldenAutoSpeech : StageSpeech {
    val heard: MutableList<String> = CopyOnWriteArrayList()

    override fun start(listener: SpeechEventListener): SpeechQueueHandle = handle(listener)

    override fun startReadOut(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle =
        handle(listener)

    override fun stop() = Unit

    fun said(part: String): Boolean = heard.any { it.contains(part) }

    private fun handle(listener: SpeechEventListener): SpeechQueueHandle = object : SpeechQueueHandle {
        private var currentId = 0
        private var started = false

        override fun enqueue(text: String): Boolean {
            heard += text
            if (!started) {
                started = true
                listener.onMessageAudioStart(currentId)
            }
            return true
        }

        override fun endMessage() {
            if (started) {
                listener.onMessageAudioEnd(currentId)
                currentId++
                started = false
            }
        }

        override fun finish() {
            if (started) {
                listener.onMessageAudioEnd(currentId)
                started = false
            }
            listener.onDrained()
        }
    }
}

/**
 * The whole car over a real phone-link session: [FakePhoneServer] is the phone,
 * [ScriptedLlm] is the only fake brain, and the voice bridge, Stage, initiative engine, turn
 * runner, safety gate, link sources and phone services are the production classes, wired as
 * the Hilt modules wire them. Faked at the edges only: speech output, card window, strip
 * window ([Notifier]), dialer, car signals and the v2 car ports.
 *
 * [context] installs the call stack (call state, call control, incoming-call announcer), which
 * needs an Android context (Robolectric).
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class GoldenCarHarness(
    val llm: ScriptedLlm = ScriptedLlm(),
    context: Context? = null,
    configure: AssistantSettings.() -> Unit = {},
) {
    val link: GoldenLinkSessionHarness = GoldenLinkSessionHarness(
        nowMs = CAR_NOW_MS,
        status = FakePhoneServer.allReadyStatus().copy(nowMs = CAR_NOW_MS, tz = CAR_ZONE.id),
    )

    val mono = FakeClock(startMs = 0L)
    val wall = FakeClock(startMs = CAR_NOW_MS)
    private val prefs = FakeSharedPreferences()
    val settings: AssistantSettings = AssistantSettings(prefs).apply {
        // Spoken output on: read-outs and message questions are only spoken then.
        prefs.edit().putBoolean(com.bydmate.app.data.repository.SettingsRepository.KEY_TTS_ENABLED, true).apply()
        setVoiceLanguage(VoiceLanguage.EN)
        setMessagesEnabled(true)
        setLinkUseMessages(true)
        setLinkUseCalendar(true)
        setLinkUseCalls(true)
        configure()
    }

    val ports = FakePorts()
    val scheduler = VirtualStageScheduler(mono)
    val speech = GoldenAutoSpeech()
    val surface = FakeCardSurface()
    val transcript = RecordingTranscript()
    val port = FakeVoiceSessionPort()
    val dials: MutableList<DialRequest> = CopyOnWriteArrayList()
    val strips: MutableList<StripSpec> = CopyOnWriteArrayList()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var bridgeRef: AssistantVoiceBridge? = null
    private var callControlRef: CallControlService? = null

    val stage: Stage = Stage(
        settings = settings,
        speech = speech,
        cardSurface = surface,
        scheduler = scheduler,
        transcript = transcript,
        listeningOutput = object : ListeningOutputSink {
            override fun onListeningOutput(output: ListeningOutput) {
                bridgeRef?.applyListening(output)
            }
        },
        callDialer = CallDialer { request -> dials += request },
        onSurfaceEvent = { event -> bridgeRef?.onSurfaceEvent(event) },
        onReplyPresented = { event -> bridgeRef?.onReplyPresented(event) },
        liveContext = LiveContextProvider.Empty,
        clock = mono::nowMs,
        wallClock = wall::nowMs,
    )

    private val gate = LinkContentGate(scope, wall::nowMs, mono::nowMs)
    private val phoneContent = PhoneContentAccess(settings, PhoneContentEvictionPort { kind -> gate.clearKind(kind) })
    private val phoneTime = FakePhoneTimeSource.of(wall, CAR_ZONE)
    private val notifier: Notifier = mockk(relaxed = true) {
        every { show(any()) } answers {
            strips += firstArg<StripSpec>()
        }
    }

    private val calendarPort = LinkCalendarPort(link.calendarSource)
    private val calendarCache = LinkCalendarCache(
        link.calendarSource,
        link.bus,
        link.clockSync,
        gate,
        scope,
        link.client.state,
        monotonicMs = mono::nowMs,
        wallClock = wall::nowMs,
        phoneContent = phoneContent,
    )
    val calendarService = CalendarService(
        calendarPort,
        calendarCache,
        settings,
        phoneTime,
        gate,
        CalendarLeaveByResolver(settings, ports.savedPlaces, ports.memory, ports.travelTime, { null }, wall::nowMs),
        scope = scope,
        phoneContent = phoneContent,
    )

    val messages = MessagesService(
        settings,
        link.messagesSource,
        notifier,
        stage,
        gate,
        Provider { engine },
        Provider { initiative },
        scope,
        phoneTime,
        phoneContent,
        // The wiring of AssistantV3MessagesModule: yes/no answers go to the message queue.
        registerAnswers = { answers -> bridge.setMessageAnswers(answers) },
        withdrawQuestion = { bridge.withdrawMessageQuestion() },
        elapsedMs = mono::nowMs,
    )

    private val transcriptStore = SessionTranscriptStore(file = null, executor = Executor { it.run() })
    private val recorder = SessionTranscriptRecorder(transcriptStore, clock = { wall.nowMs() })

    private val assembler = ContextAssembler(
        settings = settings,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = TimeZone.getTimeZone(CAR_ZONE)),
        screenState = stage,
        powertrainProvider = { Powertrain.ELECTRIC },
        carPassportProvider = { "" },
        phoneTime = phoneTime,
        upcomingEvents = calendarService,
        unreadThreads = messages,
        phoneLink = PhoneLinkStatePort { PhoneLinkStatePort.of(link.client.state.value) },
        activeCall = ActiveCallSource { nowMs -> callControlRef?.active(nowMs) },
        capabilitiesProvider = { CAPABILITIES },
        phoneContent = phoneContent,
    )

    private var conversationCounter = 0
    val store: ConversationStore = ConversationStore(
        settings = settings,
        screenState = stage,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = TimeZone.getTimeZone(CAR_ZONE)),
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
        idGenerator = { "conv-${++conversationCounter}" },
        resolveCapabilities = { CAPABILITIES },
        onSessionStart = { registry.updateAvailability(it) },
        transcript = recorder,
    )

    private val contacts = LinkContactsSource(link.router, gate, wall::nowMs)
    private val sms = LinkSmsSource(link.router)
    private val calls = LinkCallsSource(link.router)
    val reminderDao = FakeReminderDao()
    val signals = FakeCarSignals().apply { powered(CAR_NOW_MS) }
    private val gateway = ReminderCalendarGateway(
        link.calendarSource,
        link.client,
        settings,
        CAR_ZONE,
        phoneTime,
        phoneContent,
    )
    private val reminders = ReminderService(
        ReminderRepository(reminderDao),
        ReminderRefs(),
        gateway,
        settings,
        P13FeedHandle().feed,
        signals,
        Provider { engine },
        clock = { wall.nowMs() },
    )
    private val callHistory = CallHistoryService(
        settings = settings,
        capabilities = { link.client.capabilities.value },
        link = LinkCallLogGateway { query -> calls.query(query) },
        pbap = object : PbapCallHistorySource {
            override suspend fun read(types: List<PhoneCallType>, budgetMs: Long): PbapCallHistoryRead =
                PbapCallHistoryRead.Unavailable
        },
        monotonicMs = mono::nowMs,
        phoneContent = phoneContent,
    )

    private val writeStore = CalendarWriteStore(wallClock = { wall.nowMs() })
    private val writeRunner = fakeWriteRunner(
        ProposalHandlers(
            setOf(
                CalendarWriteHandler(calendarPort, writeStore, settings, calendarCache, stage),
                ReminderProposalHandler(reminders, settings, stage),
                MessageProposalHandler(messages, link.messagesSource, sms, settings, stage, Provider { engine }),
            ),
        ),
        settings = settings,
        stage = stage,
        engine = Lazy { engine },
        bridge = Lazy { bridge },
        scope = scope,
        io = Dispatchers.Unconfined,
    )

    private val tools: List<Tool> = fakeCoreTools(
        FakeToolPorts(
            ports.places, ports.chargers, ports.contacts, ports.dialer, ports.routeLauncher, ports.memory,
            ports.savedPlaces, ports.location, ports.routeStatus, ports.travelTime, ports.weather,
            ports.vehicle, ports.carData, ports.media, ports.system, ports.webSearch, ports.automations,
            ports.appHelp,
        ),
        settings,
        EntityCardFactory(routes = ports.routeStatus),
        EntityDetailUpgrader.None,
        CardAvailability.AlwaysOn,
        { false },
    ) + listOf(
        CalendarTool(calendarService, phoneTime),
        CalendarChangeTool(calendarPort, settings, link.clockSync, calendarService, writeStore),
        MessagesTool(messages, settings, phoneTime),
        SendMessageTool(messages, link.messagesSource, contacts, settings),
        ReminderTool(reminders, mockk<ReminderPlaceResolver>(relaxed = true), gateway, settings),
        ConfirmTool(writeRunner),
        CallHistoryTool(callHistory, phoneTime, phoneContent),
    )

    private val registry = TestToolRegistry.build(tools)
    private val turnRunner = TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = TestToolRegistry.executor(registry, clock = mono),
        settings = settings,
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
        transcript = recorder,
    )
    val engine: AssistantEngine = AssistantEngine(turnRunner)

    val bridge: AssistantVoiceBridge = AssistantVoiceBridge(
        engine = engine,
        stage = stage,
        store = store,
        confirmationCards = ConfirmationCardFactory(),
        settings = settings,
        scope = scope,
    )

    val initiative: InitiativeEngine = InitiativeEngine(
        deliverer = SystemTurnDeliverer(engine, stage, voiceBridge = bridge),
        clock = { wall.nowMs() },
        holdInputs = { InitiativeHoldInputs(callActive = callControlRef?.isCallActive() == true) },
        signals = signals,
        elapsedClock = mono::nowMs,
    )

    init {
        bridgeRef = bridge
        bridge.attachSession(port)
        registry.updateAvailability(CAPABILITIES)
        calendarService.start()
        messages.start()
        if (context != null) wireCalls(context)
        link.start()
        P2Harness.awaitTrue(deadlineMs = 10_000) { link.client.state.value is LinkState.Connected }
    }

    private fun wireCalls(context: Context) {
        val callState = LinkCallStateSource(
            link.bus,
            gate,
            scope,
            phoneContent,
            sessionUp = { link.client.state.value is LinkState.Connected },
            wallClock = wall::nowMs,
        )
        val statePort = AndroidCallStatePort(context)
        val events = object : CallEventSink {
            override fun record(text: String) {
                engine.recordEvent(text)
            }

            override fun record(text: String, origin: ContentOrigin) {
                engine.recordSurfaceEvent(ConversationEvent.of(text, origin = origin))
            }

            override fun recordMissedCall(text: String, contact: Entity.Contact) {
                recordMissedCall(text, contact, ContentOrigin.PHONE)
            }

            override fun recordMissedCall(text: String, contact: Entity.Contact, origin: ContentOrigin) {
                store.queueMissedCall(contact, origin)
            }

            override fun dropPending() {
                store.dropPendingMissedCalls()
            }
        }
        val control = CallControlService(
            callState = statePort,
            linkStates = link.client.state,
            phoneCallState = callState.state,
            capabilities = link.client.capabilities,
            control = object : LinkCallControlGateway {
                override suspend fun answer(): LinkResult<Unit> = calls.answer()

                override suspend fun decline(): LinkResult<Unit> = calls.decline()

                override suspend fun hangup(): LinkResult<Unit> = calls.hangup()
            },
            events = events,
            settings = settings,
            scope = scope,
            appContext = context,
            clock = { wall.nowMs() },
            phoneContent = phoneContent,
        )
        control.start()
        callControlRef = control
        IncomingCallAnnouncer(
            settings = settings,
            stage = stage,
            bridge = bridge,
            callControl = control,
            notifier = notifier,
            dialer = ports.dialer,
            phoneCallState = callState.state,
            missedCalls = callState.missed,
            entities = { store.current()?.entityStore },
            powered = { true },
            events = events,
            beQuiet = BeQuietSink { initiative.setBeQuiet() },
            scope = scope,
            context = context,
            phoneContent = phoneContent,
            callStates = statePort.state,
            contentGate = gate,
        )
    }

    /** True while call control sees an active call; false without the call stack. */
    fun isCallActive(): Boolean = callControlRef?.isCallActive() == true

    /** Moves both clocks forward and fires the due Stage timers. */
    fun advance(deltaMs: Long) {
        mono.advance(deltaMs)
        wall.advance(deltaMs)
        scheduler.runDue()
    }

    /** The driver says [text], one second after whatever happened before. */
    fun say(text: String) {
        mono.advance(1_000L)
        wall.advance(1_000L)
        port.say(text)
    }

    /** Waits until the Stage spoke a line containing [part]. */
    fun awaitSaid(part: String) {
        P2Harness.awaitTrue(deadlineMs = 10_000) { speech.said(part) }
    }

    /** Runs initiative engine ticks until nothing more is delivered. */
    fun pumpInitiatives() {
        runBlocking {
            repeat(20) {
                if (initiative.tick() == null) return@runBlocking
            }
        }
    }

    /** How often the phone received a request for [op]. */
    fun opCount(op: String): Int = link.receivedOps().count { it == op }

    /** Everything the persisted session transcript holds, for omission assertions. */
    fun persistedTranscript(): String = transcriptStore.current().toString()

    fun close() {
        scope.cancel()
        link.close()
    }

    private companion object {
        val CAPABILITIES = CapabilityAvailability(
            calendar = true,
            messages = true,
            linkCalls = true,
            reminders = true,
        )
    }
}
