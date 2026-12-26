package com.bydmate.app.di

import android.content.Context
import android.os.SystemClock
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.ScreenState
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.signals.AndroidAudioActivityPort
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.signals.AudioActivityPort
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTracker
import com.bydmate.app.assistant.signals.IgnitionEdge
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.domain.tracker.TripState
import com.bydmate.app.domain.tracker.TripTracker
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.service.AutostartTrace
import com.bydmate.app.service.BootReceiver
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceController
import com.bydmate.app.voice.VoiceEarcon
import com.bydmate.app.voice.VoiceUiState
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the assistant v3 signal ports and the initiative engine (Sections 4.8 and 4.10):
 * [CarSignalsFeed], [IgnitionSource], [CarSignalsPort], [AudioActivityPort], [CallStatePort]
 * and [InitiativeEngine]. A dedicated module keeps the existing assistant modules untouched.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3InitiativeModule {

    private const val SCOPE_NAME = "assistantV3InitiativeScope"
private const val CAR_SIGNALS_SCOPE_NAME = "carSignalsFeed"

    /** Coroutine scope of the signal collectors and the 500 ms initiative tick. */
    @Provides
    @Singleton
    @Named(SCOPE_NAME)
    fun provideInitiativeScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, SCOPE_NAME),
    )

    /**
     * The signal feed subscribes to [SharedAdaptiveLoop.samples] itself; `TrackingService`
     * contributes only the GPS fix through its single hook.
     */
    @Provides
    @Singleton
    fun provideCarSignalsFeed(@ApplicationContext context: Context, loop: SharedAdaptiveLoop): CarSignalsFeed =
        CarSignalsFeed(loop, exceptionHandler = assistantV3ExceptionHandler(context, CAR_SIGNALS_SCOPE_NAME))

    /**
     * Ignition with the trip-semantics `driveReady` (through [TripRecorder.driveReady]) and the
     * session-semantics `powered`. Cold start reuses the persisted last-on/last-off values and
     * boot time; `sys.shutdown.requested` is the quickboot off marker. The dependency on
     * [CallStatePort] is deliberate: `IgnitionSource` is constructed eagerly at app launch
     * (`LinkConnectionManager` -> `LinkPowerSignal`), which starts the port's poll loop and
     * publishes the process-wide call-activity probe before any conversation exists.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideIgnitionSource(
        @ApplicationContext context: Context,
        tripRecorder: TripRecorder,
        settings: AssistantSettings,
        feed: CarSignalsFeed,
        lastStateDao: LastStateDao,
        callState: CallStatePort,
        tripTrackerProvider: Provider<TripTracker>,
        engineProvider: Provider<AssistantEngine>,
        clockSync: LinkClockSync,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): IgnitionSource {
        // The port's provider has already called start(scope); touch it so the eager dependency
        // is not optimized away and its initial refresh publishes CallActivityProbe.
        callState.current()
        val appContext = context.applicationContext
        val source = IgnitionSource(
            driveReadyProvider = { data -> tripRecorder.driveReady(data) },
            lastOffAt = { settings.lastOffAtMs() },
            storeLastOff = { atMs -> settings.setLastOffAtMs(atMs) },
            quickBootOffNow = { AutostartTrace.isQuickBootOffNow() },
            lastBootAt = {
                appContext.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
                    .getLong(BootReceiver.KEY_LAST_REAL_BOOT_TS, 0L)
            },
            lastOnAt = { settings.lastOnAtMs() },
            storeLastOn = { atMs -> settings.setLastOnAtMs(atMs) },
            // D-10: a missing powerState falls back to the same motion evidence TrackingService
            // uses (`powerState >= 1 || driving`). Resolved lazily so startup constructs no
            // additional tracker until a snapshot actually lacks powerState.
            motionEvidence = { tripTrackerProvider.get().state.value == TripState.DRIVING },
            phoneOffsetMs = { clockSync.state.value.takeIf { it.synced }?.offsetMs },
            storeLastOffPhone = { atMs -> settings.setLastOffPhoneMs(atMs) },
        )
        source.start(scope, feed, lastStateDao)
        // MSG-11: unread-message events queued during a drive are phone content; switching the
        // car off drops them so they never surface in the next drive's first turn (D-1, D-9).
        // Edges, not the power state: a slept-through off and the wake arrive in one sample.
        scope.launch {
            source.edges.collect { transition ->
                if (transition.edge == IgnitionEdge.OFF) engineProvider.get().clearQueuedMessageEvents()
            }
        }
        return source
    }

    /** Derives first start, drive clock, park and arrival from the feed and the ignition edges. */
    @Provides
    @Singleton
    fun provideCarSignalsPort(
        feed: CarSignalsFeed,
        ignition: IgnitionSource,
        settings: AssistantSettings,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): CarSignalsPort {
        val tracker = CarSignalsTracker(
            ticks = feed.ticks,
            ignitionEdges = ignition.edges,
            ignition = ignition,
            firstDriveDate = { settings.firstDriveDate() },
            storeFirstDriveDate = { date -> settings.setFirstDriveDate(date) },
        )
        tracker.start(scope)
        return tracker
    }

    /** AudioManager-backed navigation-guidance and call-audio-mode activity (Section 4.8.3). */
    @Provides
    @Singleton
    fun provideAudioActivityPort(
        @ApplicationContext context: Context,
        ttsEngine: TtsEngine,
    ): AudioActivityPort =
        AndroidAudioActivityPort(context, ownSpeechPlaying = { ttsEngine.speaking.value })

    /** TelecomManager-backed active calls with the hooks P12-U2 completes for link/ringing state. */
    @Provides
    @Singleton
    fun provideCallStatePort(
        @ApplicationContext context: Context,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): CallStatePort = AndroidCallStatePort(context).also { it.start(scope) }

    /** Production delivery: optional chime, SYSTEM turn through the Stage, card or silent held card. */
    @Provides
    @Singleton
    fun provideSystemTurnDeliverer(
        engine: AssistantEngine,
        stage: Stage,
        settings: AssistantSettings,
        earcon: VoiceEarcon,
        bridge: AssistantVoiceBridge,
    ): SystemTurnDeliverer = SystemTurnDeliverer(
        engine = engine,
        stage = stage,
        chimeEnabled = { settings.proactiveChime() },
        playChime = { earcon.chime() },
        voiceBridge = bridge,
    )

    /**
     * The initiative engine with settings, signal ports and hold inputs wired. It starts its
     * 500 ms loop and event collector in its own scope; a failed QUESTION listening window is
     * reported back through the Stage listener so the engine records `no_listen`.
     *
     * Clock basis: the engine stamps items on the phone-aligned [LinkClockSync.phoneNowMs] (plan
     * F-21), the same clock the briefing composer, both proactive monitors and `TripCompanion`
     * use for `createdAtMs`/`expiresAtMs`, and measures every duration on elapsed real time (D-4).
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideInitiativeEngine(
        deliverer: SystemTurnDeliverer,
        settings: AssistantSettings,
        stage: Stage,
        voice: VoiceController,
        callState: CallStatePort,
        audio: AudioActivityPort,
        signals: CarSignalsPort,
        screenState: ScreenState,
        clockSync: LinkClockSync,
        phoneContent: PhoneContentAccess,
        assistantEngine: AssistantEngine,
        ignition: IgnitionSource,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): InitiativeEngine {
        val engine = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM),
            clock = { clockSync.phoneNowMs() },
            elapsedClock = { SystemClock.elapsedRealtime() },
            maxPerDrive = { settings.proactiveMaxPerDrive() },
            gapMs = { settings.proactiveGapMin() * 60_000L },
            speakRemindersWhenQuiet = { settings.remindersSpeakWhenQuiet() },
            featureEnabled = { kind -> proactiveEnabled(settings, kind) },
            holdInputs = {
                val voiceState = voice.state.value
                val visibleKind = screenState.visibleCard()?.kind
                val nav = NavGuidanceHub.snapshot()
                InitiativeHoldInputs(
                    voiceSessionActive = voice.isSessionOpen || voice.driverSpeaking.value ||
                        voiceState is VoiceUiState.Listening || voiceState is VoiceUiState.Thinking ||
                        stage.isSpeaking() || deliverer.isDriverTurnRunning,
                    callActive = callState.current().busy,
                    navigationPromptPlaying = audio.navigationPromptSignal().playing,
                    maneuverDistanceMeters = if (nav.active && nav.distanceMeters > 0) nav.distanceMeters else null,
                    reverseGear = signals.current().inReverse,
                    listOrConfirmationVisible = visibleKind == VisibleCardKind.LIST ||
                        visibleKind == VisibleCardKind.CONFIRMATION,
                    poweringOff = ignition.isPoweringOff(),
                )
            },
            signals = signals,
        )
        engine.start(scope)
        stage.addQuestionUnavailableListener { engine.onQuestionListenUnavailable() }
        stage.addQuestionWindowClosedListener { engine.onQuestionWindowClosed() }
        scope.launch { voice.utterances.collect { engine.clearOpenQuestion() } }
        observePhoneContentRevocation(scope, phoneContent, engine, assistantEngine, stage)
        return engine
    }

    /**
     * D-1 revocation path: when a phone content switch turns off, clears the queued `<events>`
     * of that kind, revalidates the initiative queue so queued calendar-derived briefings, leave
     * alerts and running-late alerts whose `isStillValid` guard now fails are dropped, and
     * withdraws any calendar-derived card still on screen or queued for a turn.
     */
    private fun observePhoneContentRevocation(
        scope: CoroutineScope,
        phoneContent: PhoneContentAccess,
        engine: InitiativeEngine,
        assistantEngine: AssistantEngine,
        stage: Stage,
    ) {
        scope.launch {
            var previous = phoneContent.permissions.value
            phoneContent.permissions.collect { next ->
                val prior = previous
                previous = next
                var revoked = false
                var calendarRevoked = false
                for (kind in PhoneContentKind.entries) {
                    if (prior.allows(kind) && !next.allows(kind)) {
                        revoked = true
                        if (kind == PhoneContentKind.CALENDAR) calendarRevoked = true
                        assistantEngine.clearQueuedEvents(kind)
                    }
                }
                if (calendarRevoked) stage.withdrawCalendarCards()
                if (revoked) engine.revalidate()
            }
        }
    }

    private fun proactiveEnabled(settings: AssistantSettings, kind: InitiativeKind): Boolean = when (kind) {
        InitiativeKind.BRIEFING -> settings.proactiveBriefing() != ProactiveBriefing.OFF
        InitiativeKind.LEAVE_TIME -> settings.proactiveLeave()
        InitiativeKind.RUNNING_LATE -> settings.proactiveLate()
        InitiativeKind.BREAK -> settings.proactiveBreak()
        InitiativeKind.CLOSING_TIME -> settings.proactiveClosing()
        InitiativeKind.DESTINATION_WEATHER -> settings.proactiveWeather()
        InitiativeKind.ARRIVAL_SUMMARY -> settings.proactiveArrivalSummary()
        InitiativeKind.REMINDER, InitiativeKind.MESSAGE_READING -> true
    }
}
