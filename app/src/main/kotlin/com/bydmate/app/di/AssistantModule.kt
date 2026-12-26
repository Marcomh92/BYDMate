package com.bydmate.app.di

import android.content.Context
import android.util.Log
import com.bydmate.app.agent.CarPassportStore
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.capabilities.automations.AutomationsTool
import com.bydmate.app.assistant.capabilities.automations.CreateAutomationTool
import com.bydmate.app.assistant.capabilities.calendar.effectiveCalendarDetailLevel
import com.bydmate.app.assistant.capabilities.cardata.CarDataTool
import com.bydmate.app.assistant.capabilities.cardata.LogChargeTool
import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.help.AppHelpTool
import com.bydmate.app.assistant.capabilities.media.MediaTool
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.capabilities.navigation.RouteStatusTool
import com.bydmate.app.assistant.capabilities.navigation.TravelTimeTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.capabilities.places.FindChargersTool
import com.bydmate.app.assistant.capabilities.places.PlaceDetailsTool
import com.bydmate.app.assistant.capabilities.session.EndConversationTool
import com.bydmate.app.assistant.capabilities.system.SystemControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleStatusTool
import com.bydmate.app.assistant.capabilities.weather.GetWeatherTool
import com.bydmate.app.assistant.capabilities.web.WebSearchTool
import com.bydmate.app.assistant.cards.CardActionRunner
import com.bydmate.app.assistant.cards.CardAvailability
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.CardTextProvider
import com.bydmate.app.assistant.cards.CloseCardTool
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.DefaultCardPolicy
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.EntityDetailUpgrader
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.cards.PortDetailUpgrader
import com.bydmate.app.assistant.cards.ShowCardTool
import com.bydmate.app.assistant.cards.ShowInfoTool
import com.bydmate.app.assistant.cards.ShowListTool
import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.Compactor
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.ScreenState
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.core.VisibleCardCloser
import com.bydmate.app.assistant.llm.LlmClient
import com.bydmate.app.assistant.llm.LlmStripPolicy
import com.bydmate.app.assistant.llm.OpenAiCompatLlmClient
import com.bydmate.app.assistant.llm.RecordingLlmClient
import com.bydmate.app.assistant.memory.ForgetTool
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.memory.RememberTool
import com.bydmate.app.assistant.memory.SetPlaceTool
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PhoneLinkStatePort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.services.CapabilityAvailabilityResolver
import com.bydmate.app.assistant.services.DeviceLiveContextProvider
import com.bydmate.app.assistant.stage.CallDialer
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.CardTapListener
import com.bydmate.app.assistant.stage.CoroutineStageScheduler
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ListeningOutputSink
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.stage.TranscriptSink
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.assistant.voice.SpeechSink
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkContentHolder
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.assistant.AndroidCardTextProvider
import com.bydmate.app.ui.assistant.CardWindow
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.voice.SelfEchoFilter
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceGate
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Hilt bindings of the assistant v2 turn pipeline and stage (Sections 4.2, 4.9, 4.10, 4.11):
 * settings, conversation store, context assembler, LLM client, tool executor, default-card
 * policy, turn runner, Stage (bound as [ScreenState]), the card window, speech, transcript,
 * listening output, dialer, confirmation cards and card taps. It also contributes the 26 v2
 * tools to the `Set<Tool>` multibinding: the 11 capability tools of P1-U6, the 4 card tools of
 * P1-U7 (sharing the settings-backed [CardAvailability]), the 4 vehicle/car-data tools of
 * P3-U5 and the 7 media/system/web/automation/help/session tools of P3-U6.
 *
 * The voice session itself is attached to [AssistantVoiceBridge] at runtime (P4-U2 calls
 * `attachSession` with `VoiceController`), so the graph does not depend on the voice
 * controller. The LLM client strips OpenRouter-route metadata on commit via
 * [LlmStripPolicy.Default] while Google-direct routes keep it. The driver memory block of
 * System[1] is the real [MemoryStore] singleton bound in [AssistantPortsModule].
 *
 * Session transcripts (item 1): the single app-scoped [SessionTranscriptRecorder] observes the
 * whole turn pipeline: it is the LLM client decorator's sink, the conversation store's chain
 * lifecycle, the turn runner's turn/tool recorder and the Stage's speech and trace hooks.
 */
