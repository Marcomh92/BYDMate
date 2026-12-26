package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.capabilities.calendar.effectiveCalendarDetailLevel
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.InfoMetric
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.BriefingWhen
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.ProjectedEvent
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDeliveryMode
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.ReadEvent
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherHours
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTracker
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.ProactiveWords
import com.bydmate.app.voice.proactiveWords
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The leave-at-start sentence merged into a briefing that runs (Section 4.9.2).
 *
 * [triggerLine] is a complete trusted data line for the `<system_trigger>` body (for example
 * `leave: e1 ...`); it must never carry third-party text. [spoken] is the localized question
 * (for example the text of [PhraseCatalog.leaveAway]) appended to the template fallback.
 * [eventRef] is the located event the card's Navigate button targets; [untrustedBlocks] carries
 * the third-party title/place block of an invitation, already sanitized and without
 * `<untrusted>` tags.
 */
data class BriefingLeaveStart(
    val triggerLine: String,
    val spoken: String,
    val eventRef: EntityRef? = null,
    val untrustedBlocks: List<String> = emptyList(),
)

/**
 * Optional source of the leave-at-start contribution merged into the drive-start briefing
 * (Section 4.9.2), installed by P13-U2's LeaveTimeMonitor through
 * [BriefingComposer.setLeaveStartSource].
 *
 * Protocol for one car start:
 * 1. [onBriefingPending] fires when the start's handling coroutine begins, before the trigger
 *    and timing checks. Every start whose handling coroutine begins receives this callback; a
 *    start superseded by a newer `Start` or `Off` before that coroutine runs receives neither
 *    callback (no briefing was composed), so it carries no pending obligation.
 * 2. [contribution] is called once when the briefing composes, with the briefing conversation's
 *    entity store so the contribution's refs resolve in that conversation. The source returns
 *    `null` when `proactive_leave` is off or no located event starts within 90 minutes; the
 *    composer never checks `proactive_leave` itself.
 * 3. [onBriefingSettled] fires exactly once for every start whose handling coroutine began, with
 *    `accepted = true` when the initiative engine accepted the briefing submitted for that
 *    start, or `false` when no briefing was accepted (trigger or timing not eligible, TTS not
 *    ready, car off before submit, compose failure or engine rejection). The source must not
 *    deliver its own standalone at-start alert at the raw start edge; it delivers it only when
 *    [onBriefingSettled] reports `false` for that start, so it never races the briefing. The
 *    composer must be started before car starts (eager DI injection), otherwise no callbacks
 *    arrive and the source has no alert.
 *
 * A queued briefing is settled only once it leaves the queue: `accepted` is false when the
 * engine dropped it unspoken (rate limit, be quiet, expiry) or a car-off withdrew it.
 */
fun interface BriefingLeaveStartSource {
    suspend fun contribution(nowMs: Long, entities: EntityStore): BriefingLeaveStart?

    /** Signals that the composer received a start; called for every start before [contribution]. */
    fun onBriefingPending(startAtMs: Long) {}

    /** Reports once per start whether a briefing was spoken; `false` lets the source stand alone. */
    fun onBriefingSettled(startAtMs: Long, accepted: Boolean) {}

    companion object {
        /** A source that never contributes a leave-at-start sentence. */
        val NONE: BriefingLeaveStartSource = BriefingLeaveStartSource { _, _ -> null }
    }
}

/** One active time reminder due today, with its `r<n>` ref registered in the entity store. */
data class BriefingReminder(val ref: String, val text: String, val atMs: Long)

/** Reads the phone calendar for the briefing window, registering `e<n>` refs in [entities]. */
fun interface BriefingAgendaSource {
    suspend fun readAgenda(fromMs: Long, toMs: Long, entities: EntityStore): AgendaOutcome
}

/** Lists today's active time reminders, registering `r<n>` refs in [entities]. */
fun interface BriefingRemindersSource {
    suspend fun dueToday(fromMs: Long, toMs: Long, entities: EntityStore): List<BriefingReminder>
}

/** Road distance in meters between two points; null when the distance is unknown. */
fun interface BriefingRouteDistance {
    suspend fun distanceMeters(origin: GeoFix, destination: GeoFix): Double?
}

/** Range verdict for a total trip distance in km (20 % margin checked through `lowReserve`). */
fun interface BriefingRangeCheck {
    suspend fun verdict(distanceKm: Double): RangeAssessor.RangeVerdict?
}

/** The route-distance and range pair used by the battery coverage item (Section 4.9.1). */
class BriefingRoute(val distance: BriefingRouteDistance, val range: BriefingRangeCheck)

/** The data sources of one composed briefing (Section 4.9.1). */
class BriefingSources(
    val weather: WeatherPort,
    val agenda: BriefingAgendaSource,
    val reminders: BriefingRemindersSource,
    val unread: UnreadThreadsSource,
    val route: BriefingRoute,
)

/**
 * Driver-facing card labels of the briefing info card (AV-11).
 *
 * The English defaults are a test/preview fallback only, like the default labels of the existing
 * `CardTextProvider`; production wiring reads the localized string resources through
 * [AssistantV3BriefingModule] (`provideBriefingCardStrings`). `temperatureUnit` (`°C`) and
 * `batteryUnit` (`%`) are unit symbols with no localized resource.
 */
data class BriefingCardStrings(
    // English fallback defaults for tests and previews; production uses strings_v3_briefing.xml.
    val title: String = "Briefing",
    val temperatureLabel: String = "Temperature",
    val temperatureUnit: String = "°C",
    val nextEventLabel: String = "Next event",
    val batteryLabel: String = "Battery",
    val batteryUnit: String = "%",
    val navigateButton: String = "Navigate",
    val navigateSayPrefix: String = "Navigate to",
    val notNowButton: String = "Not now",
    val notNowSay: String = "Not now",
)

