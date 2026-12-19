package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.ports.CarDataOutcome
import com.bydmate.app.assistant.ports.CarDataPort
import com.bydmate.app.assistant.ports.CarDataRequest
import com.bydmate.app.assistant.ports.ChargeLogOutcome
import com.bydmate.app.assistant.ports.ChargeLogRequest
import com.bydmate.app.assistant.ports.DataField
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.InsightStatsAggregator
import com.bydmate.app.data.repository.SettingsRepository
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * [CarDataPort] over the Room trip and charge history (Section 4.7; ports the v1 `query_trips`,
 * `query_charges`, `get_stats_summary` and `add_charge` handlers).
 *
 * Period queries resolve `period` to an inclusive local-time range; `this_week` (the default)
 * runs from Monday 00:00 to now, `last_week` and `last_month` are the full previous calendar
 * periods, `week`/`month` are accepted aliases of `this_week`/`this_month`, and an explicit
 * `YYYY-MM-DD..YYYY-MM-DD` range includes both days. `recent_trips` ignores `period` and returns
 * the five most recent trips; `charges` without a period lists the recent charges regardless of
 * date. `stats_week` and `stats_month` compare the last 7 or 30 days with the window before.
 *
 * Results are English only, generated from stored values and never from localized app text. A
 * query without data fails with [PortFailure.NOT_FOUND] rather than returning an empty answer; an
 * unknown query or a malformed period fails with [PortFailure.UNSUPPORTED].
 */
