package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioAttributes
import com.bydmate.app.assistant.signals.CallActivityProbe

/**
 * Keys and pure resolvers for the assistant's audio output and media handling.
 *
 * All preferences live in the existing `"voice"` SharedPreferences file (ADR-012); no Room schema
 * is involved. Unknown persisted values fail closed to the safe defaults documented per property,
 * including values stored under the wrong preference type.
 */
@Suppress("TooManyFunctions") // typed pref readers plus the pure route and stream resolvers
object VoiceAudioPrefs {

    const val PREFS_NAME = "voice"
    const val KEY_ASSISTANT_VOLUME = "assistant_volume"
    const val KEY_ASSISTANT_OUTPUT_ROUTE = "assistant_output_route"
    const val KEY_OUTPUT_METHOD_PREFIX = "assistant_output_method_"
    const val KEY_MEDIA_ON_LISTEN = "media_on_listen"
    const val KEY_MEDIA_ON_SPEAK = "media_on_speak"

    /** Assistant output gain in percent of the chosen stream's volume; 100% leaves it untouched. */
    const val DEFAULT_ASSISTANT_VOLUME = 100

    /** What happens to playing media while the assistant is listening or speaking. */
    val DEFAULT_MEDIA_ACTION = MediaAction.DUCK

    /** Auto keeps the capability-detected BYD stream route as the primary output. */
    val DEFAULT_OUTPUT_ROUTE = AssistantOutputRoute.AUTO

    // Android stream id literals kept local so the pure resolvers stay callable on the JVM
    // without the Android framework stubs. The media stream is 3; the accessibility stream is
    // 10 (11 is the usage id USAGE_ASSISTANCE_ACCESSIBILITY, not a stream id).
    private const val STREAM_VOICE_CALL = 0
    private const val STREAM_SYSTEM = 1
    private const val STREAM_RING = 2
    private const val STREAM_MUSIC = 3
    private const val STREAM_ALARM = 4
    private const val STREAM_NOTIFICATION = 5
    private const val STREAM_ACCESSIBILITY = 10
    private const val USAGE_NOTIFICATION_EVENT = 10

    // Stream ids the framework knows in AudioAttributes.Builder.setLegacyStreamType. Any other
    // id (the BYD custom streams 14 and 17) is mapped by the device's audio policy or falls back
    // to USAGE_UNKNOWN.
    private val KNOWN_LEGACY_STREAMS = (STREAM_VOICE_CALL..STREAM_ACCESSIBILITY).toSet()

    /** Reads the assistant output gain percent (0..100), defaulting to 100. */
    fun volumePercent(prefs: SharedPreferences): Int = clampVolumePercent(
        runCatching { prefs.getInt(KEY_ASSISTANT_VOLUME, DEFAULT_ASSISTANT_VOLUME) }
            .getOrDefault(DEFAULT_ASSISTANT_VOLUME),
    )

    /** Reads the selected output route, defaulting to [AssistantOutputRoute.AUTO]. */
    fun outputRoute(prefs: SharedPreferences): AssistantOutputRoute = AssistantOutputRoute.fromPref(
        runCatching { prefs.getString(KEY_ASSISTANT_OUTPUT_ROUTE, null) }.getOrNull(),
    )

    /** Reads the media action for the listening phase, defaulting to [MediaAction.DUCK]. */
    fun mediaOnListen(prefs: SharedPreferences): MediaAction = MediaAction.fromPref(
        runCatching { prefs.getString(KEY_MEDIA_ON_LISTEN, null) }.getOrNull(),
    )

    /** Reads the media action for the speaking phase, defaulting to [MediaAction.DUCK]. */
    fun mediaOnSpeak(prefs: SharedPreferences): MediaAction = MediaAction.fromPref(
        runCatching { prefs.getString(KEY_MEDIA_ON_SPEAK, null) }.getOrNull(),
    )

    /** The preference key holding the confirmed [AssistantOutputMethod] of [route]. */
    fun outputMethodKey(route: AssistantOutputRoute): String = KEY_OUTPUT_METHOD_PREFIX + route.prefValue

    /**
     * Returns the method the driver confirmed for [route] (the selected one by default), or null
     * when there is none or the stored value is not a method of that route.
     */
    fun savedMethod(
        prefs: SharedPreferences,
        route: AssistantOutputRoute = outputRoute(prefs),
    ): AssistantOutputMethod? {
        val stored = runCatching { prefs.getString(outputMethodKey(route), null) }.getOrNull()
        return AssistantOutputMethod.forRoute(route).firstOrNull { it.prefValue == stored }
    }

    /**
     * True when speech through [saved] has a volume apart from the media volume. A method that
     * needs the voice mode only has one while [isVoiceModeActive].
     */
    fun hasOwnVolume(saved: AssistantOutputMethod?, isVoiceModeActive: Boolean): Boolean =
        saved != null && (!saved.usesVoiceMode || isVoiceModeActive)

