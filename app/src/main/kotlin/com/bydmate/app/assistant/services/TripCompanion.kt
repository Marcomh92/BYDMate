package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.parseRouteCoordinates
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativeOffer
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherHours
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.service.TrackingService
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.weatherWords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The trip companion (Section 4.9.4): four independent proactive features, each gated by its own
 * [AssistantSettings] switch (all off by default) and delivered through [InitiativeEngine] as P2
 * initiatives. The engine owns priority, holds, rate limits, dedupe, "be quiet", expiry and the
 * SYSTEM turn recording; this class only decides when an initiative exists.
 *
 * - **Break reminder** (`proactive_break`, `proactive_break_hours`): on the [CarSignalsPort]
 *   drive clock (speed above 5 km/h accumulates, a stop of at least 15 minutes resets it). Fires
 *   once per threshold crossing and re-arms only after the clock drops below the threshold (the
 *   stop reset). The phrase is a `BREAK` initiative with an [InitiativeOffer], so
 *   [Initiative.asksQuestion] is true even though the template ends with a sentence period: the
 *   question listening window opens and a "yes" becomes a VOICE turn that sees the trigger and
 *   the question.
 * - **Closing-time warning** (`proactive_closing`): at the start of an assistant-started route
 *   ([NavigationStateStore]) whose current target resolves to a place entity with a closing
 *   time, when the ETA is at or after the closing time or less than 10 minutes before it. A place
 *   that is closed for the rest of the day at route start counts as after closing, while a place
 *   that opens later today is checked against that next closing; an overnight closing clock
 *   (earlier than the route-start clock) resolves to the next day. A place known closed for the
 *   rest of the day with no closing clock warns "closed today" instead (PRO-18).
 * - **Destination weather** (`proactive_weather`): at route start, with an ETA of at least 20
 *   minutes and a known destination, using the current stop's coordinates and label so the place
 *   and arrival time stay together and a bare country name is never geocoded (PRO-06); hourly
 *   data around the arrival instant ([WeatherHours.around]). Heavy rain, snow, thunderstorms, at
 *   most 0 C with precipitation and gusts of at least 60 km/h are notable; light rain is not.
 * - **Arrival summary** (`proactive_arrival_summary`): on [CarSignalEvent.Park] after a drive
 *   clock of at least 10 minutes, from the live trip distance and energy ([LiveTripValues]): the
 *   last non-null snapshot retained from the signal stream (by default read from
 *   [TrackingService]'s session flows, which are rewritten and may be cleared on the park sample
 *   itself), otherwise the value read at park, compared with
 *   [TripRepository.getEmaConsumption]. At most one arrival summary per drive (PRO-05).
 *
 * The collectors are [CarSignalsPort.signals], [CarSignalsPort.events] and
 * [CarSignalsFeed.ticks]; there is no polling loop. The route-start checks run on a feed tick when
 * a new route key appears and retry on later ticks for up to [ROUTE_START_RETRY_MS] while the ETA
 * is still unknown (for example while navigation guidance has not started yet), without asking
 * the travel-time port more than once per route. A multi-stop plan evaluates only the stop Maps
 * is guiding to; a coordinate-less stop is never replaced by the final destination.
 */