@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions")
object AssistantModule {
    /** Reads the `voice` preferences (Section 4.20 keys) and migrates the old idle window once. */
    @Provides
    @Singleton
    fun provideAssistantSettings(
        @ApplicationContext context: Context,
        settingsRepository: SettingsRepository,
    ): AssistantSettings = AssistantSettings.from(context.applicationContext, settingsRepository)

    /** Backing store of the "earlier today" digests, excluded from backup by `BackupManager`. */
    @Provides
    @Singleton
    fun provideEarlierTodayStore(@ApplicationContext context: Context): EarlierTodayStore =
        EarlierTodayStore(
            context.applicationContext.getSharedPreferences(AssistantSettings.PREFS_NAME, Context.MODE_PRIVATE),
        )

    /** The Stage is the production [ScreenState]; its `visibleCard()` merges the system confirmation surfaces. */
    @Provides
    @Singleton
    fun provideScreenState(stage: Stage): ScreenState = stage

    /** Live car facts for `<context>` read from the tracking service and navigation state caches. */
    @Provides
    @Singleton
    fun provideLiveContextProvider(provider: DeviceLiveContextProvider): LiveContextProvider = provider

    /**
     * System[1] pulls the driver memory block from the shared [MemoryStore] singleton. The
     * powertrain variant reads [VehicleKindMonitor] at session start and treats an unconfirmed
     * car as electric, like the vehicle tools do. The `<context>` seams (`next`, `unread`,
     * `phone`, `call`) come from [AssistantV3ContextModule]. System[0]'s per-capability lines
     * (Section 4.10 item 8) use the frozen snapshot that [ConversationStore] resolves once per
     * new conversation and shares with the tool registry; [availability] stays the fallback for
     * direct assembler calls. The parameter is optional only so wiring tests can build the
     * assembler without a resolver, while Hilt always injects the singleton resolver.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideContextAssembler(
        settings: AssistantSettings,
        memory: MemoryStore,
        earlierToday: EarlierTodayStore,
        screenState: ScreenState,
        carPassportStore: CarPassportStore,
        vehicleKind: VehicleKindMonitor,
        upcomingEvents: UpcomingEventsSource,
        unreadThreads: UnreadThreadsSource,
        phoneLink: PhoneLinkStatePort,
        activeCall: ActiveCallSource,
        availability: CapabilityAvailabilityResolver? = null,
        phoneTime: PhoneTimeSource,
        phoneContent: PhoneContentAccess,
    ): ContextAssembler = ContextAssembler(
        settings = settings,
        memory = memory,
        earlierToday = earlierToday,
        screenState = screenState,
        powertrainProvider = {
            if (vehicleKind.kind.value == VehicleKind.HYBRID) Powertrain.HYBRID else Powertrain.ELECTRIC
        },
        carPassportProvider = { carPassportStore.current() },
        phoneTime = phoneTime,
        upcomingEvents = upcomingEvents,
        unreadThreads = unreadThreads,
        phoneLink = phoneLink,
        activeCall = activeCall,
        capabilitiesProvider = { availability?.snapshot() ?: CapabilityAvailability() },
        phoneContent = phoneContent,
    )

    @Provides
    @Singleton
    fun provideCompactor(): Compactor = Compactor()

    /**
     * The live conversation store; [transcript] records each conversation's transcript chain
     * lifecycle. A new conversation resolves the persisted capability snapshot once from
     * [availability] and hands that same snapshot to the tool registry and System[0], so the
     * offered tool set and the Appendix D capability lines agree and stay fixed for the session
     * (Section 4.10 items 7 and 8, AV-08/AV-22); compaction successors keep their predecessor's
     * snapshot. The two wiring inputs are optional only so wiring tests can call this provider
     * without a registry and resolver; Hilt always injects the singleton [ToolRegistry] provider
     * and [CapabilityAvailabilityResolver].
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // one parameter per collaborator the store composes
    fun provideConversationStore(
        settings: AssistantSettings,
        screenState: ScreenState,
        assembler: ContextAssembler,
        earlierToday: EarlierTodayStore,
        compactor: Compactor,
        transcript: SessionTranscriptRecorder,
        toolRegistry: Provider<ToolRegistry>? = null,
        availability: CapabilityAvailabilityResolver? = null,
    ): ConversationStore = ConversationStore(
        settings = settings,
        screenState = screenState,
        assembler = assembler,
        earlierToday = earlierToday,
        compactor = compactor,
        transcript = transcript,
        resolveCapabilities = { availability?.snapshot() ?: CapabilityAvailability() },
        onSessionStart = { snapshot ->
            if (toolRegistry != null && availability != null) {
                toolRegistry.get().updateAvailability(snapshot)
            }
        },
    )

    /**
     * The OpenAI-compatible LLM client over the existing transport (Sections 4.4): reasoning
     * effort comes from [AssistantSettings], budgets from `AssistantBudgets.llmBudgets()`.
     * [LlmStripPolicy.Default] strips OpenRouter-route metadata on commit and keeps the
     * metadata of Google-direct and custom routes. The client is wrapped in
     * [RecordingLlmClient] so every round is reported to [transcript]; the decorator re-emits
     * every event and delegates [LlmClient.stripOnCommit] unchanged.
     */
    @Provides
    @Singleton
    fun provideLlmClient(
        openRouterClient: OpenRouterClient,
        connections: LlmConnectionResolver,
        settings: AssistantSettings,
        transcript: SessionTranscriptRecorder,
    ): LlmClient = RecordingLlmClient(
        delegate = OpenAiCompatLlmClient.create(
            client = openRouterClient,
            connections = connections,
            settings = settings,
            stripPolicy = LlmStripPolicy.Default,
            budgets = AssistantBudgets.llmBudgets(),
        ),
        sink = transcript,
    )