    /**
     * The [savedMethod] speech and beeps use right now: a method that needs communication mode is
     * set aside while a call rings or runs, so announcements stay audible on the default route.
     */
    fun usableMethod(
        prefs: SharedPreferences,
        isCallActive: Boolean = CallActivityProbe.active(),
    ): AssistantOutputMethod? = savedMethod(prefs)?.takeUnless { it.usesCommunicationMode && isCallActive }

    /** True when [key] is one of the two media-phase preference keys. */
    fun isMediaActionKey(key: String?): Boolean =
        key == KEY_MEDIA_ON_LISTEN || key == KEY_MEDIA_ON_SPEAK

    /** Clamps a user-entered volume percent to the supported 0..100 range. */
    fun clampVolumePercent(percent: Int): Int = percent.coerceIn(0, 100)

    /** Converts a volume percent into the 0f..1f digital gain passed to `AudioTrack.setVolume`. */
    fun gainFraction(percent: Int): Float = clampVolumePercent(percent) / 100f

    /**
     * Returns the STREAM_MUSIC index a phase action must leave the media stream at while active.
     *
     * [MediaAction.MUTE] silences the stream at index 0; [MediaAction.DUCK] uses the near-zero duck
     * index. [MediaAction.PAUSE] maps to the same index only to be complete: the media policy never
     * ducks for it, also when nothing could be paused.
     */
    fun volumeTarget(action: MediaAction): Int = when (action) {
        MediaAction.MUTE -> 0
        MediaAction.DUCK, MediaAction.PAUSE -> AudioCapture.DUCK_VOLUME_INDEX
    }

    /**
     * Returns the ordered output candidates for [route] on this head unit.
     *
     * [AssistantOutputRoute.AUTO] keeps the existing capability-detected chain: on modern units
     * the BYD Voice stream (17) then the accessibility usage, and on Android 10 units the BYD
     * Navigation stream (14) then the navigation-guidance usage.
     * An explicit route is tried first, then the AUTO chain is appended as the honest degradation
     * path, so a firmware rejecting the preferred route still yields audible speech.
     */
    fun outputRouteCandidates(
        route: AssistantOutputRoute,
        legacyHeadUnit: Boolean,
    ): List<RouteCandidate> {
        val auto = listOf(
            RouteCandidate.Stream(SherpaTtsEngine.primaryStreamType(legacyHeadUnit)),
            RouteCandidate.Usage(SherpaTtsEngine.fallbackUsage(legacyHeadUnit)),
        )
        val preferred = when (route) {
            AssistantOutputRoute.AUTO -> emptyList()
            AssistantOutputRoute.VOICE -> listOf(RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS))
            AssistantOutputRoute.NAVIGATION -> listOf(RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI))
            AssistantOutputRoute.NOTIFICATION -> listOf(RouteCandidate.Usage(USAGE_NOTIFICATION_EVENT))
        }
        return (preferred + auto).distinct()
    }

    /**
     * Returns the order in which the engine tries to open a track: the [saved] method first, then
     * [outputRouteCandidates] with the usage candidates that resolve to the media stream moved to
     * the end. A BYD stream candidate keeps its place whatever the framework reports for it: some
     * cars play it with its own volume while it reads as media.
     */
    fun trackCandidates(
        route: AssistantOutputRoute,
        legacyHeadUnit: Boolean,
        saved: AssistantOutputMethod? = null,
    ): List<RouteCandidate> {
        val ownVolumeFirst = outputRouteCandidates(route, legacyHeadUnit)
            .sortedBy { it is RouteCandidate.Usage && streamTypeForCandidate(it) == STREAM_MUSIC }
        return (listOfNotNull(saved?.candidate) + ownVolumeFirst).distinct()
    }

    /**
     * Returns the stream type for earcons without a saved method, matching the assistant's selected
     * output route. With a saved method the beeps go through [MethodBeeper] instead.
     *
     * Earcons follow the spoken replies onto the BYD Voice/Navigation stream so they stay audible
     * while media is ducked, or onto the notification stream when that route is selected.
     */
    fun earconStreamType(route: AssistantOutputRoute, legacyHeadUnit: Boolean): Int = when (route) {
        AssistantOutputRoute.AUTO -> SherpaTtsEngine.primaryStreamType(legacyHeadUnit)
        AssistantOutputRoute.VOICE -> SherpaTtsEngine.BYD_STREAM_BTTS
        AssistantOutputRoute.NAVIGATION -> SherpaTtsEngine.BYD_STREAM_NAVI
        AssistantOutputRoute.NOTIFICATION -> STREAM_NOTIFICATION
    }

    /**
     * Returns the legacy volume stream assistant speech plays on for [route] without a saved
     * method: the first of [trackCandidates] ("first resolvable candidate wins").
     *
     * A `Stream` candidate resolves to its own stock id (0..10) or, for a BYD custom id (17/14),
     * through the same [AudioAttributes] the engine builds its track with; an unmapped custom id
     * resolves to STREAM_MUSIC, so the framework would let speech share the stream the media
     * policy lowers and callers keep the speak-phase volume guard active. A `Usage` candidate
     * resolves through the device's speech attributes with a pure AOSP-equivalent fallback, so
     * an explicit stock usage route (e.g. notifications, USAGE_NOTIFICATION_EVENT) reports its
     * own stream. Only the first candidate counts, although the engine falls back to the next ones
     * when it cannot be opened: this is a prediction used until the engine has opened a track (see
     * [SpeechStreamRecord], fed by [streamTypeForCandidate] with the candidate that was really
     * opened). Never null.
     */
    fun speechOutputStreamType(route: AssistantOutputRoute, legacyHeadUnit: Boolean): Int {
        val primary = trackCandidates(route, legacyHeadUnit).firstOrNull() ?: return STREAM_MUSIC
        return streamTypeForCandidate(primary)
    }

    /** Returns the legacy volume stream the framework maps a track opened for [candidate] to. */
    fun streamTypeForCandidate(candidate: RouteCandidate): Int = when (candidate) {
        is RouteCandidate.Stream -> legacyStreamForCandidate(candidate.streamType)
        is RouteCandidate.Usage -> deviceStreamForUsage(candidate.usage) ?: usageStreamType(candidate.usage)
    }

    private fun legacyStreamForCandidate(streamType: Int): Int {
        if (streamType in KNOWN_LEGACY_STREAMS) return streamType
        return runCatching {
            AudioAttributes.Builder().setLegacyStreamType(streamType).build().volumeControlStream
        }.getOrNull() ?: STREAM_MUSIC
    }

    private fun deviceStreamForUsage(usage: Int): Int? = runCatching {
        AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setUsage(usage)
            .build()
            .volumeControlStream
    }.getOrNull()

    // Pure fallback mirroring the base AOSP AudioAttributes.toLegacyStreamType mapping, used when
    // the device lookup cannot run (plain-JVM resolvers, framework mapping unavailable).
    private fun usageStreamType(usage: Int): Int = when (usage) {
        AudioAttributes.USAGE_NOTIFICATION,
        AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST,
        AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
        AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
        AudioAttributes.USAGE_NOTIFICATION_EVENT -> STREAM_NOTIFICATION
        AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY -> STREAM_ACCESSIBILITY
        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION -> STREAM_SYSTEM
        AudioAttributes.USAGE_VOICE_COMMUNICATION,
        AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING -> STREAM_VOICE_CALL
        AudioAttributes.USAGE_ALARM -> STREAM_ALARM
        AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> STREAM_RING
        else -> STREAM_MUSIC
    }
}

