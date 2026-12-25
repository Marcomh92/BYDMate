package com.bydmate.app.ui.debug

import android.media.AudioAttributes
import android.media.AudioManager
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Data model of the debug-only head-unit spike (plan Section 6.2 P8-S2, checks 1-12 plus the
 * W-25 additions, checks 13-20).
 *
 * Nothing here is part of a production feature: the screen and its probes exist only to record
 * the car-side answers for plan Section 11 on the head unit itself. Every recorded line is
 * content-free: counts, flags, timings, modes and state names, never a contact, number or text.
 */

/** Outcome of one check: pass, fail or couldn't measure. */
enum class SpikeVerdict {
    PASS,
    FAIL,
    CANNOT_MEASURE,
    ;

    /** Label used in the exported file and the copy block. */
    val label: String
        get() = when (this) {
            PASS -> "PASS"
            FAIL -> "FAIL"
            CANNOT_MEASURE -> "COULD NOT MEASURE"
        }

    companion object {
        /** Parses a stored label back into the enum; null for the legacy/unknown name. */
        fun fromName(name: String): SpikeVerdict? = entries.firstOrNull { it.name == name }
    }
}

/**
 * One recorded result line, appended under a unique [id] so repeat recordings of one check never
 * replace each other (W-25: H1). [item] names the check and condition, [value] is content-free.
 */
data class SpikeResult(
    val id: String,
    val item: String,
    val value: String,
    val wallMs: Long = 0L,
    val verdict: SpikeVerdict? = null,
)

/** One timeline event; persisted across starts so check 5 can cover 5 car starts. */
data class SpikeTimelineEvent(
    val wallMs: Long,
    val elapsedMs: Long,
    val source: String,
    val detail: String,
)

/** AudioManager snapshot for checks 1, 3, 4, 12 and 16. */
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
    val ringVolume: Int = -1,
    val ringVolumeMax: Int = -1,
) {
    val modeName: String get() = audioModeName(mode)
    val ringerModeName: String get() = ringerModeName(ringerMode)

    fun describe(): String =
        "mode=$modeName ringer=$ringerModeName sco=$isBluetoothScoOn speaker=$isSpeakerphoneOn " +
            "musicActive=$isMusicActive musicVol=$musicVolume/$musicVolumeMax " +
            "voiceCallVol=$voiceCallVolume/$voiceCallVolumeMax ringVol=$ringVolume/$ringVolumeMax"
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

    /** Ringtone or communication-request usage: the car's ringtone player. */
    val isRingtone: Boolean
        get() = usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
            usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST

    fun short(): String =
        "uid=$clientUid${if (isOwnUid) "(own)" else ""} usage=$usageName session=$audioSessionId " +
            "active=$isActive playerType=$playerType"
}

/** Raw AudioRecord capture statistics (checks 2, 18). */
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

/**
 * One recognizer round trip over captured PCM (check 2). Only the utterance count and each
 * utterance's character length are kept: recognized speech can contain anything the driver
 * said, so the text itself is never stored or exported (W-25 privacy).
 */
data class SpikeSttOutcome(
    val sourceName: String,
    val peakDbfs: Double,
    val ready: Boolean,
    val language: String,
    val utteranceCount: Int,
    val utteranceChars: List<Int>,
    val failureCount: Int,
    val modeName: String,
    val error: String? = null,
) {
    fun describe(): String = if (error != null) {
        "error=$error ready=$ready lang=$language mode=$modeName"
    } else {
        "ready=$ready lang=$language source=$sourceName peak=${formatDb(peakDbfs)} " +
            "utteranceCount=$utteranceCount utteranceChars=[${utteranceChars.joinToString(",")}] " +
            "failureCount=$failureCount mode=$modeName"
    }
}

/**
 * Result of the own-TTS-versus-Maps-guidance sampling (check 12, W-25 M3).
 *
 * The verdict follows the production criteria of `AndroidAudioActivityPort`: playback belongs to
 * the app when its client UID equals the app UID, and navigation guidance counts only from an
 * active configuration with navigation-guidance usage and another UID. Session ids are recorded
 * for the plan record only; the verdict does not depend on them.
 */