@Singleton
class CarDataService @Inject constructor(
    private val tripDao: TripDao,
    private val chargeDao: ChargeDao,
    private val idleDrainDao: IdleDrainDao,
    private val settingsRepository: SettingsRepository,
    private val chargeLog: ChargeLogService,
    private val vehicleKindMonitor: VehicleKindMonitor,
) : CarDataPort {
    /** Test seam: wall clock that resolves relative periods and statistics windows. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    override suspend fun query(request: CarDataRequest): CarDataOutcome = when (request.query) {
        QUERY_RECENT_TRIPS -> recentTrips()
        QUERY_TRIPS_SUMMARY -> tripsSummary(request.period)
        QUERY_CONSUMPTION -> consumption(request.period)
        QUERY_CHARGES -> recentCharges(request.period)
        QUERY_CHARGING_SUMMARY -> chargingSummary(request.period)
        QUERY_STATS_WEEK -> stats(WEEK_DAYS)
        QUERY_STATS_MONTH -> stats(MONTH_DAYS)
        else -> CarDataOutcome.Failure(PortFailure.UNSUPPORTED)
    }

    override suspend fun logCharge(request: ChargeLogRequest): ChargeLogOutcome = chargeLog.log(request)

    private suspend fun recentTrips(): CarDataOutcome {
        val trips = safeCallCancellable { tripDao.getRecent(RECENT_TRIPS_LIMIT).first() }
            .getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        if (trips.isEmpty()) return CarDataOutcome.Failure(PortFailure.NOT_FOUND)
        val currency = CarDataFormat.currency(settingsRepository)
        return CarDataOutcome.Result(rows = trips.map { CarDataFormat.tripRow(it, currency) })
    }

    private suspend fun tripsSummary(period: String?): CarDataOutcome {
        val range = CarDataPeriod.range(period, nowMs())
            ?: return CarDataOutcome.Failure(PortFailure.UNSUPPORTED)
        val summary = safeCallCancellable { tripDao.getPeriodSummary(range.first, range.last) }
            .getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        val currency = CarDataFormat.currency(settingsRepository)
        return CarDataOutcome.Result(fields = CarDataFormat.tripSummaryFields(summary, currency))
    }

    private suspend fun consumption(period: String?): CarDataOutcome {
        val range = CarDataPeriod.range(period, nowMs())
            ?: return CarDataOutcome.Failure(PortFailure.UNSUPPORTED)
        val summary = safeCallCancellable { tripDao.getPeriodSummary(range.first, range.last) }
            .getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        val fields = buildList {
            add(DataField("Distance", CarDataFormat.fixed1(summary.totalKm), "km"))
            add(DataField("Energy", CarDataFormat.fixed1(summary.totalKwh), "kWh"))
            if (summary.totalKm > 0.5) {
                add(DataField("Consumption", CarDataFormat.fixed1(summary.totalKwh / summary.totalKm * 100), "kWh/100 km"))
            }
            if (summary.totalFuelLiters > 0.0) {
                add(DataField("Fuel", CarDataFormat.fixed1(summary.totalFuelLiters), "L"))
                if (summary.totalKm > 0.5) {
                    add(
                        DataField(
                            "Fuel consumption",
                            CarDataFormat.fixed1(summary.totalFuelLiters / summary.totalKm * 100),
                            "L/100 km",
                        ),
                    )
                }
            }
        }
        return CarDataOutcome.Result(fields = fields)
    }

    private suspend fun chargingSummary(period: String?): CarDataOutcome {
        val range = CarDataPeriod.range(period, nowMs())
            ?: return CarDataOutcome.Failure(PortFailure.UNSUPPORTED)
        val summary = safeCallCancellable { chargeDao.getPeriodSummary(range.first, range.last) }
            .getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        val completed = safeCallCancellable { chargeDao.getCompletedSince(range.first) }
            .getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        val split = InsightStatsAggregator.chargingWeek(completed.filter { it.startTs <= range.last })
        val currency = CarDataFormat.currency(settingsRepository)
        val fields = listOf(
            DataField("Sessions", summary.sessionCount.toString()),
            DataField("Energy", CarDataFormat.fixed1(summary.totalKwh), "kWh"),
            DataField("Cost", CarDataFormat.fixed2(summary.totalCost), currency.ifEmpty { null }),
            DataField("AC energy", CarDataFormat.fixed1(split.acKwh), "kWh"),
            DataField("DC energy", CarDataFormat.fixed1(split.dcKwh), "kWh"),
            DataField("AC sessions", split.acSessions.toString()),
            DataField("DC sessions", split.dcSessions.toString()),
        )
        return CarDataOutcome.Result(fields = fields)
    }

    private suspend fun recentCharges(period: String?): CarDataOutcome {
        val chargesResult: Result<List<ChargeEntity>> = if (period.isNullOrBlank()) {
            safeCallCancellable { chargeDao.getAll().first() }
        } else {
            val range = CarDataPeriod.range(period, nowMs())
                ?: return CarDataOutcome.Failure(PortFailure.UNSUPPORTED)
            safeCallCancellable { chargeDao.getByDateRange(range.first, range.last).first() }
        }
        val charges = chargesResult.getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        val sessions = charges.filter { (it.kwhCharged ?: 0.0) >= MIN_CHARGE_KWH }.take(RECENT_CHARGES_LIMIT)
        if (sessions.isEmpty()) return CarDataOutcome.Failure(PortFailure.NOT_FOUND)
        val currency = CarDataFormat.currency(settingsRepository)
        return CarDataOutcome.Result(rows = sessions.map { CarDataFormat.chargeRow(it, currency) })
    }

    private suspend fun stats(periodDays: Int): CarDataOutcome {
        val now = nowMs()
        val periodStart = CarDataPeriod.shiftDays(now, -periodDays)
        val previousStart = CarDataPeriod.shiftDays(now, -2 * periodDays)
        val trips = safeCallCancellable { tripDao.getAllSnapshot() }
            .getOrElse { return CarDataOutcome.Failure(PortFailure.FAILED) }
        val recentTrips = trips.filter { it.startTs >= periodStart }
        val previousTrips = trips.filter { it.startTs in previousStart until periodStart }
        val drainKwh = safeCallCancellable { idleDrainDao.getKwhSince(periodStart) }.getOrDefault(0.0)
        val drainHours = safeCallCancellable { idleDrainDao.getHoursSince(periodStart) }.getOrDefault(0.0)
        val stationary = if (drainKwh > MIN_IDLE_KWH) CarDataStats.Stationary(drainKwh, drainHours) else null
        val hybrid = vehicleKindMonitor.kind.value == VehicleKind.HYBRID
        val fields = CarDataStats.statsFields(periodDays, recentTrips, previousTrips, stationary, hybrid)
        if (fields.isEmpty()) return CarDataOutcome.Failure(PortFailure.NOT_FOUND)
        return CarDataOutcome.Result(fields = fields)
    }

    private companion object {
        const val QUERY_RECENT_TRIPS = "recent_trips"
        const val QUERY_TRIPS_SUMMARY = "trips_summary"
        const val QUERY_CONSUMPTION = "consumption"
        const val QUERY_CHARGES = "charges"
        const val QUERY_CHARGING_SUMMARY = "charging_summary"
        const val QUERY_STATS_WEEK = "stats_week"
        const val QUERY_STATS_MONTH = "stats_month"
        const val WEEK_DAYS = 7
        const val MONTH_DAYS = 30
        const val RECENT_TRIPS_LIMIT = 5
        const val RECENT_CHARGES_LIMIT = 10
        const val MIN_CHARGE_KWH = 0.05
        const val MIN_IDLE_KWH = 0.1
    }
}

/** Resolves a `period` argument to the inclusive local-time range it covers. */
internal object CarDataPeriod {
    private const val WEEK_DAYS = 7
    private val ISO_DAY = Regex("""\d{4}-\d{2}-\d{2}""")

    /** Returns the inclusive range, or null when the period text is not a supported period. */
    fun range(period: String?, nowMs: Long): LongRange? {
        val key = period?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: DEFAULT_PERIOD
        val today = startOfDay(nowMs)
        val dayStartYesterday = shiftDays(today, -1)
        return when (key) {
            "today" -> today..(shiftDays(today, 1) - 1)
            "yesterday" -> dayStartYesterday..(shiftDays(dayStartYesterday, 1) - 1)
            "this_week", "week" -> thisWeekStart(today)..nowMs
            "last_week" -> lastWeekRange(today)
            "this_month", "month" -> monthStart(nowMs)..nowMs
            "last_month" -> lastMonthRange(nowMs)
            else -> explicitRange(key)
        }
    }

    /** [ms] moved by [days] calendar days, so day arithmetic stays correct across DST changes. */
    fun shiftDays(ms: Long, days: Int): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = ms
        calendar.add(Calendar.DAY_OF_YEAR, days)
        return calendar.timeInMillis
    }

    private fun thisWeekStart(dayStart: Long): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = dayStart
        // Monday-based week, matching the weekly statistics period.
        val shift = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7
        return shiftDays(dayStart, -shift)
    }

    private fun lastWeekRange(today: Long): LongRange {
        val thisStart = thisWeekStart(today)
        return shiftDays(thisStart, -WEEK_DAYS)..(thisStart - 1)
    }

    private fun monthStart(nowMs: Long): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = nowMs
        calendar.set(Calendar.DAY_OF_MONTH, 1)
        resetClock(calendar)
        return calendar.timeInMillis
    }

    private fun lastMonthRange(nowMs: Long): LongRange {
        val currentStart = monthStart(nowMs)
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = currentStart
        calendar.add(Calendar.MONTH, -1)
        return calendar.timeInMillis..(currentStart - 1)
    }

    private fun explicitRange(key: String): LongRange? {
        val parts = key.split("..")
        if (parts.size != 2) return null
        val from = parseDay(parts[0].trim(), endOfDay = false) ?: return null
        val to = parseDay(parts[1].trim(), endOfDay = true) ?: return null
        return if (from <= to) from..to else null
    }

    private fun parseDay(value: String, endOfDay: Boolean): Long? {
        if (!ISO_DAY.matches(value)) return null
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        val day = try {
            format.parse(value)
        } catch (error: ParseException) {
            null
        } ?: return null
        return if (endOfDay) shiftDays(day.time, 1) - 1 else day.time
    }

    private fun startOfDay(nowMs: Long): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = nowMs
        resetClock(calendar)
        return calendar.timeInMillis
    }

    private fun resetClock(calendar: Calendar) {
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
    }

    private const val DEFAULT_PERIOD = "this_week"
}