/** Text catalog, card labels, clock, zone and TTS-readiness seams of [BriefingComposer]. */
@Suppress("LongParameterList") // a bag of independent, defaulted seams; grouping them would only nest it
class BriefingOptions(
    /** Reads the driver-facing card labels at compose time so an app language change applies. */
    val cardText: () -> BriefingCardStrings = { BriefingCardStrings() },
    val catalog: PhraseCatalog = PhraseCatalog(),
    val ttsReady: () -> Boolean = { true },
    val clock: () -> Long = System::currentTimeMillis,
    val zone: () -> ZoneId = ZoneId::systemDefault,
    /**
     * Service day (`YYYY-MM-DD`) whose first-drive briefing is still owed, and its writer;
     * persisted in production. Null means none is owed.
     */
    val owedDay: () -> String? = { null },
    val storeOwedDay: (String?) -> Unit = {},
)

/**
 * Composes and submits the drive-start briefing (Section 4.9.1) through the P8-U1 initiative
 * engine as one `COMPOSED` SYSTEM initiative carrying an info card.
 *
 * [start] collects [CarSignalsPort.events]; a qualifying [CarSignalEvent.Start] waits for the
 * configured timing (`at_start` for a usable voice within 15 s, `when_moving` for the first
 * move), evaluates [AssistantSettings.proactiveBriefing] again, builds the data block from the
 * enabled [AssistantSettings.proactiveBriefingItems] with bounded 3 s data-source timeouts, and
 * calls [submit]. The at-most-3-sentences limit is a prompt constraint in the composed trigger;
 * the composed reply is spoken verbatim by the existing SYSTEM path, or the template fallback
 * is used on failure or timeout. A car-off edge cancels a pending job and calls [withdraw] for a
 * briefing submitted for that drive; the submitted initiative also carries a bounded
 * `expiresAtMs` so a held or queued briefing cannot be delivered as a later drive's start.
 * Nothing is built per tick and every proactive setting off means no initiative is produced
 * (S59). When the briefing needs phone data and a phone is paired it waits up to 60 s for the
 * first calendar data (or, with only messages wanted, the connection), then with leave alerts on
 * up to 20 s for that data's leave times, and proceeds with what is available (D-14). The template fallback speaks the collected facts as phrases of the
 * voice language, never the model-facing lines, and a start with no fact beyond the time stays
 * silent (PRO-10). A first-drive briefing that was never spoken stays owed for the rest of the
 * service day. The battery enough-charge verdict is omitted when an appointment's distance
 * cannot be known (PRO-19).
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // one cohesive composer with small single-purpose helpers
class BriefingComposer(
    private val settings: AssistantSettings,
    private val signals: CarSignalsPort,
    private val conversations: ConversationStore,
    private val sources: BriefingSources,
    private val submit: (Initiative) -> Boolean,
    private val options: BriefingOptions = BriefingOptions(),
    private val withdraw: (String) -> Unit = {},
    /**
     * Off-switch policy (D-1): with the calendar off the briefing has no agenda items, with
     * messages off no unread line. Null treats both as allowed for direct test calls; Hilt
     * injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
    /**
     * D-14 phone-refresh readiness. When supplied and a phone is paired, the briefing waits up to
     * 60 s for the first calendar refresh after the link connects before composing. It also
     * supplies the cached calendars the agenda's detail level resolves against (G6).
     */
    private val phoneData: PhoneDataReadiness? = null,
    /**
     * Waits for the queued briefing with this id to leave the queue and tells whether it was
     * delivered; the default counts an accepted briefing as delivered.
     */
    private val delivery: suspend (String) -> Boolean = { true },
) {
    private val lock = Any()
    private var pending: Job? = null
    private var started = false
    private var carOn = false
    private var activeStartAtMs: Long? = null
    private var activeBriefingId: String? = null

    @Volatile
    private var leaveStartSource: BriefingLeaveStartSource = BriefingLeaveStartSource.NONE

    /**
     * Registers the leave-at-start contribution source merged into a briefing that runs
     * (Section 4.9.2); pass [BriefingLeaveStartSource.NONE] to clear it.
     */
    fun setLeaveStartSource(source: BriefingLeaveStartSource) {
        leaveStartSource = source
    }

    /**
     * Starts collecting [CarSignalsPort.events]. The flow has no replay, so start it before the
     * car starts; calling this more than once is a no-op.
     */
    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (started) return
            started = true
        }
        scope.launch {
            signals.events.collect { event -> onSignalEvent(scope, event) }
        }
    }

    private fun onSignalEvent(scope: CoroutineScope, event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start -> scheduleStart(scope, event)
            is CarSignalEvent.Off -> onCarOff()
            is CarSignalEvent.Park, is CarSignalEvent.Arrival -> Unit
        }
    }

    private fun scheduleStart(scope: CoroutineScope, event: CarSignalEvent.Start) {
        val job = scope.launch(start = CoroutineStart.LAZY) { handleStart(event) }
        val (previous, staleBriefingId) = synchronized(lock) {
            val old = pending
            val stale = activeBriefingId
            carOn = true
            activeStartAtMs = event.atMs
            activeBriefingId = null
            pending = job
            old to stale
        }
        previous?.cancel()
        staleBriefingId?.let { id -> safely { withdraw(id) } }
        job.start()
    }

    private fun onCarOff() {
        val (jobToCancel, briefingId) = synchronized(lock) {
            carOn = false
            activeStartAtMs = null
            val old = pending
            pending = null
            val id = activeBriefingId
            activeBriefingId = null
            old to id
        }
        jobToCancel?.cancel()
        briefingId?.let { id -> safely { withdraw(id) } }
    }

    private suspend fun handleStart(start: CarSignalEvent.Start) {
        val source = leaveStartSource
        safely { source.onBriefingPending(start.atMs) }
        var accepted = false
        try {
            if (start.firstDriveOfDay) safely { options.storeOwedDay(serviceDay(start)) }
            if (!qualifies(start)) return
            accepted = attemptOrNull { runBriefing(start, source) } ?: false
            if (accepted) safely { options.storeOwedDay(null) }
        } finally {
            safely { source.onBriefingSettled(start.atMs, accepted) }
        }
    }

    private suspend fun runBriefing(start: CarSignalEvent.Start, leaveSource: BriefingLeaveStartSource): Boolean {
        if (!awaitTiming()) return false
        if (!qualifies(start)) return false
        currentCoroutineContext().ensureActive()
        awaitPhoneData()
        val nowMs = options.clock()
        val initiative = compose(start, nowMs, leaveSource) ?: return false
        return submitIfDriveOn(start, initiative) && delivery(initiative.id)
    }

    private fun isOwed(start: CarSignalEvent.Start): Boolean =
        start.firstDriveOfDay || options.owedDay() == serviceDay(start)

    private fun serviceDay(start: CarSignalEvent.Start): String =
        Instant.ofEpochMilli(start.atMs - CarSignalsTracker.DAY_START_MS)
            .atZone(options.zone())
            .toLocalDate()
            .toString()

    /**
     * D-14: waits at most 60 s for the phone when a phone is paired and the briefing needs its
     * data: the first calendar data (then, for the leave line, at most 20 s for its leave
     * times), or only the connection when just messages are wanted. A
     * timeout proceeds with whatever data is available (a short briefing).
     */
    private suspend fun awaitPhoneData() {
        val readiness = phoneData ?: return
        if (!readiness.isPaired()) return
        val items = settings.proactiveBriefingItems()
        val wantsCalendar = phoneContent?.allows(PhoneContentKind.CALENDAR) != false &&
            (BriefingItem.AGENDA in items || BriefingItem.MESSAGES in items || settings.proactiveLeave())
        if (wantsCalendar) {
            val hasData = readiness.awaitCalendarData(BRIEFING_PHONE_WAIT_MS)
            if (hasData && settings.proactiveLeave()) readiness.awaitLeaveTimes(BRIEFING_LEAVE_TIMES_WAIT_MS)
            return
        }
        val wantsMessages = BriefingItem.MESSAGES in items &&
            phoneContent?.allows(PhoneContentKind.MESSAGES) != false
        if (wantsMessages) readiness.awaitMessages(BRIEFING_PHONE_WAIT_MS)
    }

    private suspend fun awaitTiming(): Boolean = when (settings.proactiveBriefingWhen()) {
        BriefingWhen.WHEN_MOVING -> {
            awaitMovement()
            awaitTtsReady()
        }
        BriefingWhen.AT_START -> awaitTtsReady()
    }

    private suspend fun submitIfDriveOn(start: CarSignalEvent.Start, initiative: Initiative): Boolean {
        currentCoroutineContext().ensureActive()
        return synchronized(lock) {
            if (!carOn || activeStartAtMs != start.atMs) return@synchronized false
            val accepted = submit(initiative)
            if (accepted) activeBriefingId = initiative.id
            accepted
        }
    }

    @Suppress("TooGenericExceptionCaught") // listener and withdrawal failures never abort the briefing flow
    private fun safely(action: () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Optional seam callback; failure stays isolated to that call.
        }
    }

    private fun qualifies(start: CarSignalEvent.Start): Boolean = when (settings.proactiveBriefing()) {
        ProactiveBriefing.OFF -> false
        ProactiveBriefing.FIRST_DRIVE -> isOwed(start)
        ProactiveBriefing.EVERY_DRIVE -> {
            val lastOff = settings.lastOffAtMs()
            lastOff == null || start.atMs - lastOff >= EVERY_DRIVE_OFF_GAP_MS
        }
    }

    private suspend fun awaitTtsReady(): Boolean {
        if (options.ttsReady()) return true
        return withTimeoutOrNull(TTS_READY_WAIT_MS) {
            while (!options.ttsReady()) delay(TTS_READY_POLL_MS)
            true
        } ?: false
    }

    private suspend fun awaitMovement() {
        signals.signals.first { state -> isMoving(state) }
    }

    private fun isMoving(state: CarSignals): Boolean {
        val speed = state.speedKmh ?: return false
        return speed >= CarSignalsTracker.MOVE_SPEED_KMH
    }

    private suspend fun compose(
        start: CarSignalEvent.Start,
        nowMs: Long,
        leaveSource: BriefingLeaveStartSource,
    ): Initiative? {
        val zone = options.zone()
        val draft = BriefingDraft(nowMs, start, settings.proactiveBriefingItems(), zone)
        val entities = conversations.acquire(markActivity = false).entityStore
        val day = DayWindow.at(nowMs, zone)
        val car = signals.current()
        draft.lines += timeLine(start, nowMs, zone)
        applyLeaveStart(draft, entities, leaveSource)
        collectWeather(draft)
        val agenda = collectAgenda(draft, day, entities)
        collectReminders(draft, day, entities)
        collectBattery(draft, agenda, car)
        collectUnread(draft)
        // D-1: a phone content switch turned off while composing voids the draft instead of
        // speaking calendar or message content the driver just switched off.
        val usedCalendar = draft.usedCalendar
        val usedMessages = draft.usedMessages
        if (!contentAllowed(usedCalendar, usedMessages)) return null
        val text = fallbackText(draft) ?: return null
        val id = "$INITIATIVE_PREFIX${start.atMs}"
        return Initiative(
            id = id,
            kind = InitiativeKind.BRIEFING,
            text = text,
            delivery = InitiativeDeliveryMode.COMPOSED,
            triggerText = triggerText(draft),
            untrustedBlocks = draft.untrustedBlocks.toList(),
            card = buildCard(draft),
            createdAtMs = nowMs,
            expiresAtMs = nowMs + BRIEFING_TTL_MS,
            dedupeKey = id,
            // D-1: a queued briefing whose data came from a phone switch that is now off is
            // stale, so a held briefing never speaks cleared calendar or message content.
            isStillValid = { contentAllowed(usedCalendar, usedMessages) },
            // D-9: a briefing is built from calendar, reminder and unread-message data; when it
            // contains third-party text (untrusted blocks) it carries the stronger third-party mark.
            origin = if (draft.untrustedBlocks.isNotEmpty()) ContentOrigin.THIRD_PARTY else ContentOrigin.PHONE,
        )
    }

    /**
     * True when every phone content kind the briefing draft used ([usedCalendar],
     * [usedMessages]) is still allowed (D-1): a briefing with no calendar or message data stays
     * valid with those switches off.
     */
    private fun contentAllowed(usedCalendar: Boolean, usedMessages: Boolean): Boolean =
        (!usedCalendar || phoneContent?.allows(PhoneContentKind.CALENDAR) != false) &&
            (!usedMessages || phoneContent?.allows(PhoneContentKind.MESSAGES) != false)

    private suspend fun applyLeaveStart(
        draft: BriefingDraft,
        entities: EntityStore,
        source: BriefingLeaveStartSource,
    ) {
        val contribution = fetchOrNull { source.contribution(draft.nowMs, entities) } ?: return
        draft.usedCalendar = true
        contribution.triggerLine.trim().takeIf { it.isNotEmpty() }?.let { draft.lines += it }
        draft.untrustedBlocks += contribution.untrustedBlocks.filter { it.isNotBlank() }
        draft.leaveRef = contribution.eventRef
        contribution.eventRef?.let { ref -> draft.navigateRef = ref }
        contribution.spoken.trim().takeIf { it.isNotEmpty() }?.let { draft.leaveSpoken = it }
    }

    private fun timeLine(start: CarSignalEvent.Start, nowMs: Long, zone: ZoneId): String {
        val time = DAY_TIME_FORMAT.format(Instant.ofEpochMilli(nowMs).atZone(zone))
        val suffix = if (isOwed(start)) FIRST_DRIVE_SUFFIX else ""
        return "time: $time$suffix"
    }

    private suspend fun collectWeather(draft: BriefingDraft) {
        if (BriefingItem.WEATHER !in draft.items) return
        val outcome = fetchOrNull { sources.weather.report(WeatherRequest(whenText = WEATHER_TODAY)) }
        val report = (outcome as? WeatherOutcome.Found)?.report ?: return
        val temperature = report.now.tempC.roundToInt()
        draft.temperatureC = temperature
        val parts = mutableListOf("$temperature $DEGREE_CELSIUS")
        sanitizeWeatherText(report.now.text)?.let { parts += it }
        val change = notableChange(report, draft.nowMs, draft.zone)
        change?.let { parts += "${precipitationKind(it)} from ${formatClock(it.epochMs, draft.zone)}" }
        todayHigh(report, draft.nowMs, draft.zone)?.let { parts += it }
        draft.lines += "weather: ${parts.joinToString("; ")}"
        speakWeather(draft, temperature, sanitizeWeatherText(report.now.text), change)
    }

    private fun speakWeather(draft: BriefingDraft, temperature: Int, condition: String?, change: WeatherHour?) {
        val words = proactiveWords(settings.voiceLanguage())
        val template = if (condition == null) words.temperature else words.temperatureWithCondition
        draft.spoken += template
            .replace("{temp}", temperature.toString())
            .replace("{condition}", condition.orEmpty())
        if (change == null) return
        val changeTemplate = when (precipitationKind(change)) {
            SNOW -> words.snowFrom
            THUNDERSTORMS -> words.thunderFrom
            else -> words.rainFrom
        }
        draft.spoken += changeTemplate.replace("{time}", formatClock(change.epochMs, draft.zone))
    }

    /** The first hour later today with precipitation, or null when it is already wet or stays dry. */
    private fun notableChange(report: WeatherReport, nowMs: Long, zone: ZoneId): WeatherHour? {
        val hourly = report.hourly
        if (hourly.isEmpty() || isPrecipitatingNow(hourly, nowMs)) return null
        val today = localDate(nowMs, zone)
        return hourly
            .filter { it.epochMs > nowMs && localDate(it.epochMs, zone) == today }
            .sortedBy { it.epochMs }
            .firstOrNull { isPrecipitating(it) }
    }

    private fun isPrecipitatingNow(hourly: List<WeatherHour>, nowMs: Long): Boolean {
        val current = WeatherHours.around(hourly, nowMs)
            .filter { it.epochMs <= nowMs }
            .maxByOrNull { it.epochMs }
            ?: return false
        return isPrecipitating(current)
    }

    private fun isPrecipitating(hour: WeatherHour): Boolean {
        val millimetres = hour.precipitationMm
        if (millimetres != null) return millimetres >= PRECIP_MM_THRESHOLD
        val code = hour.weatherCode
        if (code != null) return isPrecipitationCode(code)
        val chance = hour.precipitationChancePct ?: return false
        return chance >= PRECIP_CHANCE_THRESHOLD
    }

    private fun isRainCode(code: Int): Boolean = code in RAIN_CODES || code in SHOWER_CODES

    private fun isSnowCode(code: Int): Boolean = code in SNOW_CODES || code in SNOW_SHOWER_CODES

    private fun isPrecipitationCode(code: Int): Boolean = isRainCode(code) || isSnowCode(code) || code in THUNDER_CODES

    private fun precipitationKind(hour: WeatherHour): String {
        val code = hour.weatherCode
        if (code != null && code in THUNDER_CODES) return THUNDERSTORMS
        if (code != null && isSnowCode(code)) return SNOW
        val text = hour.text.lowercase(Locale.ROOT)
        return when {
            text.contains("snow") -> SNOW
            text.contains("thunder") || text.contains("storm") -> THUNDERSTORMS
            else -> RAIN
        }
    }

    private fun todayHigh(report: WeatherReport, nowMs: Long, zone: ZoneId): String? {
        val isoDate = localDate(nowMs, zone).toString()
        val day = report.forecast.firstOrNull { it.date == isoDate } ?: return null
        val maxC = day.maxC ?: return null
        return "high ${maxC.roundToInt()} $DEGREE_CELSIUS"
    }

    private fun sanitizeWeatherText(raw: String): String? =
        ContextSanitizer.clean(raw, MAX_WEATHER_TEXT_CHARS).takeIf { it.isNotEmpty() }

    private suspend fun collectAgenda(draft: BriefingDraft, day: DayWindow, entities: EntityStore): AgendaData? {
        if (phoneContent?.allows(PhoneContentKind.CALENDAR) == false) return null
        val includeAgenda = BriefingItem.AGENDA in draft.items
        if (!includeAgenda && BriefingItem.BATTERY !in draft.items) return null
        val outcome = fetchOrNull { sources.agenda.readAgenda(draft.nowMs, day.endMs, entities) }
        val found = outcome as? AgendaOutcome.Events ?: return null
        // readAgenda may expose the unclipped 36 h cache; tomorrow's events are not today's agenda.
        val events = found.events.filter { it.event.startMs < day.endMs }
        if (events.isNotEmpty()) draft.usedCalendar = true
        val dropped = found.events.size - events.size
        val total = (found.total - dropped).coerceAtLeast(events.size)
        applyAgendaCardTargets(draft, events)
        if (includeAgenda) appendAgendaLine(draft, events, total)
        return AgendaData(events)
    }

    /**
     * Sets the card's next-event time and Navigate target from today's upcoming timed events.
     * All-day and already-started events never supply the metric; Navigate targets the first
     * upcoming event with coordinates, so both follow the same upcoming ordering.
     */
    private fun applyAgendaCardTargets(draft: BriefingDraft, events: List<ReadEvent>) {
        val upcoming = events.map { it.event }
            .filter { !it.allDay && it.startMs >= draft.nowMs }
            .sortedBy { it.startMs }
        draft.nextEventStartMs = upcoming.firstOrNull()?.startMs
        if (draft.navigateRef == null) draft.navigateRef = upcoming.firstOrNull { it.isLocated }?.ref
    }

    private fun appendAgendaLine(draft: BriefingDraft, events: List<ReadEvent>, total: Int) {
        if (events.isEmpty()) return
        val shown = events.take(MAX_AGENDA_EVENTS)
        val parts = mutableListOf<String>()
        for (read in shown) {
            parts += agendaEntry(read.event, draft.zone)
            if (isInvitation(read.event)) {
                untrustedEventBlock(read.event, draft.zone)?.let { block -> draft.untrustedBlocks += block }
            }
        }
        if (total > shown.size) parts += "+${total - shown.size} more"
        draft.lines += "agenda: ${parts.joinToString("; ")}"
        speakAgenda(draft, shown, total - shown.size)
    }

    /** The leave sentence already names its event, so that event is not said twice. */
    private fun speakAgenda(draft: BriefingDraft, shown: List<ReadEvent>, hidden: Int) {
        val words = proactiveWords(settings.voiceLanguage())
        for (read in shown) {
            val event = read.event
            if (draft.leaveSpoken != null && event.ref == draft.leaveRef) continue
            val template = if (event.allDay) words.eventAllDay else words.eventAt
            draft.spoken += template
                .replace("{time}", formatClock(event.startMs, draft.zone))
                .replace("{title}", spokenEventTitle(event, draft.zone, words))
        }
        if (hidden > 0) draft.spoken += words.more.replace("{count}", hidden.toString())
    }

    /** The driver's own visible title; anything else is called an appointment (D-9, D-13). */
    private fun spokenEventTitle(event: Entity.Event, zone: ZoneId, words: ProactiveWords): String {
        if (isInvitation(event)) return words.appointmentSubject
        val projected = project(event, zone)
        if (projected.isBusyOnly) return words.appointmentSubject
        return projected.title?.let { sanitizeTitle(it) } ?: words.appointmentSubject
    }

    private fun isInvitation(event: Entity.Event): Boolean = event.isThirdParty || !event.isOwnEvent

    /** The one projection of [event] at its effective calendar detail level (D-13, G6) in [zone]. */
    private fun project(event: Entity.Event, zone: ZoneId): ProjectedEvent {
        val calendars = phoneData?.cachedCalendars().orEmpty()
        val level = effectiveCalendarDetailLevel(settings, event.calendarId, calendars)
        return CalendarEventProjection.project(event, level, zone)
    }

    private fun agendaEntry(event: Entity.Event, zone: ZoneId): String {
        val ref = event.ref.value
        val projected = project(event, zone)
        return if (isInvitation(event)) {
            invitationEntry(event, ref, zone)
        } else {
            ownEventEntry(event, projected, ref, zone)
        }
    }

    private fun invitationEntry(event: Entity.Event, ref: String, zone: ZoneId): String {
        val time = if (event.allDay) ALL_DAY_LABEL else formatClock(event.startMs, zone)
        val details = mutableListOf(INVITATION_LABEL)
        if (event.online) details += ONLINE_LABEL
        details += leaveDetails(event, zone)
        return "$ref $time a meeting (${details.joinToString(", ")})"
    }

    private fun ownEventEntry(event: Entity.Event, projected: ProjectedEvent, ref: String, zone: ZoneId): String {
        val head = "$ref ${eventTimeText(event, zone)}"
        val details = mutableListOf<String>()
        projectedTextTitle(projected)?.let { details += it }
        projected.location?.let { place -> sanitizePlace(place) }?.let { details += it }
        if (projected.online) details += ONLINE_LABEL
        val leave = leaveDetails(event, zone)
        val suffix = if (leave.isEmpty()) "" else " (${leave.joinToString(", ")})"
        return "$head ${details.joinToString(", ")}$suffix".trimEnd()
    }

    /**
     * Title text of [projected]: the sanitized real title at full detail, "Busy" at `busy`,
     * and null when `time and place` hides it (D-13).
     */
    private fun projectedTextTitle(projected: ProjectedEvent): String? =
        if (projected.isBusyOnly) {
            ProjectedEvent.BUSY_LABEL
        } else {
            projected.title?.let { sanitizeTitle(it) }
        }

    private fun eventTimeText(event: Entity.Event, zone: ZoneId): String {
        if (event.allDay) return ALL_DAY_LABEL
        val start = formatClock(event.startMs, zone)
        val end = event.endMs ?: return start
        if (end <= event.startMs || localDate(end, zone) != localDate(event.startMs, zone)) return start
        return "$start-${formatClock(end, zone)}"
    }

    private fun leaveDetails(event: Entity.Event, zone: ZoneId): List<String> {
        val leaveBy = event.leaveByMs ?: return emptyList()
        val details = mutableListOf("leave ${formatClock(leaveBy, zone)}")
        event.travelMin?.let { minutes -> details += "$minutes min" }
        return details
    }

    private fun untrustedEventBlock(event: Entity.Event, zone: ZoneId): String? {
        val projected = project(event, zone)
        val parts = mutableListOf<String>()
        projected.title?.let { title -> sanitizeTitle(title)?.let { parts += "title: \"$it\"" } }
        projected.location?.let { place -> sanitizePlace(place)?.let { parts += "place: \"$it\"" } }
        if (parts.isEmpty()) return null
        return "${event.ref.value} ${parts.joinToString("; ")}"
    }

    private fun sanitizeTitle(raw: String): String? = sanitizeBlockText(ContextSanitizer.title(raw))

    private fun sanitizePlace(raw: String?): String? = raw?.let { sanitizeBlockText(ContextSanitizer.name(it)) }

    private fun sanitizeBlockText(raw: String): String? = raw
        .replace('"', '\'')
        .replace('<', '(')
        .replace('>', ')')
        .takeIf { it.isNotEmpty() }

    private suspend fun collectReminders(draft: BriefingDraft, day: DayWindow, entities: EntityStore) {
        if (BriefingItem.REMINDERS !in draft.items) return
        val reminders = fetchOrNull { sources.reminders.dueToday(day.startMs, day.endMs, entities) } ?: return
        remindersLine(reminders, draft.zone)?.let { line -> draft.lines += "reminders: $line" }
        speakReminders(draft, reminders)
    }

    private fun speakReminders(draft: BriefingDraft, reminders: List<BriefingReminder>) {
        val language = settings.voiceLanguage()
        val texts = reminders.sortedBy { it.atMs }
            .map { ContextSanitizer.title(it.text) }
            .filter { it.isNotEmpty() }
        texts.take(MAX_SPOKEN_REMINDERS).forEach { draft.spoken += options.catalog.reminder(language, it) }
        val hidden = texts.size - MAX_SPOKEN_REMINDERS
        if (hidden > 0) draft.spoken += proactiveWords(language).more.replace("{count}", hidden.toString())
    }

    private fun remindersLine(reminders: List<BriefingReminder>, zone: ZoneId): String? {
        if (reminders.isEmpty()) return null
        val sorted = reminders.sortedBy { it.atMs }
        val shown = sorted.take(MAX_REMINDERS)
        val parts = shown.map { reminder ->
            val text = ContextSanitizer.title(reminder.text)
            listOfNotNull(
                reminder.ref.takeIf { it.isNotBlank() },
                text.takeIf { it.isNotEmpty() },
                formatClock(reminder.atMs, zone),
            ).joinToString(" ")
        }.toMutableList()
        val hidden = sorted.size - shown.size
        if (hidden > 0) parts += "+$hidden more"
        return parts.joinToString("; ")
    }

    private suspend fun collectBattery(draft: BriefingDraft, agenda: AgendaData?, car: CarSignals) {
        if (BriefingItem.BATTERY !in draft.items) return
        draft.batteryValue = car.socPercent?.toString()
        val dayEvents = agenda?.events.orEmpty().map { it.event }
        val assessment = fetchOrNull { assessBattery(car, dayEvents) }
        batteryLine(car.socPercent, assessment?.verdict, assessment?.tripKm)?.let { line ->
            draft.lines += "battery: $line"
        }
        speakBattery(draft, car.socPercent, assessment)
    }

    private fun speakBattery(draft: BriefingDraft, socPercent: Int?, assessment: BatteryAssessment?) {
        val words = proactiveWords(settings.voiceLanguage())
        socPercent?.let { draft.spoken += words.batteryLevel.replace("{percent}", it.toString()) }
        val verdict = assessment?.verdict ?: return
        draft.spoken += words.batteryRange.replace("{range}", verdict.rangeKm.toString())
        if (assessment.tripKm == null) return
        // A trip that fits with little to spare gets no verdict: the range alone is what is true.
        if (!verdict.enough) draft.spoken += words.chargeNotEnough
        if (!verdict.lowReserve) draft.spoken += words.chargeEnough
    }

    /**
     * One bounded timeout covers every leg plus the range verdict of the battery item. An
     * appointment whose distance cannot be known (missing coordinates or car fix) suppresses the
     * enough-charge verdict (PRO-19) while still reporting SOC and range.
     */
    private suspend fun assessBattery(car: CarSignals, dayEvents: List<Entity.Event>): BatteryAssessment {
        // An event without any location calls for no trip; one with a place we cannot locate does.
        val candidates = dayEvents.filter {
            isTimedPhysicalEvent(it) && (it.lat != null || it.lon != null || !it.location.isNullOrBlank())
        }
        val allLocated = candidates.all { it.lat != null && it.lon != null }
        val totalKm = if (candidates.isEmpty() || !allLocated) {
            null
        } else {
            attemptOrNull { sumLegKm(car.location, candidates) }
        }
        val verdict = attemptOrNull { sources.route.range.verdict(totalKm ?: NO_TRIP_KM) }
        val tripKm = totalKm?.let { km -> km.roundToInt().takeIf { it > 0 } }
        return BatteryAssessment(verdict, tripKm)
    }

    private suspend fun sumLegKm(location: CarLocation?, located: List<Entity.Event>): Double? {
        val destinations = located.mapNotNull { event ->
            val lat = event.lat ?: return@mapNotNull null
            val lon = event.lon ?: return@mapNotNull null
            GeoFix(lat, lon)
        }
        if (destinations.isEmpty()) return null
        var previous = location?.let { GeoFix(it.latitude, it.longitude) } ?: return null
        var totalMeters = 0.0
        for (destination in destinations) {
            val leg = attemptOrNull { sources.route.distance.distanceMeters(previous, destination) }
            if (leg == null || leg < 0.0) return null
            totalMeters += leg
            previous = destination
        }
        return totalMeters / METERS_PER_KM
    }

    private fun batteryLine(
        socPercent: Int?,
        verdict: RangeAssessor.RangeVerdict?,
        tripKm: Int?,
    ): String? {
        val parts = mutableListOf<String>()
        socPercent?.let { parts += "$it %" }
        verdict?.let { parts += "${it.rangeKm} km" }
        if (parts.isEmpty()) return null
        val base = parts.joinToString(", ")
        if (tripKm == null) return base
        val assessment = verdict?.let { if (it.lowReserve) NOT_ENOUGH else ENOUGH }
        val trip = "today's trips about $tripKm km" + (assessment?.let { ": $it" } ?: "")
        return "$base; $trip"
    }

    private suspend fun collectUnread(draft: BriefingDraft) {
        if (BriefingItem.MESSAGES !in draft.items) return
        if (phoneContent?.allows(PhoneContentKind.MESSAGES) == false) return
        val threads = fetchOrNull { sources.unread.unreadOfAllChats(draft.nowMs) } ?: return
        unreadLine(threads)?.let { line ->
            draft.usedMessages = true
            draft.lines += "unread: $line"
            val count = threads.sumOf { it.unreadCount.coerceAtLeast(0) }
            draft.spoken += proactiveWords(settings.voiceLanguage()).unreadMessages
                .replace("{count}", count.toString())
        }
    }

    private fun unreadLine(threads: List<Entity.Thread>): String? {
        val unread = threads.filter { it.unreadCount > 0 }
        if (unread.isEmpty()) return null
        val total = unread.sumOf { it.unreadCount }
        // A group is named by its ref: its title is text others wrote.
        val senders = unread.map { if (it.isGroup) it.ref.value else ContextSanitizer.name(it.sender) }.filter { it.isNotEmpty() }.distinct()
        if (senders.isEmpty()) return total.toString()
        val shown = senders.take(MAX_UNREAD_SENDERS)
        val hidden = senders.size - shown.size
        val suffix = if (hidden > 0) ", +$hidden" else ""
        return "$total (${shown.joinToString(", ")}$suffix)"
    }

    /**
     * Offline template fallback: phrases of the voice language for the facts actually collected
     * (PRO-10). Returns null when there is nothing to say beyond the time, so the briefing stays
     * silent and is not counted.
     */
    private fun fallbackText(draft: BriefingDraft): String? {
        val leave = draft.leaveSpoken
        if (draft.spoken.isEmpty() && leave == null) return null
        val parts = ArrayList<String>()
        parts += options.catalog.briefingFallback(settings.voiceLanguage())
        parts += draft.spoken
        leave?.let { parts += it }
        return parts.joinToString(" ")
    }

    private fun triggerText(draft: BriefingDraft): String {
        val lines = ArrayList(draft.lines)
        val instruction = if (draft.leaveSpoken != null) {
            "$COMPOSED_INSTRUCTION $COMPOSED_LEAVE_INSTRUCTION"
        } else {
            COMPOSED_INSTRUCTION
        }
        lines += instruction
        return lines.joinToString("\n")
    }

    private fun buildCard(draft: BriefingDraft): CardSpec {
        val text = options.cardText()
        val metrics = mutableListOf<InfoMetric>()
        draft.temperatureC?.let { metrics += InfoMetric(text.temperatureLabel, it.toString(), text.temperatureUnit) }
        draft.nextEventStartMs?.let {
            metrics += InfoMetric(text.nextEventLabel, formatClock(it, draft.zone))
        }
        draft.batteryValue?.let { metrics += InfoMetric(text.batteryLabel, it, text.batteryUnit) }
        val buttons = mutableListOf<InfoCardButton>()
        draft.navigateRef?.let { ref ->
            buttons += InfoCardButton(text.navigateButton, "${text.navigateSayPrefix} ${ref.value}")
        }
        buttons += InfoCardButton(text.notNowButton, text.notNowSay)
        return InfoCard(
            id = "$CARD_PREFIX${draft.start.atMs}",
            title = text.title,
            metrics = metrics,
            buttons = buttons,
        )
    }

    private suspend fun <T> fetchOrNull(block: suspend () -> T?): T? =
        withTimeoutOrNull(DATA_ITEM_TIMEOUT_MS) { attemptOrNull(block) }

    @Suppress("TooGenericExceptionCaught") // one unavailable or failing data source omits only its briefing item
    private suspend fun <T> attemptOrNull(block: suspend () -> T?): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun formatClock(ms: Long, zone: ZoneId): String =
        CLOCK_FORMAT.format(Instant.ofEpochMilli(ms).atZone(zone))

    private fun localDate(ms: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    private companion object {
        const val EVERY_DRIVE_OFF_GAP_MS = 2 * 60 * 60_000L
        const val TTS_READY_WAIT_MS = 15_000L
        const val TTS_READY_POLL_MS = 100L
        const val DATA_ITEM_TIMEOUT_MS = 3_000L
        const val MAX_SPOKEN_REMINDERS = 3
        // Bounded lifetime so a held or queued briefing expires before a later drive start.
        const val BRIEFING_TTL_MS = 2 * 60_000L
        const val MAX_AGENDA_EVENTS = 3
        const val MAX_REMINDERS = 5
        const val MAX_UNREAD_SENDERS = 3
        const val MAX_WEATHER_TEXT_CHARS = 40
        const val PRECIP_MM_THRESHOLD = 0.1
        const val PRECIP_CHANCE_THRESHOLD = 50
        const val METERS_PER_KM = 1000.0
        const val NO_TRIP_KM = 0.0
        const val WEATHER_TODAY = "today"
        const val DEGREE_CELSIUS = "°C"
        const val FIRST_DRIVE_SUFFIX = ", first drive today"
        const val INITIATIVE_PREFIX = "briefing-"
        const val CARD_PREFIX = "briefing-card-"
        const val INVITATION_LABEL = "invitation"
        const val ONLINE_LABEL = "online"
        const val ALL_DAY_LABEL = "all day"
        const val RAIN = "rain"
        const val SNOW = "snow"
        const val THUNDERSTORMS = "thunderstorms"
        const val ENOUGH = "enough"
        const val NOT_ENOUGH = "not enough"
        const val COMPOSED_INSTRUCTION =
            "say: Write the spoken briefing in at most 3 sentences: greet the driver, " +
                "name the next thing to do, then only what matters (rain, not enough charge). " +
                "Do not read the fields aloud."
        const val COMPOSED_LEAVE_INSTRUCTION =
            "Make the leave line the next thing to do and ask whether to navigate."
        val RAIN_CODES = 51..67
        val SNOW_CODES = 71..77
        val SHOWER_CODES = 80..82
        val SNOW_SHOWER_CODES = 85..86
        val THUNDER_CODES = 95..99
        val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        val DAY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.US)
    }
}