    @Provides
    @Singleton
    fun provideToolExecutor(registry: ToolRegistry): ToolExecutor = ToolExecutor(registry)

    /** Card template labels in the in-app language through a locale-correct context (Section 4.16). */
    @Provides
    @Singleton
    fun provideCardTextProvider(@ApplicationContext context: Context): CardTextProvider =
        AndroidCardTextProvider(context.applicationContext)

    @Provides
    @Singleton
    fun provideEntityCardFactory(
        routeStatus: RouteStatusPort,
        text: CardTextProvider,
        settings: AssistantSettings,
        phoneTime: PhoneTimeSource,
        calendarCache: LinkCalendarCache,
    ): EntityCardFactory = EntityCardFactory(
        text = text,
        routes = routeStatus,
        zone = { phoneTime.calendarZone() },
        eventDetail = { event ->
            effectiveCalendarDetailLevel(settings, event.calendarId, calendarCache.calendars.value)
        },
    )

    @Provides
    @Singleton
    fun provideDefaultCardPolicy(factory: EntityCardFactory): DefaultCardPolicy = DefaultCardPolicy(factory = factory)

    /** System confirmation cards built from gate proposals with the same template labels. */
    @Provides
    @Singleton
    fun provideConfirmationCardFactory(
        text: CardTextProvider,
        settings: AssistantSettings,
        phoneTime: PhoneTimeSource,
        calendarCache: LinkCalendarCache,
    ): ConfirmationCardFactory = ConfirmationCardFactory(
        text = text,
        zone = { phoneTime.calendarZone() },
        eventDetail = { event ->
            effectiveCalendarDetailLevel(settings, event.calendarId, calendarCache.calendars.value)
        },
    )

    /** Upgrades a summary entity to its detail through the place and contact ports on `show_card`. */
    @Provides
    @Singleton
    fun provideEntityDetailUpgrader(places: PlaceSearchPort, contacts: ContactsPort): EntityDetailUpgrader =
        PortDetailUpgrader(places, contacts)

    /** Cards on/off at call time: with cards off the registry hides the card tools (Section 4.7). */
    @Provides
    fun provideCardAvailability(settings: AssistantSettings): CardAvailability =
        CardAvailability { settings.cardsEnabled() }

    /**
     * Shares the app-scoped [ImageRefStore] singleton with the image search so an `image_ref`
     * returned by `web_search kind:"image"` resolves when this tool validates the card.
     */
    @Provides
    @IntoSet
    fun provideShowCardTool(
        factory: EntityCardFactory,
        upgrader: EntityDetailUpgrader,
        availability: CardAvailability,
        imageRefs: ImageRefStore,
    ): Tool = ShowCardTool(
        factory = factory,
        upgrader = upgrader,
        availability = availability,
        imageRefs = imageRefs,
    )

    @Provides
    @IntoSet
    fun provideShowListTool(factory: EntityCardFactory, availability: CardAvailability): Tool =
        ShowListTool(factory = factory, availability = availability)

