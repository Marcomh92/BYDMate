package com.bydmate.app.data.automation.triggers

import java.time.ZoneId

/**
 * Shared car-start trigger rule (Section 4.5.3): a `car_start` reminder fires on the first car
 * start after creation, or on every start with `every_time` (at most once an hour, optionally
 * only on the weekdays of its mask). The start edge itself comes from `CarSignalsPort.events`
 * ([com.bydmate.app.assistant.signals.CarSignalEvent.Start]).
 */
object CarStartDetector {
    /** One car start evaluated against a car-start reminder's stored state. */
    data class StartCheck(
        val everyTime: Boolean,
        val firedCount: Int,
        val lastFiredAtMs: Long?,
        val startAtMs: Long,
        val daysMask: Int,
        val zone: ZoneId,
    )

    /**
     * True when a car-start reminder may fire at [StartCheck.startAtMs]: a `once` reminder that
     * never fired ([StartCheck.firedCount] 0), or an `every_time` reminder outside its hourly
     * cooldown; in both cases only when the weekday mask allows the local weekday.
     */
    fun qualifies(check: StartCheck): Boolean {
        if (!TriggerSchedule.weekdayAllowed(check.daysMask, check.startAtMs, check.zone)) return false
        if (!check.everyTime) return check.firedCount == 0
        return !TriggerSchedule.withinCooldown(check.lastFiredAtMs, check.startAtMs)
    }
}