data class SpikeTtsProbe(
    val ready: Boolean,
    val enqueued: Boolean,
    val configsReadable: Boolean,
    val ownConfigSeen: Boolean,
    val ownWhileSpeaking: Boolean,
    val ownUids: List<Int>,
    val ownUsages: List<String>,
    val ownSessions: List<Int>,
    val guidanceSeen: Boolean,
    val guidanceActiveSeen: Boolean,
    val guidanceUids: List<Int>,
    val guidanceSessions: List<Int>,
    val verdict: SpikeVerdict,
    val reason: String,
) {
    fun describe(): String =
        "ready=$ready enqueued=$enqueued configsReadable=$configsReadable ownSeen=$ownConfigSeen " +
            "ownWhileSpeaking=$ownWhileSpeaking ownUids=${ownUids.joinToString(",")} " +
            "ownUsages=${ownUsages.joinToString(",")} ownSessions=${ownSessions.joinToString(",")} " +
            "guidanceSeen=$guidanceSeen guidanceActive=$guidanceActiveSeen " +
            "guidanceUids=${guidanceUids.joinToString(",")} guidanceSessions=${guidanceSessions.joinToString(",")} " +
            "verdict=${verdict.name} reason=$reason"
}

/** One measurement report: the content-free value and the verdict it supports. */
data class SpikeProbeReport(
    val value: String,
    val verdict: SpikeVerdict,
)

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

/** Check 13: the two call sources, the link state and the audio mode as sampled right now. */
data class SpikeCallState(
    val portActive: Boolean = false,
    val portRinging: Boolean = false,
    val linkState: String = "idle",
    val audioMode: Int = -1,
    val telecomInCall: Boolean? = null,
    val telecomPermission: Boolean = false,
    val linkConnected: Boolean = false,
) {
    /** Situation label shared by the TTS and mic records: idle, ringing, call or ringing+call. */
    val condition: String
        get() = conditionOf(portActive, portRinging, audioMode, telecomInCall)

    fun describe(): String =
        "portActive=$portActive portRinging=$portRinging link=$linkState mode=${audioModeName(audioMode)} " +
            "telecom=$telecomInCall telecomPermission=$telecomPermission linkConnected=$linkConnected"

    companion object {
        /** Situation label from the individual sources. */
        fun conditionOf(portActive: Boolean, portRinging: Boolean, audioMode: Int, telecomInCall: Boolean?): String {
            val active = portActive || telecomInCall == true ||
                audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION
            val ringing = portRinging || audioMode == AudioManager.MODE_RINGTONE
            return when {
                active && ringing -> "ringing+call"
                active -> "call"
                ringing -> "ringing"
                else -> "idle"
            }
        }
    }
}

/** Check 14: Bluetooth adapter, bonded device types and the four LNK-1 profiles. */
data class SpikeBluetoothSnapshot(
    val adapterAvailable: Boolean = false,
    val enabled: Boolean = false,
    val bondedCount: Int = 0,
    val deviceTypes: List<Int> = emptyList(),
    val headset: Int = -1,
    val a2dp: Int = -1,
    val a2dpSink: Int = -1,
    val headsetClient: Int = -1,
) {
    /** True when any of profiles 1, 2, 11 or 16 reports connected. */
    val anyConnected: Boolean
        get() = listOf(headset, a2dp, a2dpSink, headsetClient).any { it == PROFILE_STATE_CONNECTED }

    fun describe(): String =
        "adapter=$adapterAvailable enabled=$enabled bonded=$bondedCount " +
            "types=[${deviceTypes.joinToString(",") { deviceTypeName(it) }}] " +
            "profile1(HEADSET)=${profileStateName(headset)} profile2(A2DP)=${profileStateName(a2dp)} " +
            "profile11(A2DP_SINK)=${profileStateName(a2dpSink)} " +
            "profile16(HEADSET_CLIENT)=${profileStateName(headsetClient)}"
}

/** Check 10: the last sample persisted by the wake watch. */
data class SpikeWatchAnchor(
    val wallMs: Long,
    val elapsedMs: Long,
    val uptimeMs: Long,
    val bootCount: Int,
    val powerState: Int? = null,
    val gear: Int? = null,
    val belt: Int? = null,
    val ignitionReady: Boolean? = null,
    val ignitionPowered: Boolean? = null,
    val ignitionPower: String? = null,
    val offElapsedMs: Long? = null,
    val offWallMs: Long? = null,
    val zone: String = "",
    val offsetMs: Int = 0,
) {
    fun describe(): String =
        "wall=${formatDateTime(wallMs)} elapsedMs=$elapsedMs uptimeMs=$uptimeMs bootCount=$bootCount " +
            "powerState=$powerState gear=$gear belt=$belt ignitionReady=$ignitionReady " +
            "ignitionPowered=$ignitionPowered ignitionPower=$ignitionPower " +
            "offElapsedMs=$offElapsedMs offWallMs=$offWallMs tz=$zone (${formatOffset(offsetMs)})"
}

