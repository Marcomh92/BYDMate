package com.bydmate.app.ui.debug

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.bydmate.app.util.readSystemProperty
import java.util.Locale
import java.util.TimeZone

/**
 * Check 7: the head unit's wall clock, time zone and boot-derived times.
 *
 * Read right after a quickboot to answer the plan's clock question (Section 4.3.2): whether the
 * unit's clock and zone are already correct when the app starts. `bootWallMs` is derived as
 * `now - elapsedRealtime`, so it shows the boot instant in the current zone.
 */
internal class HeadUnitSpikeClockProbe(private val context: Context) {

    /** Reads the current clock state; never throws. */
    fun read(): SpikeClockState {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val zone = runCatching { TimeZone.getDefault() }.getOrDefault(TimeZone.getTimeZone("UTC"))
        return SpikeClockState(
            nowMs = now,
            elapsedMs = elapsed,
            uptimeMs = SystemClock.uptimeMillis(),
            bootWallMs = now - elapsed,
            timeZoneId = zone.id,
            offsetMs = runCatching { zone.getOffset(now) }.getOrDefault(0),
            autoTime = globalSetting(Settings.Global.AUTO_TIME),
            autoTimeZone = globalSetting(Settings.Global.AUTO_TIME_ZONE),
            persistedTimeZone = runCatching { readSystemProperty(PERSIST_TIMEZONE) }.getOrNull(),
            localeTag = Locale.getDefault().toLanguageTag(),
        )
    }

    private fun globalSetting(key: String): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, key, -1) }.getOrDefault(-1)

    private companion object {
        const val PERSIST_TIMEZONE = "persist.sys.timezone"
    }
}