/** Formats car-data fields and rows for the model-facing result. */
internal object CarDataFormat {
    fun fixed1(value: Double): String = String.format(Locale.US, "%.1f", value)

    fun fixed2(value: Double): String = String.format(Locale.US, "%.2f", value)

    fun dateTime(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

    /** The configured currency symbol, or empty when none is set. */
    suspend fun currency(settings: SettingsRepository): String =
        safeCallCancellable { settings.getCurrencySymbol() }.getOrNull()?.takeIf { it.isNotBlank() }.orEmpty()

    fun tripSummaryFields(summary: TripSummary, currency: String): List<DataField> = buildList {
        add(DataField("Trips", summary.tripCount.toString()))
        add(DataField("Distance", fixed1(summary.totalKm), "km"))
        add(DataField("Energy", fixed1(summary.totalKwh), "kWh"))
        if (summary.totalKm > 0.5) {
            add(DataField("Consumption", fixed1(summary.totalKwh / summary.totalKm * 100), "kWh/100 km"))
        }
        add(DataField("Cost", fixed2(summary.totalCost), currency.ifEmpty { null }))
        if (summary.totalFuelLiters > 0.0) {
            add(DataField("Fuel", fixed1(summary.totalFuelLiters), "L"))
            add(DataField("Fuel cost", fixed2(summary.totalFuelCost), currency.ifEmpty { null }))
            if (summary.totalKm > 0.5) {
                add(DataField("Fuel consumption", fixed1(summary.totalFuelLiters / summary.totalKm * 100), "L/100 km"))
            }
        }
    }

    fun tripRow(trip: TripEntity, currency: String): List<DataField> = buildList {
        add(DataField("Started", dateTime(trip.startTs)))
        trip.distanceKm?.let { add(DataField("Distance", fixed1(it), "km")) }
        trip.kwhConsumed?.let { add(DataField("Energy", fixed1(it), "kWh")) }
        val km = trip.distanceKm ?: 0.0
        val kwh = trip.kwhConsumed
        if (km > 0.5 && kwh != null) {
            add(DataField("Consumption", fixed1(kwh / km * 100), "kWh/100 km"))
        }
        trip.cost?.let { add(DataField("Cost", fixed2(it), currency.ifEmpty { null })) }
        val fuel = trip.fuelLiters?.takeIf { it > 0.0 }
        if (fuel != null) {
            add(DataField("Fuel", fixed1(fuel), "L"))
            trip.fuelCost?.takeIf { it > 0.0 }?.let { add(DataField("Fuel cost", fixed2(it), currency.ifEmpty { null })) }
        }
    }

    fun chargeRow(charge: ChargeEntity, currency: String): List<DataField> = buildList {
        add(DataField("Started", dateTime(charge.startTs)))
        charge.type?.takeIf { it.isNotBlank() }?.let { add(DataField("Type", it)) }
        charge.kwhCharged?.let { add(DataField("Energy", fixed1(it), "kWh")) }
        charge.cost?.let { add(DataField("Cost", fixed2(it), currency.ifEmpty { null })) }
        val socStart = charge.socStart
        val socEnd = charge.socEnd
        if (socStart != null && socEnd != null) add(DataField("SOC", "$socStart-$socEnd", "%"))
    }

    fun signedPercent(value: Double): String {
        val magnitude = fixed1(kotlin.math.abs(value))
        return if (value >= 0.0) "+$magnitude%" else "-$magnitude%"
    }
}

/**
 * Weekly and monthly statistics formatted in English from stored values, independent of the
 * app language and locale (v1 took these from the localized insight text).
 */
internal object CarDataStats {
    data class Stationary(val kwh: Double, val hours: Double)