/** Local calendar day of one briefing: `[startMs, endMs)`. */
private data class DayWindow(val startMs: Long, val endMs: Long) {
    companion object {
        fun at(nowMs: Long, zone: ZoneId): DayWindow {
            val date = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val startMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val endMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            return DayWindow(startMs, endMs)
        }
    }
}

/** Agenda events fetched for one briefing (absent when the read failed). */
private class AgendaData(val events: List<ReadEvent>)

/** Battery item result: range verdict and the rounded trip distance when it is positive. */
private data class BatteryAssessment(
    val verdict: RangeAssessor.RangeVerdict?,
    val tripKm: Int?,
)

/** Mutable working state of one briefing composition. */
private class BriefingDraft(
    val nowMs: Long,
    val start: CarSignalEvent.Start,
    val items: Set<BriefingItem>,
    val zone: ZoneId,
) {
    val lines = ArrayList<String>()
    /** The same facts as [lines], as phrases of the voice language for the offline fallback. */
    val spoken = ArrayList<String>()
    val untrustedBlocks = ArrayList<String>()
    var leaveSpoken: String? = null
    var leaveRef: EntityRef? = null
    var temperatureC: Int? = null
    var nextEventStartMs: Long? = null
    var navigateRef: EntityRef? = null
    var batteryValue: String? = null

    /** True once the draft contains phone calendar data (D-1). */
    var usedCalendar = false

    /** True once the draft contains phone message data (D-1). */
    var usedMessages = false
}
