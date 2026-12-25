package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.place.TravelBasis
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDecision
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.services.BriefingAgendaSource
import com.bydmate.app.assistant.services.BriefingCardStrings
import com.bydmate.app.assistant.services.BriefingComposer
import com.bydmate.app.assistant.services.BriefingOptions
import com.bydmate.app.assistant.services.BriefingRangeCheck
import com.bydmate.app.assistant.services.BriefingReminder
import com.bydmate.app.assistant.services.BriefingRemindersSource
import com.bydmate.app.assistant.services.BriefingRoute
import com.bydmate.app.assistant.services.BriefingRouteDistance
import com.bydmate.app.assistant.services.BriefingSources
import com.bydmate.app.assistant.services.CalendarPhoneDataReadiness
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.voice.TtsEngine
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

/** Name of the [CoroutineScope] that collects car start edges for [BriefingComposer]. */
const val BRIEFING_SCOPE_NAME = "assistantV3BriefingScope"

/**
 * Wiring of the drive-start briefing (P13-U1; Section 4.9.1).
 *
 * [BriefingComposer] is a singleton whose provider also starts its signal collector on
 * [BRIEFING_SCOPE_NAME]. Hilt singletons are lazy and [CarSignalsPort.events] has no replay, so
 * the app entry point must inject the composer at launch (like the other self-starting proactive
 * singletons) before the first car start arrives. P13-U2 plugs leave-at-start in by calling
 * [BriefingComposer.setLeaveStartSource].
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3BriefingModule {

    @Provides
    @Singleton
    @Named(BRIEFING_SCOPE_NAME)
    fun provideBriefingScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, BRIEFING_SCOPE_NAME),
    )

    @Provides
    fun provideBriefingCardStrings(@ApplicationContext context: Context): BriefingCardStrings {
        val resources = context.appLocalizedContext().resources
        val notNow = resources.getString(R.string.assistant_v3_briefing_not_now)
        return BriefingCardStrings(
            title = resources.getString(R.string.assistant_v3_briefing_title),
            temperatureLabel = resources.getString(R.string.assistant_v3_briefing_temperature),
            nextEventLabel = resources.getString(R.string.assistant_v3_briefing_next_event),
            batteryLabel = resources.getString(R.string.assistant_v3_briefing_battery),
            navigateButton = resources.getString(R.string.assistant_card_action_navigate),
            navigateSayPrefix = resources.getString(R.string.assistant_v3_briefing_navigate_say),
            notNowButton = notNow,
            notNowSay = notNow,
        )
    }

    @Provides
    @Singleton
    fun provideBriefingAgendaSource(calendar: CalendarService): BriefingAgendaSource =
        BriefingAgendaSource { fromMs, toMs, entities ->
            calendar.readAgenda(
                fromMs = fromMs,
                toMs = toMs,
                query = null,
                limit = CalendarService.CONTEXT_EVENT_LIMIT,
                store = entities,
                turnId = 0L,
            )
        }

    @Provides
    @Singleton
    fun provideBriefingRemindersSource(
        repository: ReminderRepository,
        reminders: ReminderService,
    ): BriefingRemindersSource = BriefingRemindersSource { fromMs, toMs, entities ->
        repository.activeTimeIndexed()
            .filter { row -> row.atMs?.let { atMs -> atMs in fromMs until toMs } == true }
            .sortedBy { row -> row.atMs }
            .map { row ->
                val view = reminders.view(entities, row, 0L)
                BriefingReminder(ref = view.ref.value, text = view.text, atMs = row.atMs ?: 0L)
            }
    }

    @Provides
    @Singleton
    fun provideBriefingRoute(
        placeTravelTime: PlaceTravelTime,
        rangeAssessor: RangeAssessor,
        settings: AssistantSettings,
    ): BriefingRoute = BriefingRoute(
        distance = BriefingRouteDistance { origin, destination ->
            val estimate = placeTravelTime.estimate(
                origin = RouteAnchor(origin.lat, origin.lon),
                destination = RouteAnchor(destination.lat, destination.lon),
                mapsApiKey = mapsApiKeyOrEmpty(settings),
            )
            val meters = estimate.meters
            if (estimate.basis == TravelBasis.TRAFFIC_AWARE && meters != null && meters > 0) {
                meters.toDouble()
            } else {
                val straightMeters = PlaceGeometry.distanceMeters(
                    origin.lat,
                    origin.lon,
                    destination.lat,
                    destination.lon,
                )
                straightMeters * RangeAssessor.ROAD_FACTOR
            }
        },
        range = BriefingRangeCheck { distanceKm -> rangeAssessor.forDistance(distanceKm) },
    )

    @Provides
    @Singleton
    fun provideBriefingSources(
        weather: WeatherPort,
        agenda: BriefingAgendaSource,
        reminders: BriefingRemindersSource,
        unread: UnreadThreadsSource,
        route: BriefingRoute,
    ): BriefingSources = BriefingSources(
        weather = weather,
        agenda = agenda,
        reminders = reminders,
        unread = unread,
        route = route,
    )

    @Provides
    @Singleton
    @Suppress("LongParameterList") // DI provider: each collaborator is its own Hilt binding
    fun provideBriefingComposer(
        settings: AssistantSettings,
        signals: CarSignalsPort,
        conversations: ConversationStore,
        sources: BriefingSources,
        runtime: BriefingRuntime,
        phoneContent: PhoneContentAccess,
        calendarCache: LinkCalendarCache,
        pairingStore: LinkPairingStore,
        calendarService: CalendarService,
        linkClient: LinkClient,
    ): BriefingComposer {
        val composer = BriefingComposer(
            settings = settings,
            signals = signals,
            conversations = conversations,
            sources = sources,
            submit = runtime.submit,
            options = runtime.options,
            withdraw = runtime.withdraw,
            phoneContent = phoneContent,
            phoneData = CalendarPhoneDataReadiness(pairingStore, calendarService, calendarCache, linkClient.state),
            delivery = runtime.awaitDelivery,
        )
        composer.start(runtime.scope)
        return composer
    }
}

/**
 * Initiative submitter/withdrawal, card texts, TTS readiness, clock, zone and collector scope of
 * [BriefingComposer]. The clock is the phone-aligned [PhoneTimeSource.phoneNowMs] and the zone is
 * the phone-reported [PhoneTimeSource.calendarZone] (plan F-21), matching `LeaveTimeMonitor`,
 * `CalendarService` and the initiative engine's own clock, which is the same phone-aligned
 * instant: the briefing's
 * `nowMs`, its contribution window and its `createdAtMs`/`expiresAtMs` expiry therefore all use
 * one reference, so a head-unit wall-clock skew cannot make the engine drop or extend a briefing.
 */