    /** Shares the app-scoped [ImageRefStore] singleton with the image search and [ShowCardTool]. */
    @Provides
    @IntoSet
    fun provideShowInfoTool(availability: CardAvailability, imageRefs: ImageRefStore): Tool =
        ShowInfoTool(availability = availability, imageRefs = imageRefs)

    @Provides
    @IntoSet
    fun provideCloseCardTool(availability: CardAvailability): Tool = CloseCardTool(availability = availability)

    @Provides
    @IntoSet
    fun providePlaceDetailsTool(tool: PlaceDetailsTool): Tool = tool

    @Provides
    @IntoSet
    fun provideFindChargersTool(tool: FindChargersTool): Tool = tool

    @Provides
    @IntoSet
    fun provideContactDetailsTool(tool: ContactDetailsTool): Tool = tool

    @Provides
    @IntoSet
    fun provideCallTool(tool: CallTool): Tool = tool

    @Provides
    @IntoSet
    fun provideNavigateTool(tool: NavigateTool): Tool = tool

    @Provides
    @IntoSet
    fun provideRouteStatusTool(tool: RouteStatusTool): Tool = tool

    @Provides
    @IntoSet
    fun provideTravelTimeTool(tool: TravelTimeTool): Tool = tool

    @Provides
    @IntoSet
    fun provideGetWeatherTool(tool: GetWeatherTool): Tool = tool

    @Provides
    @IntoSet
    fun provideRememberTool(tool: RememberTool): Tool = tool

    @Provides
    @IntoSet
    fun provideForgetTool(tool: ForgetTool): Tool = tool

    @Provides
    @IntoSet
    fun provideSetPlaceTool(tool: SetPlaceTool): Tool = tool

    @Provides
    @IntoSet
    fun provideVehicleStatusTool(tool: VehicleStatusTool): Tool = tool

    @Provides
    @IntoSet
    fun provideVehicleControlTool(tool: VehicleControlTool): Tool = tool

    @Provides
    @IntoSet
    fun provideCarDataTool(tool: CarDataTool): Tool = tool

    @Provides
    @IntoSet
    fun provideLogChargeTool(tool: LogChargeTool): Tool = tool

    @Provides
    @IntoSet
    fun provideMediaTool(tool: MediaTool): Tool = tool

    @Provides
    @IntoSet
    fun provideSystemControlTool(tool: SystemControlTool): Tool = tool

    @Provides
    @IntoSet
    fun provideWebSearchTool(tool: WebSearchTool): Tool = tool

    @Provides
    @IntoSet
    fun provideAutomationsTool(tool: AutomationsTool): Tool = tool

    @Provides
    @IntoSet
    fun provideCreateAutomationTool(tool: CreateAutomationTool): Tool = tool

    @Provides
    @IntoSet
    fun provideAppHelpTool(tool: AppHelpTool): Tool = tool

    @Provides
    @IntoSet
    fun provideEndConversationTool(tool: EndConversationTool): Tool = tool

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideTurnRunner(
        store: ConversationStore,
        assembler: ContextAssembler,
        llmClient: LlmClient,
        registry: ToolRegistry,
        executor: ToolExecutor,
        settings: AssistantSettings,
        defaultCardPolicy: DefaultCardPolicy,
        memory: MemoryPort,
        liveContext: LiveContextProvider,
        transcript: SessionTranscriptRecorder,
        stage: Provider<Stage>,
    ): TurnRunner = TurnRunner(
        visibleCardCloser = LazyVisibleCardCloser(stage),
        store = store,
        assembler = assembler,
        llm = llmClient,
        registry = registry,
        executor = executor,
        settings = settings,
        defaultCardPolicy = defaultCardPolicy,
        liveContext = liveContext,
        memory = memory,
        transcript = transcript,
    )