    /**
     * Returns the fields for a [periodDays]-day window compared with the previous window of the
     * same length, or an empty list when the window has neither trips nor [stationary] drain.
     */
    fun statsFields(
        periodDays: Int,
        recentTrips: List<TripEntity>,
        previousTrips: List<TripEntity>,
        stationary: Stationary?,
        hybrid: Boolean,
    ): List<DataField> {
        if (recentTrips.isEmpty() && stationary == null) return emptyList()
        val fields = ArrayList<DataField>()
        fields += DataField("Period", "$periodDays days")
        addConsumption(fields, recentTrips, previousTrips, hybrid)
        addTrips(fields, recentTrips, previousTrips)
        if (stationary != null) {
            fields += DataField("Stationary energy", CarDataFormat.fixed1(stationary.kwh), "kWh")
            if (stationary.hours > 0.0) {
                fields += DataField("Stationary time", CarDataFormat.fixed1(stationary.hours), "h")
            }
        }
        return fields
    }

    private fun addConsumption(
        out: MutableList<DataField>,
        recentTrips: List<TripEntity>,
        previousTrips: List<TripEntity>,
        hybrid: Boolean,
    ) {
        // On a hybrid only trips known to have burned no fuel rate electric consumption.
        val recent = InsightStatsAggregator.consumptionTrips(recentTrips, hybrid)
        val previous = InsightStatsAggregator.consumptionTrips(previousTrips, hybrid)
        val recentKm = recent.sumOf { it.distanceKm ?: 0.0 }
        if (recentKm <= 0.0) return
        val recentConsumption = recent.sumOf { it.kwhConsumed ?: 0.0 } / recentKm * 100
        if (recentConsumption <= 0.0) return
        out += DataField("Consumption", CarDataFormat.fixed1(recentConsumption), "kWh/100 km")
        val previousKm = previous.sumOf { it.distanceKm ?: 0.0 }
        if (previousKm <= 0.0) return
        val previousConsumption = previous.sumOf { it.kwhConsumed ?: 0.0 } / previousKm * 100
        if (previousConsumption <= 0.0) return
        val change = (recentConsumption - previousConsumption) / previousConsumption * 100
        out += DataField("Consumption vs previous", CarDataFormat.signedPercent(change))
    }