/** Check 10: what happened between the last awake heartbeat and the first sample after the gap. */
data class SpikeWakeObservation(
    val detectedWallMs: Long,
    val previousWallMs: Long,
    val previousElapsedMs: Long,
    val previousUptimeMs: Long,
    val wallDeltaMs: Long,
    val elapsedDeltaMs: Long,
    val uptimeDeltaMs: Long,
    val sleepMs: Long,
    val rebooted: Boolean,
    val bootCountBefore: Int,
    val bootCountAfter: Int,
    val offGapMs: Long,
    val awakeAfterOffMs: Long?,
    val lastPowerState: Int?,
    val lastGear: Int?,
    val lastBelt: Int?,
    val lastIgnitionReady: Boolean?,
    val lastIgnitionPowered: Boolean?,
    val wakePowerState: Int?,
    val wakeGear: Int?,
    val wakeBelt: Int?,
    val wakeIgnitionReady: Boolean?,
    val wakeIgnitionPowered: Boolean?,
    val wakeIgnitionPower: String?,
    val wakeZone: String,
    val wakeOffsetMs: Int,
    val verdict: SpikeVerdict,
    val reason: String,
) {
    fun describe(): String =
        "detected=${formatDateTime(detectedWallMs)} prevWall=${formatDateTime(previousWallMs)} " +
            "prevElapsedMs=$previousElapsedMs prevUptimeMs=$previousUptimeMs wallDeltaMs=$wallDeltaMs " +
            "elapsedDeltaMs=$elapsedDeltaMs uptimeDeltaMs=$uptimeDeltaMs sleepMs=$sleepMs rebooted=$rebooted " +
            "bootCount=$bootCountBefore->$bootCountAfter offGapMs=$offGapMs awakeAfterOffMs=$awakeAfterOffMs " +
            "before[power=${lastPowerState} gear=$lastGear belt=$lastBelt ready=$lastIgnitionReady " +
            "powered=$lastIgnitionPowered] after[power=${wakePowerState} gear=$wakeGear belt=$wakeBelt " +
            "ready=$wakeIgnitionReady powered=$wakeIgnitionPowered ignition=${wakeIgnitionPower.orEmpty()} " +
            "tz=$wakeZone (${formatOffset(wakeOffsetMs)})] verdict=${verdict.name} reason=$reason"
}

/** Check 10: persisted form of the last wake observation for the screen and the export. */
data class SpikeWakeSnapshot(
    val wallMs: Long,
    val verdict: SpikeVerdict,
    val text: String,
)

private val DIGIT = Regex("""\d""")

/**
 * Check 8: one PBAP call-history path pull. Never carries contact data; [describe] also leaves out
 * the call times and reports only their count and format.
 */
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
            // Only the shape of the call times is exported: the times themselves are phone content.
            "datetimes=${callDateTimes.size} " +
            "datetimeFormats=${callDateTimes.map { it.replace(DIGIT, "d") }.distinct().joinToString(",")} " +
            "irmcProps=${irmcProperties.joinToString(",")} " +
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
enum class SpikeBusy { NONE, TTS, MIC, STT, KEYSTORE, PBAP, RFCOMM, WATCH, CHIME, EXPORT, NAV, STARTUP }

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

/** BluetoothProfile connection state name with its numeric value. */
internal fun profileStateName(state: Int): String = when (state) {
    PROFILE_STATE_DISCONNECTED -> "DISCONNECTED(0)"
    PROFILE_STATE_CONNECTING -> "CONNECTING(1)"
    PROFILE_STATE_CONNECTED -> "CONNECTED(2)"
    PROFILE_STATE_DISCONNECTING -> "DISCONNECTING(3)"
    else -> "STATE($state)"
}

/** BluetoothDevice type name with its numeric value (the transport a device uses). */
internal fun deviceTypeName(type: Int): String = when (type) {
    1 -> "CLASSIC(1)"
    2 -> "LE(2)"
    3 -> "DUAL(3)"
    else -> "TYPE($type)"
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

// BluetoothProfile connection state values (public on BluetoothProfile; repeated for the pocket
// helper above without pulling the Android Bluetooth class into pure formatting helpers).
internal const val PROFILE_STATE_DISCONNECTED = 0
internal const val PROFILE_STATE_CONNECTING = 1
internal const val PROFILE_STATE_CONNECTED = 2
internal const val PROFILE_STATE_DISCONNECTING = 3
