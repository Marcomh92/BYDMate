package com.bydmate.app.ui.debug

import android.media.AudioAttributes
import android.media.AudioManager
import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Data model of the debug-only head-unit spike (plan Section 6.2 P8-S2, checks 1-12).
 *
 * Nothing here is part of a production feature: the screen and its probes exist only to record
 * the car-side answers for plan Section 11 on the head unit itself.
 */

/** One recorded result line, formatted so the user can copy it into plan Section 11. */
data class SpikeResult(val item: String, val value: String)

/** One timeline event; persisted across starts so check 5 can cover 5 car starts. */
data class SpikeTimelineEvent(
    val wallMs: Long,
    val elapsedMs: Long,
    val source: String,
    val detail: String,
)

/** Last-seen anchor for check 10 (sleep while the car is off). */
data class SpikeSeen(
    val wallMs: Long,
    val elapsedMs: Long,
    val uptimeMs: Long,
)

/** AudioManager snapshot for checks 1, 3, 4 and 12. */
data class SpikeAudioState(
    val mode: Int = -1,
    val ringerMode: Int = -1,
    val isMusicActive: Boolean = false,
    val isBluetoothScoOn: Boolean = false,
    val isSpeakerphoneOn: Boolean = false,
    val musicVolume: Int = -1,
    val musicVolumeMax: Int = -1,
    val voiceCallVolume: Int = -1,
    val voiceCallVolumeMax: Int = -1,
) {
    val modeName: String get() = audioModeName(mode)
    val ringerModeName: String get() = ringerModeName(ringerMode)

    fun describe(): String =
        "mode=$modeName ringer=$ringerModeName sco=$isBluetoothScoOn speaker=$isSpeakerphoneOn " +
            "musicActive=$isMusicActive musicVol=$musicVolume/$musicVolumeMax " +
            "voiceCallVol=$voiceCallVolume/$voiceCallVolumeMax"
}

/** One active playback configuration, with the own-UID classification of check 12. */
data class SpikePlaybackConfig(
    val clientUid: Int,
    val isOwnUid: Boolean,
    val playerType: Int,
    val usage: Int,
    val usageName: String,
    val contentType: Int,
    val audioSessionId: Int,
    val isActive: Boolean,
) {
    val isNavigationGuidance: Boolean get() = usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE

    fun short(): String =
        "uid=$clientUid${if (isOwnUid) "(own)" else ""} usage=$usageName session=$audioSessionId " +
            "active=$isActive playerType=$playerType"
}

/** Raw AudioRecord capture statistics (checks 2 and 12). */
data class SpikeMicOutcome(
    val sourceName: String,
    val peakDbfs: Double,
    val rmsDbfs: Double,
    val frames: Int,
    val durationMs: Long,
    val error: String? = null,
) {
    fun describe(modeName: String, ringerName: String): String = if (error != null) {
        "error=$error mode=$modeName ringer=$ringerName"
    } else {
        "source=$sourceName peak=${formatDb(peakDbfs)} rms=${formatDb(rmsDbfs)} frames=$frames " +
            "ms=$durationMs mode=$modeName ringer=$ringerName"
    }
}

/** One recognizer round trip over captured PCM (check 2). */
data class SpikeSttOutcome(
    val sourceName: String,
    val peakDbfs: Double,
    val ready: Boolean,
    val language: String,
    val utterances: List<String>,
    val failures: List<String>,
    val modeName: String,
    val error: String? = null,
) {
    fun describe(): String = if (error != null) {
        "error=$error ready=$ready lang=$language mode=$modeName"
    } else {
        "ready=$ready lang=$language source=$sourceName peak=${formatDb(peakDbfs)} " +
            "utterances=[${utterances.joinToString(" | ")}] failures=[${failures.joinToString(" | ")}] " +
            "mode=$modeName"
    }
}

/** Result of the own-TTS-versus-Maps-guidance sampling (check 12). */
data class SpikeTtsProbe(
    val ready: Boolean,
    val enqueued: Boolean,
    val ownConfigSeen: Boolean,
    val ownUids: List<Int>,
    val ownUsages: List<String>,
    val ownSessions: List<Int>,
    val guidanceSeen: Boolean,
    val guidanceUids: List<Int>,
    val guidanceSessions: List<Int>,
) {
    /**
     * True only when both sides were observed and the app's own audio sessions differ from the
     * guidance sessions, so the hold rule of Section 4.8.3 can exclude the app's own playback from
     * navigation guidance. Guidance entries of the app's own UID are already excluded when the
     * probe is built, so the session comparison is the separating evidence.
     */
    val distinguishable: Boolean
        get() = ownConfigSeen && guidanceSeen &&
            ownSessions.isNotEmpty() && ownSessions.none { it in guidanceSessions }

    fun describe(): String =
        "ready=$ready enqueued=$enqueued ownSeen=$ownConfigSeen ownUids=${ownUids.joinToString(",")} " +
            "ownUsages=${ownUsages.joinToString(",")} ownSessions=${ownSessions.joinToString(",")} " +
            "guidanceSeen=$guidanceSeen guidanceUids=${guidanceUids.joinToString(",")} " +
            "guidanceSessions=${guidanceSessions.joinToString(",")} distinguishable=$distinguishable"
}

/** Check 6 outcome: the Keystore round trip and what the platform reports about the key. */
data class SpikeKeystoreOutcome(
    val ok: Boolean,
    val summary: String,
)