class BriefingRuntime @Inject constructor(
    initiatives: InitiativeEngine,
    cardText: Provider<BriefingCardStrings>,
    tts: TtsEngine,
    phoneTime: PhoneTimeSource,
    @Named(BRIEFING_SCOPE_NAME) val scope: CoroutineScope,
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(BRIEFING_PREFS, Context.MODE_PRIVATE)

    val submit: (Initiative) -> Boolean = { initiative -> initiatives.submit(initiative) }
    /** Drops a queued briefing when the car turns off before it is delivered. */
    val withdraw: (String) -> Unit = { id -> initiatives.cancel(id, "car_off") }

    /** Waits until the queued briefing [id] leaves the queue; true when it was spoken or shown. */
    val awaitDelivery: suspend (String) -> Boolean = { id ->
        while (initiatives.pendingSnapshot().any { it.id == id }) delay(DELIVERY_POLL_MS)
        initiatives.diagnostics.snapshot().any { it is InitiativeDecision.Delivered && it.id == id }
    }

    val options: BriefingOptions = BriefingOptions(
        cardText = { cardText.get() },
        ttsReady = { tts.isReady() },
        clock = { phoneTime.phoneNowMs() },
        zone = { phoneTime.calendarZone() },
        owedDay = { prefs.getString(KEY_OWED_DAY, null) },
        storeOwedDay = { day -> prefs.edit().putString(KEY_OWED_DAY, day).apply() },
    )
}

private const val BRIEFING_PREFS = "assistant_v3_briefing"
private const val KEY_OWED_DAY = "owed_day"
private const val DELIVERY_POLL_MS = 500L

/**
 * The phone's time zone when the link reported one; the head-unit zone otherwise (F-21).
 * Shared by the briefing and trip-companion wiring so both format local times in one zone.
 */
internal fun phoneZoneOf(clockSync: LinkClockSync): ZoneId =
    clockSync.phoneTz()?.let { tz -> runCatching { ZoneId.of(tz) }.getOrNull() } ?: ZoneId.systemDefault()

@Suppress("TooGenericExceptionCaught") // an unreadable Maps key falls back to the straight-line estimate
private suspend fun mapsApiKeyOrEmpty(settings: AssistantSettings): String = try {
    settings.googleMapsApiKey().trim()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    ""
}