    /**
     * The Stage over the voice TTS queue ([SpeechSink]), the card window, the coroutine timer
     * scheduler on the assistant application scope, the transcript sink, the voice session's
     * listening sink, the app dialer and the live car context. Surface events and reply
     * presentations are forwarded to the bridge through a [Provider] because the bridge itself
     * depends on the Stage; the reply observer lets the bridge record the turn's spoken
     * presentations (`SPOKEN_SINGLE`, and `LIST_ITEM` with cards off).
     *
     * The Stage's turn-bound transcript hooks report to [recorder]: spoken lines at audio start,
     * displayed lines at audio start or display time, and the turn's `TurnTrace` when the turn
     * finishes. [recorder] is optional only so wiring tests can call this provider without a
     * store; Hilt always injects the singleton recorder.
     *
     * [contentGate] registers the stage as the calendar-kind content holder so switching phone
     * calendar off withdraws the calendar-derived cards it shows (D-1). It is optional only so
     * wiring tests can call this provider without a phone-link graph; Hilt always injects it.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideStage(
        settings: AssistantSettings,
        speech: StageSpeech,
        cardSurface: CardSurface,
        @AssistantApplicationScope scope: CoroutineScope,
        transcript: TranscriptSink,
        listeningOutput: ListeningOutputSink,
        callDialer: CallDialer,
        liveContext: LiveContextProvider,
        bridge: Provider<AssistantVoiceBridge>,
        recorder: SessionTranscriptRecorder? = null,
        contentGate: LinkContentGate? = null,
    ): Stage {
        val stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = cardSurface,
            scheduler = CoroutineStageScheduler(scope),
            transcript = transcript,
            listeningOutput = listeningOutput,
            callDialer = callDialer,
            onSurfaceEvent = { event -> bridge.get().onSurfaceEvent(event) },
            onReplyPresented = { event -> bridge.get().onReplyPresented(event) },
            liveContext = liveContext,
            onReplySpoken = { text -> recorder?.onSpokenLine(text) },
            onStageTrace = { sessionId, trace -> recorder?.onStageTrace(sessionId, trace) },
            onReplyDisplayed = { text -> recorder?.onDisplayedLine(text) },
        )
        contentGate?.register(
            object : LinkContentHolder {
                override fun clearLinkContent() = stage.withdrawCalendarCards()
            },
            PhoneContentKind.CALENDAR,
        )
        contentGate?.register(
            object : LinkContentHolder {
                override fun clearLinkContent() = stage.withdrawMessageCards()
            },
            PhoneContentKind.MESSAGES,
        )
        return stage
    }

    /**
     * Speech of the Stage over the voice stack's [TtsEngine] queue (Section 4.10). Each message
     * whose audio starts primes the shared [SelfEchoFilter] with its text, so the continuous
     * voice session recognizes a captured echo of an assistant reply or app phrase as our own
     * speech. The filter is the same singleton `VoiceController` injects. [VoiceGate] supplies
     * the "Speak agent replies aloud" toggle, read on every [SpeechSink.start] call. Speech
     * whose queue the voice engine dropped (a voice change) is ended on the Stage.
     */
    @Provides
    @Singleton
    fun provideStageSpeech(
        tts: TtsEngine,
        echoFilter: SelfEchoFilter,
        gate: VoiceGate,
        stage: Provider<Stage>,
    ): StageSpeech = SpeechSink(
        tts,
        onSpoken = echoFilter::noteSpoken,
        ttsEnabled = gate::ttsEnabled,
        onInterrupted = { stage.get().onSpeechDropped() },
    )

    /**
     * Forwards the Stage's dialog lines to the voice overlay's transcript until P4-U2 owns it,
     * and the driver's utterance line to [recorder] (the session transcript's input line).
     */
    @Provides
    @Singleton
    fun provideTranscriptSink(recorder: SessionTranscriptRecorder): TranscriptSink =
        RecorderTranscriptSink(recorder)

    /** Forwards the Stage's microphone guidance to the attached voice session (through the bridge). */
    @Provides
    @Singleton
    fun provideListeningOutputSink(bridge: Provider<AssistantVoiceBridge>): ListeningOutputSink =
        object : ListeningOutputSink {
            override fun onListeningOutput(output: ListeningOutput) {
                bridge.get().applyListening(output)
            }
        }

    /**
     * Places an announced call on the assistant application scope through [DialerPort], then
     * reports the outcome back to the Stage and closes the voice session; never blocks the
     * Stage's thread.
     */
    @Provides
    @Singleton
    fun provideCallDialer(
        dialer: DialerPort,
        @AssistantApplicationScope scope: CoroutineScope,
        stage: Provider<Stage>,
        bridge: Provider<AssistantVoiceBridge>,
    ): CallDialer = CallDialer { request ->
        scope.launch {
            val outcome = runCatching { dialer.dial(request.number) }
                .getOrElse { error ->
                    Log.w(TAG, "dial failed", error)
                    DialOutcome.Failed
                }
            stage.get().onDialOutcome(request, outcome)
            bridge.get().closeVoiceSession()
        }
    }