@Suppress("LongParameterList", "TooManyFunctions") // one collaborator per input; one small handler per feature
class TripCompanion(
    private val settings: AssistantSettings,
    private val initiativeEngine: InitiativeEngine,
    private val feed: CarSignalsFeed,
    private val signals: CarSignalsPort,
    private val navStore: NavigationStateStore,
    private val weather: WeatherPort,
    private val travelTime: TravelTimePort,
    private val tripRepository: TripRepository,
    private val conversationStore: ConversationStore,
    /**
     * Clock of route-start, break and arrival timestamps; production passes the phone-aligned
     * clock, the same reference as the initiative engine's expiry stamps (plan F-21).
     */
    private val clock: () -> Long = System::currentTimeMillis,
    private val phrases: PhraseCatalog = PhraseCatalog(),
    private val liveTrip: () -> LiveTripValues? = { readTrackingLiveTrip() },
    /**
     * Zone of clock-text formatting and opening-hours comparison; production passes a supplier
     * over the phone-reported zone, matching the phone-aligned [clock] (plan F-21, PRO-17).
     */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    /**
     * Per-drive alert ledger shared with the proactive monitors. Stores only hashes of
     * content-free keys so an alert already given on this drive is not repeated after an app
     * restart mid-drive.
     */
    private val alertLedger: ProactiveAlertLedger = ProactiveAlertLedger(),
    /** Says when the hub last reported its ETA, so a replaced route's figure is not used. */
    private val navSnapshot: () -> NavGuidanceHub.Snapshot = { NavGuidanceHub.snapshot() },
) {

    /**
     * Running trip values at park, read from [TrackingService]'s live session flows.
     *
     * @param wholeSession false when the odometer/energy baselines do not cover the whole session,
     *   so the values describe less than the drive since start and no summary is produced.
     */
    data class LiveTripValues(
        val distanceKm: Double,
        val kwhConsumed: Double,
        val sessionStartedAtMs: Long? = null,
        val wholeSession: Boolean = true,
    )

    private data class RouteKey(val providerId: String, val startedAtMs: Long)

    private data class Target(
        val label: String,
        val lat: Double?,
        val lon: Double?,
        val routingText: String?,
    )

    private data class ClosingClock(val minutes: Int, val closedNow: Boolean)

    private data class HourRange(val start: Int, val finish: Int)

    private data class ArrivalSummary(
        val distanceKm: Int,
        val consumption: Double,
        val average: Double,
        val percent: Int,
    )

    private val started = AtomicBoolean(false)
    private val breakLock = Any()
    private val routeLock = Any()
    private var breakFired = false
    private var breakCycle = 0
    private var lastRouteKey: RouteKey? = null
    private var pendingRouteKey: RouteKey? = null
    private var pendingSinceMs = 0L
    private var travelTimeTriedKey: RouteKey? = null

    @Volatile
    private var lastLiveTrip: LiveTripValues? = null
    private var arrivalSummaryDone = false

    /**
     * Subscribes to the signal state, signal events and feed ticks in [scope] for the process
     * lifetime; a second call is a no-op.
     */
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { signals.signals.collect { onCarSignals(it) } }
        scope.launch { signals.events.collect { onSignalEvent(it) } }
        scope.launch { feed.ticks.collect { onTick(it) } }
    }

    /**
     * Applies the drive clock of one signal snapshot and retains the newest non-null live trip
     * snapshot for the arrival summary: submits the break reminder when the clock crosses
     * `proactive_break_hours` and re-arms the crossing after a stop reset. Public for tests and
     * direct drivers.
     */
    fun onCarSignals(sig: CarSignals) {
        retainLiveTrip()
        if (!settings.proactiveBreak()) {
            synchronized(breakLock) {
                if (sig.driveMillis == 0L && breakFired) {
                    breakFired = false
                    breakCycle++
                }
            }
            return
        }
        val hours = settings.proactiveBreakHours()
        val thresholdMs = (hours.toDouble() * HOUR_MS).roundToLong()
        val cycle = synchronized(breakLock) {
            if (sig.driveMillis < thresholdMs) {
                if (breakFired) {
                    breakFired = false
                    breakCycle++
                }
                null
            } else if (breakFired) {
                null
            } else {
                breakFired = true
                breakCycle
            }
        } ?: return
        submitBreak(cycle, hours)
    }

    /**
     * Applies one car signal event: a [CarSignalEvent.Park] evaluates the arrival summary at most
     * once per drive; a new drive start or car off re-arms it. Public for tests and direct drivers.
     */
    suspend fun onSignalEvent(event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start -> {
                synchronized(routeLock) {
                    arrivalSummaryDone = false
                }
                alertLedger.clearDrive(event.atMs)
            }
            is CarSignalEvent.Off -> synchronized(routeLock) {
                arrivalSummaryDone = false
            }
            is CarSignalEvent.Park -> onPark(clock())
            is CarSignalEvent.Arrival -> Unit
        }
    }

    /**
     * Applies one feed tick: detects a new assistant-started route and evaluates the route-start
     * features (closing-time warning and destination weather). Public for tests and direct
     * drivers.
     */
    suspend fun onTick(tick: CarSignalsTick) {
        val route = navStore.current()
        if (route == null) {
            synchronized(routeLock) {
                lastRouteKey = null
                pendingRouteKey = null
                travelTimeTriedKey = null
            }
            return
        }
        val now = clock()
        val key = RouteKey(route.providerId, route.startedAtMs)
        val due = synchronized(routeLock) {
            if (key != lastRouteKey) {
                lastRouteKey = key
                pendingRouteKey = key
                pendingSinceMs = now
            }
            key == pendingRouteKey
        }
        if (!due) return
        val done = evaluateRouteStart(route, tick, now)
        synchronized(routeLock) {
            if (done || now - pendingSinceMs >= ROUTE_START_RETRY_MS) pendingRouteKey = null
        }
    }

    private fun submitBreak(cycle: Int, hours: Float) {
        val now = clock()
        val language = settings.voiceLanguage()
        val text = breakReminderText(language, hours)
        val initiative = Initiative(
            id = "trip-break-$cycle-$now",
            kind = InitiativeKind.BREAK,
            text = text,
            // The template ends with a sentence period, so the offer carries the question that
            // opens the post-speech QUESTION listening window (Section 4.8.5).
            offer = InitiativeOffer(question = text),
            createdAtMs = now,
            // One per threshold crossing; the cycle changes after a stop reset, so the engine's
            // per-drive dedupe does not drop the next crossing of the same drive.
            dedupeKey = "break:$cycle",
            onDropped = { rearmBreak(cycle) },
        )
        initiativeEngine.submit(initiative)
    }

    /** Lets the next signal snapshot offer the break of [cycle] again while it is still due. */
    private fun rearmBreak(cycle: Int) {
        synchronized(breakLock) { if (breakCycle == cycle) breakFired = false }
    }

    /** Break reminder for [hours] of driving; the catalog formats a fractional value in the language's decimal style. */
    private fun breakReminderText(language: VoiceLanguage, hours: Float): String =
        phrases.breakReminder(language, hours)

    /**
     * Evaluates the route-start features once the arrival time is known. Returns false while the
     * ETA is still unknown and the caller may retry on a later tick.
     */
    private suspend fun evaluateRouteStart(
        route: NavigationStateStore.Route,
        tick: CarSignalsTick,
        now: Long,
    ): Boolean {
        val closingEnabled = settings.proactiveClosing()
        val target = destinationTarget(route)
        val weatherEnabled = settings.proactiveWeather() && hasKnownDestination(target)
        if (!closingEnabled && !weatherEnabled) return true
        val arrivalMs = resolveArrivalMs(route, target, tick, now) ?: return false
        if (closingEnabled) evaluateClosingTime(route, target, now, arrivalMs)
        if (weatherEnabled) evaluateDestinationWeather(route, target, now, arrivalMs)
        return true
    }

    private fun evaluateClosingTime(
        route: NavigationStateStore.Route,
        target: Target,
        now: Long,
        arrivalMs: Long,
    ) {
        val place = findPlace(target) ?: return
        val closing = closingOf(place, now)
        if (closing == null) {
            if (isClosedToday(place, now)) submitClosedToday(route, place, now)
            return
        }
        if (!isClosingWarningDue(closing, now, arrivalMs)) return
        val alertKey = "closing:${place.ref.value}"
        if (alertLedger.wasAlerted(alertKey)) return
        val text = phrases.closingTime(
            language = settings.voiceLanguage(),
            place = place.name,
            closesAt = clockText(closing.minutes),
            arrivalAt = formatArrivalClock(arrivalMs),
        )
        val initiative = Initiative(
            id = "trip-closing-${route.startedAtMs}-$now",
            kind = InitiativeKind.CLOSING_TIME,
            text = text,
            triggerAttributes = mapOf(ATTR_REF to place.ref.value),
            createdAtMs = now,
            dedupeKey = "closing:${place.ref.value}",
            // D-9: the place name can come from a phone/calendar-backed place or route.
            origin = ContentOrigin.PHONE,
            isStillValid = { isStillOnRoute(route) },
            onDropped = { alertLedger.forget(alertKey) },
        )
        if (initiativeEngine.submit(initiative)) alertLedger.markAlerted(alertKey)
    }

    /** Warns that [place] is closed for the rest of today when no closing clock is available. */
    private fun submitClosedToday(
        route: NavigationStateStore.Route,
        place: Entity.Place,
        now: Long,
    ) {
        val alertKey = "closed:${place.ref.value}"
        if (alertLedger.wasAlerted(alertKey)) return
        val text = phrases.closedToday(settings.voiceLanguage(), place.name)
        val initiative = Initiative(
            id = "trip-closed-${route.startedAtMs}-$now",
            kind = InitiativeKind.CLOSING_TIME,
            text = text,
            triggerAttributes = mapOf(ATTR_REF to place.ref.value),
            createdAtMs = now,
            dedupeKey = "closed:${place.ref.value}",
            origin = ContentOrigin.PHONE,
            isStillValid = { isStillOnRoute(route) },
            onDropped = { alertLedger.forget(alertKey) },
        )
        if (initiativeEngine.submit(initiative)) alertLedger.markAlerted(alertKey)
    }

    /**
     * True when [place] is known to be closed now with no later opening today and no closing
     * clock to report, so the warning is "closed today" rather than a closing time (PRO-18).
     */
    private fun isClosedToday(place: Entity.Place, now: Long): Boolean {
        val nowMinutes = minuteOfDay(now)
        val direct = place.closesAt?.trim()?.takeIf { it.isNotEmpty() }
        val hours = place.hours?.trim()?.takeIf { it.isNotEmpty() }
        if (hours != null) {
            val state = PlaceOpeningHours.read(hours, nowMinutes)
            if (state.openNow == false && state.opensAt == null && state.closesAt == null) return true
        }
        return place.openNow == false &&
            direct == null &&
            place.opensAt.isNullOrBlank()
    }

    @Suppress("TooGenericExceptionCaught") // a failed weather read skips the notice instead of killing the tick collector
    private suspend fun evaluateDestinationWeather(
        route: NavigationStateStore.Route,
        target: Target,
        now: Long,
        arrivalMs: Long,
    ) {
        if (arrivalMs - now < WEATHER_MIN_ETA_MS) return
        val outcome = try {
            weather.report(weatherRequestFor(target))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        val report = (outcome as? WeatherOutcome.Found)?.report ?: return
        val hours = WeatherHours.around(report.hourly, arrivalMs)
        if (hours.isEmpty()) return
        val language = settings.voiceLanguage()
        val condition = notableCondition(hours, language) ?: return
        val place = report.location.trim().ifEmpty { target.label.trim() }
        val text = phrases.destinationWeather(language, place, condition)
        val alertKey = "weather:${weatherDedupeKey(target)}"
        if (alertLedger.wasAlerted(alertKey)) return
        val initiative = Initiative(
            id = "trip-weather-${route.startedAtMs}-$now",
            kind = InitiativeKind.DESTINATION_WEATHER,
            text = text,
            createdAtMs = now,
            dedupeKey = alertKey,
            origin = ContentOrigin.PHONE,
            isStillValid = { isStillOnRoute(route) },
            onDropped = { alertLedger.forget(alertKey) },
        )
        if (initiativeEngine.submit(initiative)) alertLedger.markAlerted(alertKey)
    }

    /**
     * Weather request for [target]'s own stop: explicit coordinates and label when known, else
     * the stop's name to geocode, so the report's place and the arrival hour evaluated for that
     * stop stay together (PRO-06).
     */
    private fun weatherRequestFor(target: Target): WeatherRequest {
        val lat = target.lat
        val lon = target.lon
        if (lat != null && lon != null) {
            return WeatherRequest(
                where = WHERE_DESTINATION,
                latitude = lat,
                longitude = lon,
                locationName = target.label.trim(),
            )
        }
        return WeatherRequest(
            where = WHERE_DESTINATION,
            locationName = target.label.trim(),
            routingText = target.routingText,
        )
    }

    /** False once [route] ended or was replaced, so a held notice about it is not spoken. */
    private fun isStillOnRoute(route: NavigationStateStore.Route): Boolean =
        navStore.current()?.startedAtMs == route.startedAtMs

    /**
     * The arrival instant of the route, from the tick's live navigation ETA when guidance is
     * active, otherwise from one [TravelTimePort] estimate per route.
     */
    @Suppress("TooGenericExceptionCaught") // a failed estimate leaves the ETA unknown; a later tick may carry navdata
    private suspend fun resolveArrivalMs(
        route: NavigationStateStore.Route,
        target: Target,
        tick: CarSignalsTick,
        now: Long,
    ): Long? {
        val navEtaSeconds = tick.nav.etaSeconds
        if (tick.nav.guidanceActive && navEtaSeconds > 0 && isEtaOfRoute(route, navSnapshot())) {
            return now + navEtaSeconds * 1_000L
        }
        val key = RouteKey(route.providerId, route.startedAtMs)
        synchronized(routeLock) {
            if (travelTimeTriedKey == key) return null
            travelTimeTriedKey = key
        }
        val destination = travelDestination(target) ?: return null
        val outcome = try {
            travelTime.estimate(TravelTimeRequest(destination = destination))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val minutes = (outcome as? TravelTimeOutcome.Estimate)?.estimate?.minutes ?: return null
        if (minutes <= 0) return null
        return now + minutes * 60_000L
    }

    /** Retains the newest non-null live trip snapshot while the arrival summary is enabled. */
    private fun retainLiveTrip() {
        if (!settings.proactiveArrivalSummary()) return
        val snapshot = liveTrip() ?: return
        lastLiveTrip = snapshot
    }

    private suspend fun onPark(now: Long) {
        val retained = lastLiveTrip
        lastLiveTrip = null
        if (!settings.proactiveArrivalSummary()) return
        if (signals.current().driveMillis < ARRIVAL_MIN_DRIVE_MS) return
        // The park sample itself can rewrite or clear TrackingService's session flows; prefer the
        // value read now and fall back to the snapshot retained from the preceding signal stream.
        val live = liveTrip() ?: retained ?: return
        val firstPark = synchronized(routeLock) {
            if (arrivalSummaryDone) {
                false
            } else {
                arrivalSummaryDone = true
                true
            }
        }
        if (!firstPark) return
        submitArrivalSummary(live, now)
    }

    private suspend fun submitArrivalSummary(live: LiveTripValues, now: Long) {
        val summary = arrivalSummaryFor(live) ?: return
        val language = settings.voiceLanguage()
        val consumptionText = summary.consumption.roundToInt().toString()
        val text = if (summary.consumption < summary.average) {
            phrases.arrivalSummaryBetter(language, summary.distanceKm, consumptionText, summary.percent)
        } else {
            phrases.arrivalSummaryWorse(language, summary.distanceKm, consumptionText, summary.percent)
        }
        val alertKey = "arrival:${live.sessionStartedAtMs ?: 0L}"
        if (alertLedger.wasAlerted(alertKey)) return
        val initiative = Initiative(
            id = "trip-arrival-$now",
            kind = InitiativeKind.ARRIVAL_SUMMARY,
            text = text,
            createdAtMs = now,
            dedupeKey = "arrival:${live.sessionStartedAtMs ?: 0L}:$now",
            belongsToParking = true,
        )
        if (initiativeEngine.submit(initiative)) alertLedger.markAlerted(alertKey)
    }

    /** The rounded distance, consumption and deviation of [live] against the EMA average, when usable. */
    private suspend fun arrivalSummaryFor(live: LiveTripValues): ArrivalSummary? {
        if (!live.wholeSession || live.distanceKm <= 0.0 || live.kwhConsumed <= 0.0) return null
        val distanceKm = live.distanceKm.roundToInt()
        if (distanceKm <= 0) return null
        val consumption = live.kwhConsumed / live.distanceKm * 100.0
        if (!consumption.isFinite() || consumption <= 0.0) return null
        val average = readEmaConsumption() ?: return null
        val percent = (abs(consumption - average) / average * 100.0).roundToInt()
        if (percent <= 0) return null
        return ArrivalSummary(distanceKm, consumption, average, percent)
    }

    @Suppress("TooGenericExceptionCaught") // an unreadable average skips the summary instead of killing the event collector
    private suspend fun readEmaConsumption(): Double? = try {
        tripRepository.getEmaConsumption().takeIf { it.isFinite() && it > 0.0 }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    /**
     * The stop the route is heading to now: the current plan target using only its own data, or
     * the final destination for a single-stop route. A coordinate-less stop stays coordinate-less
     * and keeps its own routing text; the final destination never stands in for it.
     */
    private fun destinationTarget(route: NavigationStateStore.Route): Target {
        val current = route.currentTarget
        if (current != null) {
            return Target(
                label = current.label,
                lat = current.lat,
                lon = current.lon,
                routingText = current.routingText,
            )
        }
        val coords = parseRouteCoordinates(route.destination)
        return Target(
            label = route.destination,
            lat = route.destinationLat ?: coords?.first,
            lon = route.destinationLon ?: coords?.second,
            routingText = route.destinationQuery,
        )
    }

    /** True when the destination can be located: coordinates are known or a label can be resolved. */
    private fun hasKnownDestination(target: Target): Boolean =
        (target.lat != null && target.lon != null) || target.label.isNotBlank()

    private fun travelDestination(target: Target): RouteDestination? {
        val lat = target.lat
        val lon = target.lon
        if (lat != null && lon != null) return RouteDestination.Coordinates(lat, lon, target.label)
        val query = target.routingText?.trim().orEmpty()
        if (query.isEmpty()) return null
        return RouteDestination.Text(query = query, label = target.label)
    }

    /** The place entity of the live conversation the route goes to, by coordinates first, then by name. */
    private fun findPlace(target: Target): Entity.Place? {
        val entities = conversationStore.current()?.entityStore ?: return null
        val places = entities.all().filterIsInstance<Entity.Place>()
        if (places.isEmpty()) return null
        val lat = target.lat
        val lon = target.lon
        if (lat != null && lon != null) {
            matchingPlaceAt(places, lat, lon)?.let { return it }
        }
        val label = target.label.trim()
        if (label.isEmpty()) return null
        return places.firstOrNull { it.name.trim().equals(label, ignoreCase = true) }
    }

    private fun matchingPlaceAt(places: List<Entity.Place>, lat: Double, lon: Double): Entity.Place? {
        var best: Entity.Place? = null
        var bestMeters = PLACE_MATCH_RADIUS_M
        for (place in places) {
            val meters = placeDistanceMeters(place, lat, lon)
            if (meters != null && meters <= bestMeters) {
                best = place
                bestMeters = meters
            }
        }
        return best
    }

    /** Distance from [lat]/[lon] to [place], or null when the place has no coordinates. */
    private fun placeDistanceMeters(place: Entity.Place, lat: Double, lon: Double): Double? {
        val placeLat = place.lat ?: return null
        val placeLon = place.lon ?: return null
        return PlaceGeometry.distanceMeters(lat, lon, placeLat, placeLon)
    }

    /**
     * The closing clock and closed-now state of [place] at [now].
     *
     * When the place is open at [now], the clock is the end of the [Entity.Place.hours] range
     * containing [now]. When it is closed before a later opening today, the clock is the end of
     * the range that opens next, so an arrival before opening stays silent. Only a place closed
     * for the rest of the day (no later opening) is marked [ClosingClock.closedNow]. Null when
     * the place has no closing time (always open or unreadable hours).
     */
    private fun closingOf(place: Entity.Place, now: Long): ClosingClock? {
        val nowMinutes = minuteOfDay(now)
        val direct = place.closesAt?.trim()?.let(::parseClockMinutes)
        val hours = place.hours?.trim()?.takeIf { it.isNotEmpty() }
            ?: return closingDirect(direct, place.openNow)
        val state = PlaceOpeningHours.read(hours, nowMinutes)
        return when (state.openNow) {
            true -> {
                val minutes = state.closesAt?.let(::parseClockMinutes) ?: direct
                minutes?.let { ClosingClock(it, closedNow = false) }
            }
            false -> closingWhenClosed(hours, state.opensAt, nowMinutes, direct)
            null -> closingDirect(direct, place.openNow)
        }
    }

    /** The closing clock of a place without readable opening hours, from [direct] alone. */
    private fun closingDirect(direct: Int?, openNow: Boolean?): ClosingClock? {
        if (direct == null) return null
        return ClosingClock(direct, closedNow = openNow == false)
    }

    /**
     * The closing clock of a place closed at [nowMinutes]: the next closing when [opensAt] names a
     * later range today, otherwise the most recent closing with [ClosingClock.closedNow] set.
     */
    private fun closingWhenClosed(hours: String, opensAt: String?, nowMinutes: Int, direct: Int?): ClosingClock? {
        val nextClose = opensAt?.let { closingEndForStart(hours, it) }
        if (nextClose != null) return ClosingClock(nextClose, closedNow = false)
        val minutes = direct ?: closedClockMinutesFromHours(hours, nowMinutes) ?: return null
        return ClosingClock(minutes, closedNow = true)
    }

    /**
     * True when the ETA is at or after the closing instant (today's closing for a place closed for
     * the rest of the day), or within [CLOSING_WINDOW_MS] before it.
     */
    private fun isClosingWarningDue(closing: ClosingClock, now: Long, arrivalMs: Long): Boolean {
        val closingMs = if (closing.closedNow) {
            closingInstantTodayMs(now, closing.minutes)
        } else {
            closingEpochMs(now, closing.minutes)
        }
        return arrivalMs >= closingMs - CLOSING_WINDOW_MS
    }

    /** The end of the hours range that starts at [opensAt], in minutes since midnight. */
    private fun closingEndForStart(hours: String, opensAt: String): Int? {
        val openMinutes = parseClockMinutes(opensAt) ?: return null
        return hourRanges(hours).firstOrNull { it.start == openMinutes }?.finish
    }

    /** The clock of the hours range that closed most recently before [nowMinutes]. */
    private fun closedClockMinutesFromHours(hours: String, nowMinutes: Int): Int? {
        val ends = hourRanges(hours).map { it.finish }
        if (ends.isEmpty()) return null
        return ends.minByOrNull { end ->
            val endOfDay = end % MINUTES_PER_DAY
            (nowMinutes - endOfDay + MINUTES_PER_DAY) % MINUTES_PER_DAY
        }
    }

    /** The `start-end` ranges of [hours] in minutes since midnight (`24:00` as end of day). */
    private fun hourRanges(hours: String): List<HourRange> = hours.split(',').mapNotNull(::hourRangeOf)

    /** One `start-end` range of the opening-hours text, or null when the part is not a valid range. */
    private fun hourRangeOf(part: String): HourRange? {
        val segments = part.split(HOURS_RANGE_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.size != 2) return null
        val start = parseClockMinutes(segments[0]) ?: return null
        val end = parseClockMinutes(segments[1]) ?: return null
        val finish = if (end == 0) MINUTES_PER_DAY else end
        if (finish == start) return null
        return HourRange(start, finish)
    }

    /**
     * The instant of the closing clock for a route starting at [now]: today when the clock is
     * still ahead, the next day when it is earlier than [now]'s clock (a range closing after
     * midnight). `24:00` closes at the following midnight.
     */
    private fun closingEpochMs(now: Long, closingMinutes: Int): Long {
        val today = Instant.ofEpochMilli(now).atZone(zone()).toLocalDate()
        val closeDate = if (closingMinutes < minuteOfDay(now)) today.plusDays(1) else today
        return instantAt(closeDate, closingMinutes)
    }

    /** [closingMinutes] on [now]'s local date; `24:00` is the following midnight. */
    private fun closingInstantTodayMs(now: Long, closingMinutes: Int): Long =
        instantAt(Instant.ofEpochMilli(now).atZone(zone()).toLocalDate(), closingMinutes)

    private fun instantAt(date: LocalDate, closingMinutes: Int): Long {
        if (closingMinutes >= MINUTES_PER_DAY) {
            return date.plusDays(1).atStartOfDay(zone()).toInstant().toEpochMilli()
        }
        val local = date.atTime(closingMinutes / MINUTES_PER_HOUR, closingMinutes % MINUTES_PER_HOUR)
        return local.atZone(zone()).toInstant().toEpochMilli()
    }

    private fun minuteOfDay(now: Long): Int {
        val time = Instant.ofEpochMilli(now).atZone(zone()).toLocalTime()
        return time.hour * MINUTES_PER_HOUR + time.minute
    }

    private fun formatArrivalClock(atMs: Long): String =
        CLOCK_FORMAT.format(Instant.ofEpochMilli(atMs).atZone(zone()))

    private fun weatherDedupeKey(target: Target): String {
        val label = target.label.trim().lowercase(Locale.ROOT)
        if (label.isNotEmpty()) return label
        return "${target.lat},${target.lon}"
    }
}

/** Reads the live trip values from [TrackingService]'s session flows; null when any is unready. */
private fun readTrackingLiveTrip(): TripCompanion.LiveTripValues? {
    val distanceKm = TrackingService.tripDistanceKm.value ?: return null
    val kwhConsumed = TrackingService.tripKwhConsumed.value ?: return null
    return TripCompanion.LiveTripValues(
        distanceKm = distanceKm,
        kwhConsumed = kwhConsumed,
        sessionStartedAtMs = TrackingService.sessionStartedAt.value,
        wholeSession = TrackingService.liveWholeSession.value,
    )
}

/** One notable weather condition of an hour, with the severity used to pick across arrival hours. */
private data class Notable(val severity: Int, val label: String)

/** Picks the most severe notable condition among [hours]; null when none is notable. */
private fun notableCondition(hours: List<WeatherHour>, language: VoiceLanguage): String? {
    var best: Notable? = null
    for (hour in hours) {
        val candidate = notableConditionOf(hour, language) ?: continue
        if (best == null || candidate.severity > best.severity) best = candidate
    }
    return best?.label
}

/**
 * Maps one hourly forecast entry to its notable condition (Section 4.9.4): thunderstorms, snow,
 * heavy rain, at most 0 C with precipitation, or gusts of at least 60 km/h. Slight or moderate
 * rain alone is not notable.
 */
private fun notableConditionOf(hour: WeatherHour, language: VoiceLanguage): Notable? {
    val code = hour.weatherCode
    return when {
        code in THUNDERSTORM_CODES -> Notable(SEVERITY_THUNDERSTORM, wmoCondition(code, hour, language))
        code in SNOW_CODES -> Notable(SEVERITY_SNOW, wmoCondition(code, hour, language))
        code in HEAVY_RAIN_CODES -> Notable(SEVERITY_HEAVY_RAIN, wmoCondition(code, hour, language))
        isFreezingPrecipitation(hour) -> Notable(
            SEVERITY_FREEZING_PRECIPITATION,
            freezingCondition(code, hour, language),
        )
        isGusty(hour) -> Notable(SEVERITY_GUSTS, sentenceCase(weatherWords(language).gust, language))
        else -> null
    }
}

/** Localized WMO label for [language]; [hour] text is the fallback when no code is present. */
private fun wmoCondition(code: Int?, hour: WeatherHour, language: VoiceLanguage): String {
    val label = if (code != null) WeatherClient.wmoText(code, language) else hour.text.trim()
    return sentenceCase(label, language)
}

private fun freezingCondition(code: Int?, hour: WeatherHour, language: VoiceLanguage): String {
    val label = if (code != null) WeatherClient.wmoText(code, language) else hour.text.trim()
    return sentenceCase(label.ifEmpty { weatherWords(language).ice }, language)
}

private fun isFreezingPrecipitation(hour: WeatherHour): Boolean {
    val tempC = hour.tempC ?: return false
    if (tempC > FREEZING_MAX_TEMP_C) return false
    val precipitationMm = hour.precipitationMm ?: 0.0
    return precipitationMm > 0.0 || hour.weatherCode in PRECIPITATION_CODES
}

private fun isGusty(hour: WeatherHour): Boolean {
    val gustMs = hour.gustMs ?: return false
    return gustMs * KMH_PER_MS >= GUST_KMH
}

/** Capitalizes the condition only for English, whose phrase template starts with `{condition}`. */
private fun sentenceCase(label: String, language: VoiceLanguage): String =
    if (language == VoiceLanguage.EN) label.replaceFirstChar { it.uppercase(Locale.ROOT) } else label

/**
 * Parses an `HH:mm` 24-hour clock into minutes since midnight; `24:00` is the end of the day
 * ([MINUTES_PER_DAY]); null when not a valid clock.
 */
private fun parseClockMinutes(text: String): Int? {
    val match = CLOCK_PATTERN.matchEntire(text.trim()) ?: return null
    val hour = match.groupValues[1].toInt()
    val minute = match.groupValues[2].toInt()
    if (minute !in 0..59) return null
    if (hour == MINUTES_PER_DAY / MINUTES_PER_HOUR && minute == 0) return MINUTES_PER_DAY
    if (hour !in 0..23) return null
    return hour * MINUTES_PER_HOUR + minute
}

/**
 * Formats minutes since midnight as `HH:mm`; [MINUTES_PER_DAY] (end of day) renders as the next
 * midnight `00:00`.
 */
private fun clockText(minutes: Int): String {
    val normalized = minutes % MINUTES_PER_DAY
    return String.format(Locale.ROOT, "%02d:%02d", normalized / MINUTES_PER_HOUR, normalized % MINUTES_PER_HOUR)
}

private const val HOUR_MS = 3_600_000.0
private const val MINUTES_PER_HOUR = 60
private const val MINUTES_PER_DAY = 24 * MINUTES_PER_HOUR
private const val CLOSING_WINDOW_MS = 10 * 60_000L
private const val ARRIVAL_MIN_DRIVE_MS = 10 * 60_000L
private const val WEATHER_MIN_ETA_MS = 20 * 60_000L
private const val ROUTE_START_RETRY_MS = 60_000L
private const val PLACE_MATCH_RADIUS_M = 150.0
private const val GUST_KMH = 60.0
private const val KMH_PER_MS = 3.6
private const val FREEZING_MAX_TEMP_C = 0.0
private const val ATTR_REF = "ref"
private const val WHERE_DESTINATION = "destination"

private const val SEVERITY_GUSTS = 1
private const val SEVERITY_FREEZING_PRECIPITATION = 2
private const val SEVERITY_HEAVY_RAIN = 3
private const val SEVERITY_SNOW = 4
private const val SEVERITY_THUNDERSTORM = 5

private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val CLOCK_PATTERN = Regex("""^(\d{1,2}):(\d{2})$""")
private val HOURS_RANGE_SPLIT = Regex("[\u2013\u2014\u2212-]")

/** WMO thunderstorm codes: thunderstorm, with slight hail, with heavy hail. */
private val THUNDERSTORM_CODES = setOf(95, 96, 99)

/** WMO snow codes: slight, moderate, heavy snow, snow grains and snow showers. */
private val SNOW_CODES = setOf(71, 73, 75, 77, 85, 86)

/** WMO heavy rain codes: heavy rain, heavy freezing rain and violent rain showers. */
private val HEAVY_RAIN_CODES = setOf(65, 67, 82)

/** WMO codes that carry any precipitation (drizzle, rain, freezing rain, snow, showers, thunderstorms). */
private val PRECIPITATION_CODES = setOf(
    51, 53, 55, 56, 57,
    61, 63, 65, 66, 67,
    71, 73, 75, 77,
    80, 81, 82,
    85, 86,
    95, 96, 99,
)
