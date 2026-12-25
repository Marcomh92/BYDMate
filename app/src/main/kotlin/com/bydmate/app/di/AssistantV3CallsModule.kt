package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.phone.CallHistoryTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.ports.CallHistoryPort
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.services.AndroidPbapCallHistorySource
import com.bydmate.app.assistant.services.BeQuietSink
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.services.CallEventSink
import com.bydmate.app.assistant.services.CallHistoryService
import com.bydmate.app.assistant.services.IncomingCallAnnouncer
import com.bydmate.app.assistant.services.LinkCallControlGateway
import com.bydmate.app.assistant.services.LinkCallLogGateway
import com.bydmate.app.assistant.services.PbapCallHistorySource
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.BtChannelArbiter
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.ui.assistant.strip.Notifier
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Wiring of the head-unit call services (P12-U2; Sections 4.7.1–4.7.4).
 *
 * - [CallHistoryTool] joins the tool set (`@IntoSet`); its availability reads
 *   [com.bydmate.app.assistant.tools.CapabilityAvailability.callHistoryAvailable], so the session
 *   start must hand [com.bydmate.app.assistant.tools.ToolRegistry.updateAvailability] the
 *   persisted link/PBAP snapshot ([com.bydmate.app.assistant.tools.AvailabilityContext]).
 * - [CallHistoryService] prefers `call_log.query` through [LinkCallsSource] when `link_use_calls`
 *   is on and the persisted `call_log` capability is ready, else the PBAP fallback through
 *   [AndroidPbapCallHistorySource] (PBAP budgets + [BtChannelArbiter]).
 * - [CallControlService] maps the link's `calls.state` pushes and capabilities onto the
 *   P8-U1 [CallStatePort] and sends `call_control.answer|decline|hangup` through
 *   [LinkCallsSource]. The AudioManager ringtone/in-call fallback is switched on here (plan
 *   CLL-06). It implements
 *   [com.bydmate.app.assistant.core.ActiveCallSource]; [AssistantV3ContextModule] binds that
 *   seam to it through a lazy provider (`Provider<CallControlService>`) because the service's
 *   call-event sink depends on the assistant engine, which depends on the context assembler.
 * - [IncomingCallAnnouncer] starts its collectors when constructed and installs itself as the
 *   bridge's answer handler. It receives the call-state flow so an active call closes every
 *   voice session and the ringing window (plan CLL-04). Hilt singletons are lazy, so the app
 *   entry point must touch it at launch (alongside the self-starting link singletons) for
 *   ringing pushes and missed calls before the first voice session.
 */
@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // one Hilt provider per bound object of the calls capability
object AssistantV3CallsModule {

    /** The `call_history` tool for `ToolRegistry` (P12-U2). */
    @Provides
    @IntoSet
    fun provideCallHistoryTool(tool: CallHistoryTool): Tool = tool