    /**
     * The card window as the Stage's [CardSurface]. It installs the lazy tap dispatcher (the
     * runner is resolved on the first tap, after the graph is built), seeds the current overlay
     * anchor before any card can be shown and follows the voice overlay's geometry afterwards;
     * a card shown before the first anchor is placed against the bare screen.
     * This is the single production anchor feed: the card window follows
     * [ListeningOverlay.overlayGeometry] directly.
     */
    @Provides
    @Singleton
    fun provideCardSurface(
        window: CardWindow,
        runner: Provider<CardActionRunner>,
        @AssistantApplicationScope scope: CoroutineScope,
    ): CardSurface {
        window.listener = LazyCardTapListener(runner)
        window.onAnchor(ListeningOverlay.overlayGeometry.value)
        scope.launch { ListeningOverlay.overlayGeometry.collect { window.onAnchor(it) } }
        scope.launch { TrackingService.cameraActive.collect { window.onCameraActive(it) } }
        return window
    }

    /**
     * Dialog transcript over the existing voice overlay hooks, which the Stage calls without
     * blocking: the last user line and the current reply's messages (up to three rows, Section
     * 4.10), reset on each new user line. The driver's utterance also reaches [recorder], so the
     * session transcript records it as the turn's input line; `onReplyLine` stays overlay-only
     * because it also carries wait cues and app phrases (turn-bound displayed replies go to the
     * recorder through the Stage's `onReplyDisplayed` hook instead).
     */
    private class RecorderTranscriptSink(private val recorder: SessionTranscriptRecorder) : TranscriptSink {
        override fun onUserLine(text: String) {
            OverlayTranscriptSink.onUserLine(text)
            recorder.onUserLine(text)
        }

        override fun onReplyLine(text: String) {
            OverlayTranscriptSink.onReplyLine(text)
        }
    }

    /**
     * Dialog transcript over the existing voice overlay hooks, which the Stage calls without
     * blocking: the last user line and the current reply's messages (up to three rows, Section
     * 4.10), reset on each new user line.
     */
    private object OverlayTranscriptSink : TranscriptSink {
        private val lines = ArrayList<String>()

        override fun onUserLine(text: String) {
            synchronized(lines) { lines.clear() }
            ListeningOverlay.showHeard(text)
        }

        override fun onReplyLine(text: String) {
            if (text.isBlank()) return
            val shown = synchronized(lines) {
                lines += text
                while (lines.size > MAX_DIALOG_LINES) lines.removeAt(0)
                lines.toList()
            }
            ListeningOverlay.showMessages(shown)
        }
    }

    /**
     * Receives the card window's taps and resolves [CardActionRunner] on the first tap: the
     * window is built with the Stage, before the runner (which needs the Stage and the bridge)
     * can exist, so the provider only captures a [Provider].
     */
    private class LazyCardTapListener(private val runner: Provider<CardActionRunner>) : CardTapListener {
        override fun onListRowTapped(card: ListCard, row: ListCardRow) {
            runner.get().onListRowTapped(card, row)
        }

        override fun onInfoButtonTapped(card: InfoCard, button: InfoCardButton) {
            runner.get().onInfoButtonTapped(card, button)
        }

        override fun onEntityButtonTapped(card: EntityCard, button: EntityCardButton) {
            runner.get().onEntityButtonTapped(card, button)
        }

        override fun onConfirmationButtonTapped(card: ConfirmationCard, button: ConfirmationCardButton) {
            runner.get().onConfirmationButtonTapped(card, button)
        }

        override fun onCloseTapped(card: CardSpec) {
            runner.get().onCloseTapped(card)
        }

        override fun onPauseToggled(card: CardSpec, paused: Boolean) {
            runner.get().onPauseToggled(card, paused)
        }

        override fun onImageViewerChanged(card: CardSpec, open: Boolean) {
            runner.get().onImageViewerChanged(card, open)
        }
    }

    /** Resolves the [Stage] on the first close: the turn runner is built without it. */
    private class LazyVisibleCardCloser(private val stage: Provider<Stage>) : VisibleCardCloser {
        override fun closeForRequest(): Boolean = stage.get().closeForRequest()

        override fun closeForAction() {
            stage.get().closeForAction()
        }
    }

    private const val TAG = "AssistantModule"
    private const val MAX_DIALOG_LINES = 3
}