/** Head-unit wall clock, time zone and boot-derived times (check 7). */
data class SpikeClockState(
    val nowMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val uptimeMs: Long = 0L,
    val bootWallMs: Long = 0L,
    val timeZoneId: String = "",
    val offsetMs: Int = 0,
    val autoTime: Int = -1,
    val autoTimeZone: Int = -1,
    val persistedTimeZone: String? = null,
    val localeTag: String = "",
) {
    fun describe(): String =
        "now=${formatDateTime(nowMs)} tz=$timeZoneId (${formatOffset(offsetMs)}) " +
            "autoTime=$autoTime autoTimeZone=$autoTimeZone locale=$localeTag " +
            "bootWall=${formatDateTime(bootWallMs)} elapsedSinceBootMs=$elapsedMs uptimeMs=$uptimeMs " +
            "persistedTz=${persistedTimeZone ?: "?"}"
}

/** Check 10: what happened between the previous spike screen open and this one. */
data class SpikeSleepObservation(
    val previousWallMs: Long,
    val previousElapsedMs: Long,
    val previousUptimeMs: Long,
    val wallDeltaMs: Long,
    val elapsedDeltaMs: Long,
    val uptimeDeltaMs: Long,
    val sleepMs: Long,
    val rebooted: Boolean,
) {
    fun describe(): String =
        "prevWall=${formatDateTime(previousWallMs)} prevElapsedMs=$previousElapsedMs " +
            "prevUptimeMs=$previousUptimeMs wallDeltaMs=$wallDeltaMs elapsedDeltaMs=$elapsedDeltaMs " +
            "uptimeDeltaMs=$uptimeDeltaMs sleepMs=$sleepMs rebooted=$rebooted"
}

/** Check 8: one PBAP call-history path pull. Carries counts and wire values, never contact data. */
data class SpikePbapReport(
    val path: String,
    val ok: Boolean,
    val bytes: Int = 0,
    val cards: Int = 0,
    val parsedContacts: Int = 0,
    val firstCardLooksLikeOwner: Boolean? = null,
    val firstCardProperties: List<String> = emptyList(),
    val missedCount: Int = 0,
    val callDateTimes: List<String> = emptyList(),
    val irmcProperties: List<String> = emptyList(),
    val elapsedMs: Long = 0L,
    val error: String? = null,
) {
    fun describe(): String = if (!ok) {
        "failed error=$error elapsedMs=$elapsedMs"
    } else {
        "bytes=$bytes cards=$cards parsed=$parsedContacts firstOwner=$firstCardLooksLikeOwner " +
            "firstProps=${firstCardProperties.joinToString(",")} missed=$missedCount " +
            "datetimes=${callDateTimes.joinToString(",")} irmcProps=${irmcProperties.joinToString(",")} " +
            "elapsedMs=$elapsedMs"
    }
}

/** Check 11: two RFCOMM channels open to the same phone at once. */
data class SpikeRfcommReport(
    val aConnected: Boolean,
    val bConnected: Boolean,
    val aPullOk: Boolean,
    val bPullOk: Boolean,
    val elapsedMs: Long,
    val error: String? = null,
) {
    fun describe(): String =
        "aConnected=$aConnected bConnected=$bConnected aPullOk=$aPullOk bPullOk=$bPullOk " +
            "elapsedMs=$elapsedMs error=${error ?: "none"}"
}

/** Which long-running probe currently owns the screen's single busy slot. */
enum class SpikeBusy { NONE, TTS, MIC, STT, KEYSTORE, PBAP, RFCOMM }

/**
 * Process anchor for the spike. Android exposes no public process-start timestamp, so this is
 * captured when any spike class is first touched (the screen opening) and labelled as such.
 */
internal object SpikeProcessClock {
    val startedElapsedMs: Long = SystemClock.elapsedRealtime()
    val startedUptimeMs: Long = SystemClock.uptimeMillis()
    val startedWallMs: Long = System.currentTimeMillis()
}

/** AudioManager mode name with its numeric value, e.g. `RINGTONE(1)`. */
internal fun audioModeName(mode: Int): String = when (mode) {
    AudioManager.MODE_NORMAL -> "NORMAL(0)"
    AudioManager.MODE_RINGTONE -> "RINGTONE(1)"
    AudioManager.MODE_IN_CALL -> "IN_CALL(2)"
    AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION(3)"
    else -> "MODE($mode)"
}

/** Ringer mode name with its numeric value. */
internal fun ringerModeName(ringerMode: Int): String = when (ringerMode) {
    AudioManager.RINGER_MODE_SILENT -> "SILENT(0)"
    AudioManager.RINGER_MODE_VIBRATE -> "VIBRATE(1)"
    AudioManager.RINGER_MODE_NORMAL -> "NORMAL(2)"
    else -> "RINGER($ringerMode)"
}

/** dBFS with one decimal; digital silence floors at -120 dBFS. */
internal fun formatDb(dbfs: Double): String = String.format(Locale.US, "%.1f dBFS", dbfs)

/** UTC offset as `+HH:MM`. */
internal fun formatOffset(offsetMs: Int): String {
    val totalMinutes = offsetMs / 60_000
    val sign = if (totalMinutes < 0) "-" else "+"
    val hours = kotlin.math.abs(totalMinutes) / 60
    val minutes = kotlin.math.abs(totalMinutes) % 60
    return String.format(Locale.US, "%s%02d:%02d", sign, hours, minutes)
}

/** Local wall-clock time `HH:mm:ss.SSS` for timeline rows. */
internal fun formatClock(wallMs: Long): String =
    Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()).format(CLOCK_FORMAT)

/** Local date-time `yyyy-MM-dd HH:mm:ss` for result lines. */
internal fun formatDateTime(wallMs: Long): String =
    Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()).format(DATE_TIME_FORMAT)

// Immutable formatters, shared across threads: the timeline renders one row per event per tick.
private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
private val DATE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

/** Replaces newlines and the store separator so a value stays one persisted line. */
internal fun String.oneLine(): String = replace('\n', ' ').replace('\r', ' ').replace('|', '/')
