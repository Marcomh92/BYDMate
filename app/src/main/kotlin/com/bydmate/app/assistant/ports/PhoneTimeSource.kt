package com.bydmate.app.assistant.ports

import java.time.ZoneId

/**
 * The one clock and calendar zone per question (D-4).
 *
 * Phone timestamps are compared with [phoneNowMs]; durations use [elapsedRealtimeMs], which
 * counts deep sleep; calendar times are shown, spoken and sent to the model in [calendarZone].
 * The production implementation is provided by `PhoneLinkModule` over `LinkClockSync` and the
 * monotonic boot clock.
 */
interface PhoneTimeSource {
    /**
     * Current phone-aligned time in epoch milliseconds: the phone's clock when a link offset is
     * known, otherwise the head unit's wall clock.
     */
    fun phoneNowMs(): Long

    /** Monotonic milliseconds since boot, including deep sleep; for durations only. */
    fun elapsedRealtimeMs(): Long

    /** The phone's time zone from the last link sync, or the device default when none is known. */
    fun calendarZone(): ZoneId
}