    /** Scope of the call collectors and `call_control` requests. */
    @Provides
    @Singleton
    @Named(CallControlService.CALLS_SCOPE_NAME)
    fun provideCallsScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, CallControlService.CALLS_SCOPE_NAME),
    )

    /** `call_log.query` on the phone link (LP.9). */
    @Provides
    @Singleton
    fun provideLinkCallLogGateway(linkCalls: LinkCallsSource): LinkCallLogGateway =
        LinkCallLogGateway { query -> linkCalls.query(query) }

    /** `call_control.answer|decline|hangup` on the phone link (LP.9). */
    @Provides
    @Singleton
    fun provideLinkCallControlGateway(linkCalls: LinkCallsSource): LinkCallControlGateway =
        object : LinkCallControlGateway {
            override suspend fun answer(): LinkResult<Unit> = linkCalls.answer()

            override suspend fun decline(): LinkResult<Unit> = linkCalls.decline()

            override suspend fun hangup(): LinkResult<Unit> = linkCalls.hangup()
        }

    /** PBAP call-history fallback over the Bluetooth channel arbiter, connected phone tried first. */
    @Provides
    @Singleton
    fun providePbapCallHistorySource(
        @Named("io") io: CoroutineDispatcher,
        channelArbiter: BtChannelArbiter,
        contactsSource: PbapContactsSource,
    ): PbapCallHistorySource = AndroidPbapCallHistorySource(
        io = io,
        channelArbiter = channelArbiter,
        connectedAddresses = { contactsSource.connectedAddresses() },
    )

    /**
     * Call-history source selection (link first, PBAP fallback). The phone-aligned monotonic
     * clock bounds the PBAP fallback with the time left after the link attempt (plan CLL-17);
     * calls switched off gate both sources behind the [PhoneContentAccess] policy (D-1, SET-03).
     */
    @Provides
    @Singleton
    fun provideCallHistoryService(inputs: CallHistoryInputs): CallHistoryService = CallHistoryService(
        settings = inputs.settings,
        capabilities = { inputs.linkClient.capabilities.value },
        link = inputs.link,
        pbap = inputs.pbap,
        monotonicMs = inputs.phoneTime::elapsedRealtimeMs,
        phoneContent = inputs.phoneContent,
    )

    /** The call-history port the `call_history` tool sees, over the singleton service. */
    @Provides
    @Singleton
    fun provideCallHistoryPort(service: CallHistoryService): CallHistoryPort = service

    /**
     * Appendix B call events queued on the assistant engine. A missed call is queued with
     * [ConversationStore.queueMissedCall] instead, which records its event with a ref of the
     * conversation that receives it (plan CLL-13).
     */
    @Provides
    @Singleton
    fun provideCallEventSink(engine: AssistantEngine, store: ConversationStore): CallEventSink =
        object : CallEventSink {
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

    /** Call state for the harness, StripCallSignals and `call_control` (Section 4.7.4). */
    @Provides
    @Singleton
    fun provideCallControlService(
        inputs: CallControlInputs,
        callState: CallStatePort,
        @Named(CallControlService.CALLS_SCOPE_NAME) scope: CoroutineScope,
        @ApplicationContext context: Context,
        phoneContent: PhoneContentAccess,
    ): CallControlService = CallControlService(
        callState = callState,
        linkStates = inputs.linkClient.state,
        phoneCallState = inputs.linkCallState.state,
        capabilities = inputs.linkClient.capabilities,
        control = inputs.control,
        events = inputs.events,
        settings = inputs.settings,
        scope = scope,
        appContext = context,
        audioModeRingingEnabled = true,
        phoneContent = phoneContent,
    )

    /** "Be quiet" mutes P2 through [InitiativeEngine] (Section 4.8.4). */
    @Provides
    @Singleton
    fun provideBeQuietSink(initiative: Lazy<InitiativeEngine>): BeQuietSink =
        BeQuietSink { initiative.get().setBeQuiet() }

    /** Incoming-call announcements, the ringing answer window and missed-call strips. */
    @Provides
    @Singleton
    fun provideIncomingCallAnnouncer(
        speech: AnnouncerSpeechInputs,
        strip: AnnouncerStripInputs,
        lifecycle: AnnouncerLifecycleInputs,
        phoneContent: PhoneContentAccess,
        callState: CallStatePort,
    ): IncomingCallAnnouncer = IncomingCallAnnouncer(
        settings = speech.settings,
        stage = speech.stage,
        bridge = speech.bridge,
        callControl = speech.callControl,
        notifier = strip.notifier,
        dialer = strip.dialer,
        phoneCallState = lifecycle.linkCallState.state,
        missedCalls = lifecycle.linkCallState.missed,
        entities = { lifecycle.store.current()?.entityStore },
        powered = { lifecycle.ignition.isPowered() },
        events = strip.events,
        beQuiet = strip.beQuiet,
        scope = lifecycle.scope,
        context = lifecycle.context,
        phoneContent = phoneContent,
        callStates = callState.state,
        contentGate = lifecycle.contentGate,
    )
}

/** Settings, link, PBAP fallback, clock and policy collaborators of [AssistantV3CallsModule.provideCallHistoryService]. */
class CallHistoryInputs @Inject constructor(
    val settings: AssistantSettings,
    val linkClient: LinkClient,
    val link: LinkCallLogGateway,
    val pbap: PbapCallHistorySource,
    val phoneTime: PhoneTimeSource,
    val phoneContent: PhoneContentAccess,
)

/** Link, event and settings collaborators of [AssistantV3CallsModule.provideCallControlService]. */
class CallControlInputs @Inject constructor(
    val linkClient: LinkClient,
    val linkCallState: LinkCallStateSource,
    val control: LinkCallControlGateway,
    val events: CallEventSink,
    val settings: AssistantSettings,
)

/** Announcement collaborators of [AssistantV3CallsModule.provideIncomingCallAnnouncer]. */
class AnnouncerSpeechInputs @Inject constructor(
    val settings: AssistantSettings,
    val stage: Stage,
    val bridge: AssistantVoiceBridge,
    val callControl: CallControlService,
)

/** Strip, dialer and event collaborators of [AssistantV3CallsModule.provideIncomingCallAnnouncer]. */
class AnnouncerStripInputs @Inject constructor(
    val notifier: Notifier,
    val dialer: DialerPort,
    val events: CallEventSink,
    val beQuiet: BeQuietSink,
)

/** Call-state, store, ignition, content gate, scope and context collaborators of [AssistantV3CallsModule.provideIncomingCallAnnouncer]. */
class AnnouncerLifecycleInputs @Inject constructor(
    val linkCallState: LinkCallStateSource,
    val store: ConversationStore,
    val ignition: IgnitionSource,
    val contentGate: LinkContentGate,
    @Named(CallControlService.CALLS_SCOPE_NAME) val scope: CoroutineScope,
    @ApplicationContext val context: Context,
)
