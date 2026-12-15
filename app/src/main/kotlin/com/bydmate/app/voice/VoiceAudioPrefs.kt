package com.bydmate.app.voice

import android.content.SharedPreferences

/**
 * Keys and pure resolvers for the assistant's audio output and media handling.
 *
 * All preferences live in the existing `"voice"` SharedPreferences file (ADR-012); no Room schema
 * is involved. Unknown persisted values fail closed to the safe defaults documented per property,
 * including values stored under the wrong preference type.
 */
object VoiceAudioPrefs {

    const val PREFS_NAME = "voice"
    const val KEY_ASSISTANT_VOLUME = "assistant_volume"
    const val KEY_ASSISTANT_OUTPUT_ROUTE = "assistant_output_route"
    const val KEY_MEDIA_ON_LISTEN = "media_on_listen"
    const val KEY_MEDIA_ON_SPEAK = "media_on_speak"

    /** Assistant output gain in percent of the chosen stream's volume; 100% leaves it untouched. */
    const val DEFAULT_ASSISTANT_VOLUME = 100

    /** What happens to playing media while the assistant is listening or speaking. */
    val DEFAULT_MEDIA_ACTION = MediaAction.DUCK

    /** Auto keeps the capability-detected BYD stream route as the primary output. */
    val DEFAULT_OUTPUT_ROUTE = AssistantOutputRoute.AUTO

    // Android's STREAM_NOTIFICATION is 5 and USAGE_NOTIFICATION_EVENT is 10; kept as literals so
    // the pure resolvers stay callable on the JVM without the Android framework stubs.
    private const val STREAM_NOTIFICATION = 5
    private const val USAGE_NOTIFICATION_EVENT = 10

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
     * [MediaAction.MUTE] silences the stream at index 0; [MediaAction.DUCK] and the duck fallback
     * of a failed [MediaAction.PAUSE] use the existing near-zero duck index.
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
     * Returns the stream type for earcons, matching the assistant's selected output route.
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