/** How playing media is treated while the assistant is in a listening or speaking phase. */
enum class MediaAction(val prefValue: String) {
    /** Lower the media stream to the near-zero duck index; playback continues. */
    DUCK("duck"),

    /** Silence the media stream at index 0; playback position keeps advancing. */
    MUTE("mute"),

    /** Pause the playing media session; resume only the session this app paused. */
    PAUSE("pause"),
    ;

    companion object {
        /** Resolves a persisted value; null or an unknown value fails closed to [DUCK]. */
        fun fromPref(value: String?): MediaAction =
            entries.firstOrNull { it.prefValue == value } ?: DUCK
    }
}

/** User-selectable output route for the assistant's voice and earcons. */
enum class AssistantOutputRoute(val prefValue: String) {
    /**
     * Capability-detected default: BYD Voice stream (17) then accessibility usage on modern units;
     * BYD Navigation stream (14) then navigation-guidance usage on Android 10 units.
     */
    AUTO("auto"),

    /** BYD custom stream 17, tied to the DiLink "Voice" volume slider. */
    VOICE("voice"),

    /** BYD navigation stream 14, tied to the navigation volume slider. */
    NAVIGATION("nav"),

    /**
     * Android notification-event usage (USAGE_NOTIFICATION_EVENT, 10) and notification stream for
     * earcons; an escape hatch for firmware that routes accessibility to media.
     */
    NOTIFICATION("notifications"),
    ;

    companion object {
        /** Resolves a persisted value; null or an unknown value falls back to [AUTO]. */
        fun fromPref(value: String?): AssistantOutputRoute =
            entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}

/** One candidate audio route for the TTS track: a legacy stream type or a speech usage. */
sealed class RouteCandidate {
    /** A legacy stream type routed through `AudioAttributes.setLegacyStreamType`. */
    data class Stream(val streamType: Int) : RouteCandidate()

    /** A speech usage route routed through `AudioAttributes.setUsage`. */
    data class Usage(val usage: Int) : RouteCandidate()
}
