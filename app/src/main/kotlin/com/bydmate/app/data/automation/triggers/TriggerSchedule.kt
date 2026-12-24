package com.bydmate.app.data.automation.triggers

import com.bydmate.app.data.reminders.RecurrenceEvaluator
import java.time.ZoneId

/**
 * Shared schedule rules for car and place triggers (Section 4.5.5): the weekday mask and the
 * hourly `every_time` cooldown. Used by the reminder engine and the automation trigger kinds
 * (P10-U5).
 */
object TriggerSchedule {
    /** `every_time` fires each qualifying event, at most once an hour. */
    const val HOURLY_COOLDOWN_MS: Long = RecurrenceEvaluator.HOURLY_COOLDOWN_MS

    /** True while [lastFiredAtMs] is inside the hourly cooldown at [nowMs]. */
    fun withinCooldown(lastFiredAtMs: Long?, nowMs: Long): Boolean =
        lastFiredAtMs != null && nowMs >= lastFiredAtMs && nowMs - lastFiredAtMs < HOURLY_COOLDOWN_MS

    /** True when the weekday mask allows the local day of [atMs] in [zone]; a zero mask allows every day. */
    fun weekdayAllowed(daysMask: Int, atMs: Long, zone: ZoneId): Boolean =
        RecurrenceEvaluator.weekdayAllowed(daysMask, atMs, zone)
}
