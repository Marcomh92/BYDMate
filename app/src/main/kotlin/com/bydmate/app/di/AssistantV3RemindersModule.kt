package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.reminders.ReminderProposalHandler
import com.bydmate.app.assistant.capabilities.reminders.ReminderTool
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.ReminderPort
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderEngine
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkPairingStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Wiring of the reminders core (Section 4.5, P10-U3): the Room repository, the phone-calendar
 * gateway, [ReminderService], the [ReminderEngine] and its collectors, and the `reminders` tool
 * with its `REMINDER_WRITE` proposal handler.
 *
 * The engine subscribes to `CarSignalsFeed` and `CarSignalsPort`; no `TrackingService` edit.
 * A dedicated module keeps the shared assistant modules untouched.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3RemindersModule {

    private const val SCOPE_NAME = "assistantV3RemindersScope"

    /** Coroutine scope of the reminder tick, feed, signal and link collectors. */
    @Provides
    @Singleton
    @Named(SCOPE_NAME)
    fun provideRemindersScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, SCOPE_NAME),
    )

    // ReminderRepository, ReminderRefs and ReminderPlaceResolver are @Singleton @Inject-constructed;
    // Dagger binds them directly, so they must not also be provided here (duplicate bindings fail
    // the build).

    /** Time-reminder writes, reads and deletes through the phone link's calendar channel. */
    @Provides
    @Singleton
    fun provideReminderCalendarGateway(
        calendars: LinkCalendarSource,
        linkClient: LinkClient,
        settings: AssistantSettings,
        phoneTime: PhoneTimeSource,
        phoneContent: PhoneContentAccess,
    ): ReminderCalendarGateway = ReminderCalendarGateway(
        calendars = calendars,
        linkClient = linkClient,
        settings = settings,
        phoneTime = phoneTime,
        phoneContent = phoneContent,
    )

    /** Saves, cancels and answers reminders for the tool, the proposal handler and the engine. */
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideReminderService(
        repository: ReminderRepository,
        refs: ReminderRefs,
        gateway: ReminderCalendarGateway,
        settings: AssistantSettings,
        feed: CarSignalsFeed,
        signals: CarSignalsPort,
        engine: Provider<AssistantEngine>,
        pairingStore: LinkPairingStore,
    ): ReminderService = ReminderService(
        repository = repository,
        refs = refs,
        gateway = gateway,
        settings = settings,
        feed = feed,
        signals = signals,
        engine = engine,
        isPhonePaired = pairingStore::isPaired,
    )

    /** The reminder port the tool and proposal handler see, over the singleton service. */
    @Provides
    @Singleton
    fun provideReminderPort(service: ReminderService): ReminderPort = service

    /**
     * The reminders engine, started in its own scope: triggers on feed ticks and signal events,
     * time evaluation every second, and the phone-calendar sync on link connection.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideReminderEngine(
        feed: CarSignalsFeed,
        signals: CarSignalsPort,
        repository: ReminderRepository,
        service: ReminderService,
        gateway: ReminderCalendarGateway,
        initiativeEngine: InitiativeEngine,
        conversationStore: ConversationStore,
        engine: Provider<AssistantEngine>,
        settings: AssistantSettings,
        cardFactory: EntityCardFactory,
        navStore: NavigationStateStore,
        phoneTime: PhoneTimeSource,
        phoneContent: PhoneContentAccess,
        ignition: IgnitionSource,
        pairingStore: LinkPairingStore,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): ReminderEngine {
        val reminderEngine = ReminderEngine(
            feed = feed,
            signals = signals,
            repository = repository,
            service = service,
            gateway = gateway,
            initiativeEngine = initiativeEngine,
            conversationStore = conversationStore,
            engine = engine,
            settings = settings,
            cardFactory = cardFactory,
            navStore = navStore,
            elapsed = { phoneTime.elapsedRealtimeMs() },
            ignition = ignition,
            pairingStore = pairingStore,
            phoneContent = phoneContent,
        )
        reminderEngine.start(scope)
        return reminderEngine
    }

    /**
     * Offers `reminders` in VOICE and TYPED turns; its per-action policy runs in the executor.
     * [ReminderEngine] is started at app launch by `BYDMateApp`'s eager injection; taking the
     * engine here to touch it would close a Hilt dependency cycle through the assistant engine
     * and the tool registry.
     */
    @Provides
    @IntoSet
    fun provideReminderTool(tool: ReminderTool): Tool = tool

    /** Executes a confirmed `REMINDER_WRITE` proposal from `confirm{proposal}` or a card tap. */
    @Provides
    @IntoSet
    fun provideReminderProposalHandler(handler: ReminderProposalHandler): ProposalHandler = handler
}
