package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.ports.ChargeLogOutcome
import com.bydmate.app.assistant.ports.ChargeLogRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.cost.CostCalculator
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manual charge-session logging behind `log_charge` (Section 4.7; ports the v1 `add_charge`
 * handler).
 *
 * A session gets the driver's explicit cost when given ([ChargeEntity.costManual] = true); without
 * one the cost calculator prices it from the configured tariffs. `whenText` accepts `yesterday`
 * or a date as `YYYY-MM-DD`, logged at local noon of that day (the calendar day decides the tariff
 * period); blank or absent logs the session now; any other text fails with
 * [PortFailure.UNSUPPORTED] instead of silently logging at the wrong time. `place` is accepted for
 * the port contract but not persisted: the charge table has no place column, so the result detail
 * reports only the stored cost in the configured currency.
 */
@Singleton
class ChargeLogService @Inject constructor(
    private val chargeDao: ChargeDao,
    private val costCalculator: CostCalculator,
    private val settingsRepository: SettingsRepository,
) {
    /** Test seam: wall clock that anchors "now" and `yesterday`. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Saves one manual AC session; fails with UNSUPPORTED for an unparseable `whenText`. */
    suspend fun log(request: ChargeLogRequest): ChargeLogOutcome {
        if (!request.kwh.isFinite() || request.kwh <= 0.0) {
            return ChargeLogOutcome.Failure(PortFailure.FAILED)
        }
        val startTs = resolveStartTs(request.whenText)
            ?: return ChargeLogOutcome.Failure(PortFailure.UNSUPPORTED)
        val (cost, costManual) = resolveCost(request.kwh, request.cost, startTs)
        val entity = ChargeEntity(
            startTs = startTs,
            endTs = startTs + MANUAL_SESSION_MS,
            type = CHARGE_TYPE,
            gunState = MANUAL_GUN_STATE,
            detectionSource = MANUAL_SOURCE,
            kwhCharged = request.kwh,
            cost = cost,
            costManual = costManual,
        )
        safeCallCancellable { chargeDao.insert(entity) }
            .getOrElse { return ChargeLogOutcome.Failure(PortFailure.FAILED) }
        safeCallCancellable { costCalculator.recalculate(startTs, Long.MAX_VALUE) }
        val symbol = safeCallCancellable { settingsRepository.getCurrencySymbol() }.getOrNull()
        val amount = String.format(Locale.US, "%.2f", cost)
        val detail = if (symbol.isNullOrBlank()) amount else "$amount $symbol"
        return ChargeLogOutcome.Logged(detail)
    }

    private suspend fun resolveCost(kwh: Double, cost: Double?, startTs: Long): Pair<Double, Boolean> {
        if (cost != null) return cost to true
        val calculated = safeCallCancellable {
            costCalculator.costForNewCharge(startTs, CHARGE_TYPE, kwh)
        }.getOrNull()
        return (calculated ?: 0.0) to false
    }

    private fun resolveStartTs(whenText: String?): Long? {
        val key = whenText?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return nowMs()
        if (key == YESTERDAY) return yesterdayNoon(nowMs())
        return parseDayToNoon(key)
    }

    /** Local noon of a `YYYY-MM-DD` day, so the session lands in that calendar day's tariff periods. */
    private fun parseDayToNoon(value: String): Long? {
        if (!ISO_DAY.matches(value)) return null
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        val day = try {
            format.parse(value)
        } catch (error: ParseException) {
            null
        } ?: return null
        return day.time + NOON_OFFSET_MS
    }

    private fun yesterdayNoon(nowMs: Long): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = nowMs
        calendar.add(Calendar.DAY_OF_YEAR, -1)
        calendar.set(Calendar.HOUR_OF_DAY, NOON_HOUR)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private companion object {
        const val CHARGE_TYPE = "AC"
        const val MANUAL_SESSION_MS = 3_600_000L
        const val MANUAL_GUN_STATE = 2
        const val MANUAL_SOURCE = "manual"
        const val YESTERDAY = "yesterday"
        const val NOON_HOUR = 12
        const val NOON_OFFSET_MS = 12L * 3_600_000L
        val ISO_DAY = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}
