package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.services.ProactiveAlertLedger
import com.bydmate.app.assistant.services.TripCompanion
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.data.repository.TripRepository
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
import javax.inject.Singleton

/**
 * Wiring of the trip companion (P13-U3; Section 4.9.4): [TripCompanion] and its own coroutine
 * scope for the [CarSignalsPort], [CarSignalsFeed] and route collectors.
 *
 * The provider starts the service in its scope, but Hilt singletons are lazy: the app entry
 * point must inject [TripCompanion] at launch (like the other self-starting v3 services) so the
 * break, route-start and arrival evaluations are live before the first voice session.
 *
 * Clock and zone basis: the trip companion runs on the phone-aligned [PhoneTimeSource] and the
 * phone-reported zone supplier ([PhoneTimeSource.calendarZone]), the same reference as the
 * initiative engine's expiry stamps, the briefing and the other proactive services, so its
 * route-start and arrival timestamps and its clock-text formatting agree with them (plan F-21,
 * PRO-17: the zone is supplied per call, never read once before the phone connects).
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3TripCompanionModule {

    private const val SCOPE_NAME = "assistantV3TripCompanionScope"

    /** Coroutine scope of the trip companion's signal, event and tick collectors. */
    @Provides
    @Singleton
    @Named(SCOPE_NAME)
    fun provideTripCompanionScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, SCOPE_NAME),
    )

    /** The started trip companion (Section 4.9.4). */
    @Provides
    @Singleton
    fun provideTripCompanion(
        inputs: TripCompanionInputs,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): TripCompanion {
        val companion = TripCompanion(
            settings = inputs.settings,
            initiativeEngine = inputs.initiativeEngine,
            feed = inputs.feed,
            signals = inputs.signals,
            navStore = inputs.navStore,
            weather = inputs.weather,
            travelTime = inputs.travelTime,
            tripRepository = inputs.tripRepository,
            conversationStore = inputs.conversationStore,
            clock = { inputs.phoneTime.phoneNowMs() },
            zone = { inputs.phoneTime.calendarZone() },
            alertLedger = inputs.alertLedger,
        )
        companion.start(scope)
        return companion
    }
}

/** Collaborators of [AssistantV3TripCompanionModule.provideTripCompanion]. */
@Suppress("LongParameterList") // one seam per trip-companion input; bundled so the Hilt provider stays small
class TripCompanionInputs @Inject constructor(
    val settings: AssistantSettings,
    val initiativeEngine: InitiativeEngine,
    val feed: CarSignalsFeed,
    val signals: CarSignalsPort,
    val navStore: NavigationStateStore,
    val weather: WeatherPort,
    val travelTime: TravelTimePort,
    val tripRepository: TripRepository,
    val conversationStore: ConversationStore,
    val phoneTime: PhoneTimeSource,
    val alertLedger: ProactiveAlertLedger,
)