    private fun addTrips(
        out: MutableList<DataField>,
        recentTrips: List<TripEntity>,
        previousTrips: List<TripEntity>,
    ) {
        if (recentTrips.isEmpty()) return
        val distanceKm = recentTrips.sumOf { it.distanceKm ?: 0.0 }
        val energyKwh = recentTrips.sumOf { it.kwhConsumed ?: 0.0 }
        val shortTrips = recentTrips.count { (it.distanceKm ?: 0.0) < SHORT_TRIP_KM }
        val averageKm = distanceKm / recentTrips.size
        out += DataField("Trips", recentTrips.size.toString())
        out += DataField("Distance", CarDataFormat.fixed1(distanceKm), "km")
        out += DataField("Energy", CarDataFormat.fixed1(energyKwh), "kWh")
        if (shortTrips > 0) {
            out += DataField("Short trips", "$shortTrips of ${recentTrips.size} under 5 km")
        }
        out += DataField("Average trip", CarDataFormat.fixed1(averageKm), "km")
        if (previousTrips.isEmpty()) return
        val tripChange = (recentTrips.size - previousTrips.size).toDouble() / previousTrips.size * 100
        out += DataField("Trips vs previous", CarDataFormat.signedPercent(tripChange))
        val previousAverage = previousTrips.sumOf { it.distanceKm ?: 0.0 } / previousTrips.size
        if (previousAverage > 0.0) {
            val distanceChange = (averageKm - previousAverage) / previousAverage * 100
            out += DataField("Average trip vs previous", CarDataFormat.signedPercent(distanceChange))
        }
    }

    private const val SHORT_TRIP_KM = 5.0
}
