package com.bydmate.app.di

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.services.BriefingComposer
import com.bydmate.app.assistant.services.CalendarService
import android.content.Context
import android.os.SystemClock
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.services.BriefingCardStrings
import com.bydmate.app.assistant.services.CalendarPhoneDataReadiness
import com.bydmate.app.assistant.services.LeaveTimeMonitor
import com.bydmate.app.assistant.services.ProactiveAlertLedger
import com.bydmate.app.assistant.services.RunningLateMonitor
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkPairingStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wiring of the leave-time and running-late monitors (P13-U2; Sections 4.9.2–4.9.3): their own
 * coroutine scope and started singletons. The leave-time provider also installs the monitor as
 * the briefing's leave-at-start source via [BriefingComposer.setLeaveStartSource] so an at-start alert merges into a
 * running briefing.
 *
 * The providers start both monitors in the module's scope, but Hilt singletons are lazy:
 * `BYDMateApp` resolves [LeaveTimeMonitor] and [RunningLateMonitor] at launch (like the other
 * self-starting v3 services) so the signal collectors are live before the first car start.
 *
 * Clock basis: the monitors' own clock is the phone-aligned [PhoneTimeSource.phoneNowMs], matching
 * phone calendar instants and eviction windows. [BriefingComposer] supplies the `nowMs` passed
 * to [LeaveTimeMonitor.contribution] from its own clock, which
 * `AssistantV3BriefingModule.BriefingRuntime` sets to the same phone-aligned clock, so the
 * 90-minute start window agrees with the standalone path. The initiative engine's clock is the
 * same phone-aligned instant too, so an initiative's `expiresAtMs` (briefing or monitor stamp)
 * and the engine's expiry check share one reference. Car-signal start/off timestamps stay
 * head-unit wall time and are compared only with each other, so a phone offset never reorders
 * drive edges.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3MonitorsModule {

    private const val SCOPE_NAME = "assistantV3MonitorsScope"
    private const val ALERT_LEDGER_PREFS = "assistant_v3_alert_ledger"

    /**
     * Shared per-drive alert ledger for leave and running-late alerts (unconfirmed requirement:
     * no repeat after an app restart mid-drive). Stores only SHA-256 hashes, cleared on drive start.
     */
    @Provides
    @Singleton
    fun provideProactiveAlertLedger(@ApplicationContext context: Context): ProactiveAlertLedger =
        ProactiveAlertLedger(context.getSharedPreferences(ALERT_LEDGER_PREFS, Context.MODE_PRIVATE))

    /** Coroutine scope of the monitors' signal-event and tick collectors. */
    @Provides
    @Singleton
    @Named(SCOPE_NAME)
    fun provideMonitorsScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, SCOPE_NAME),
    )

    /** The started leave-time monitor, installed as the briefing's leave-at-start source. */
    @Provides
    @Singleton
    fun provideLeaveTimeMonitor(
        inputs: LeaveTimeMonitorInputs,
        briefing: BriefingComposer,
        cardText: Provider<BriefingCardStrings>,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): LeaveTimeMonitor {
        val monitor = LeaveTimeMonitor(
            settings = inputs.settings,
            initiativeEngine = inputs.initiativeEngine,
            feed = inputs.feed,
            signals = inputs.signals,
            calendarService = inputs.calendarService,
            navStore = inputs.navStore,
            conversationStore = inputs.conversationStore,
            clock = { inputs.phoneTime.phoneNowMs() },
            zone = { inputs.phoneTime.calendarZone() },
            phoneContent = inputs.phoneContent,
            phoneData = CalendarPhoneDataReadiness(
                inputs.pairingStore,
                inputs.calendarService,
                inputs.calendarCache,
            ),
            alertLedger = inputs.alertLedger,
            cardText = { cardText.get() },
            elapsedClock = SystemClock::elapsedRealtime,
        )
        monitor.start(scope)
        briefing.setLeaveStartSource(monitor)
        return monitor
    }

    /** The started running-late monitor. */
    @Provides
    @Singleton
    fun provideRunningLateMonitor(
        inputs: RunningLateMonitorInputs,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): RunningLateMonitor {
        val monitor = RunningLateMonitor(
            settings = inputs.settings,
            initiativeEngine = inputs.initiativeEngine,
            feed = inputs.feed,
            signals = inputs.signals,
            calendarService = inputs.calendarService,
            navStore = inputs.navStore,
            travelTime = inputs.travelTime,
            conversationStore = inputs.conversationStore,
            linkMessages = inputs.linkMessages,
            linkContacts = inputs.linkContacts,
            contactsPort = inputs.contactsPort,
            placeSearch = inputs.placeSearch,
            calendarCache = inputs.calendarCache,
            clock = { inputs.phoneTime.phoneNowMs() },
            zone = { inputs.phoneTime.calendarZone() },
            phoneContent = inputs.phoneContent,
            confirmationCards = inputs.confirmationCards,
            alertLedger = inputs.alertLedger,
        )
        monitor.start(scope)
        return monitor
    }
}

/** Collaborators of [AssistantV3MonitorsModule.provideLeaveTimeMonitor]. */
@Suppress("LongParameterList") // one seam per monitor input; bundled so the Hilt provider stays small
class LeaveTimeMonitorInputs @Inject constructor(
    val settings: AssistantSettings,
    val initiativeEngine: InitiativeEngine,
    val feed: CarSignalsFeed,
    val signals: CarSignalsPort,
    val calendarService: CalendarService,
    val navStore: NavigationStateStore,
    val conversationStore: ConversationStore,
    val phoneTime: PhoneTimeSource,
    val phoneContent: PhoneContentAccess,
    val calendarCache: LinkCalendarCache,
    val pairingStore: LinkPairingStore,
    val alertLedger: ProactiveAlertLedger,
)

/** Collaborators of [AssistantV3MonitorsModule.provideRunningLateMonitor]. */
@Suppress("LongParameterList") // one seam per monitor input; bundled so the Hilt provider stays small
class RunningLateMonitorInputs @Inject constructor(
    val settings: AssistantSettings,
    val initiativeEngine: InitiativeEngine,
    val feed: CarSignalsFeed,
    val signals: CarSignalsPort,
    val calendarService: CalendarService,
    val navStore: NavigationStateStore,
    val travelTime: TravelTimePort,
    val conversationStore: ConversationStore,
    val linkMessages: LinkMessagesSource,
    val linkContacts: LinkContactsSource,
    val contactsPort: ContactsPort,
    val placeSearch: PlaceSearchPort,
    val calendarCache: LinkCalendarCache,
    val phoneTime: PhoneTimeSource,
    val phoneContent: PhoneContentAccess,
    val confirmationCards: ConfirmationCardFactory,
    val alertLedger: ProactiveAlertLedger,
)
