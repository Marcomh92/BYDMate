package com.bydmate.app.voice

import android.media.AudioAttributes

/**
 * One way of playing assistant speech that the in-car output check offers for [route]. The one the
 * driver heard at the channel's own volume is saved per route and used for all speech and beeps.
 */
enum class AssistantOutputMethod(
    val prefValue: String,
    val route: AssistantOutputRoute,
    val candidate: RouteCandidate,
    /** The firmware voice mode ([AutoVoiceDuck]) is on around the speech. */
    val usesVoiceMode: Boolean = false,
    /** Communication mode with the built-in speaker while sound plays ([CommunicationSpeechMode]). */
    val usesCommunicationMode: Boolean = false,
    /** Transient audio focus with the channel's own attributes while sound plays ([SpeechAudioFocus]). */
    val usesFocus: Boolean = false,
) {
    STREAM_17("stream_17", AssistantOutputRoute.VOICE, RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS)),
    FOCUS_STREAM_17(
        "focus_stream_17",
        AssistantOutputRoute.VOICE,
        RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
        usesFocus = true,
    ),
    ASSISTANT_USAGE(
        "usage_assistant",
        AssistantOutputRoute.VOICE,
        RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANT),
    ),
    ACCESSIBILITY_USAGE(
        "usage_accessibility",
        AssistantOutputRoute.VOICE,
        RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY),
    ),
    CALL_USAGE(
        "usage_voice_communication",
        AssistantOutputRoute.VOICE,
        RouteCandidate.Usage(AudioAttributes.USAGE_VOICE_COMMUNICATION),
    ),
    CALL_USAGE_SPEAKER(
        "communication_speaker",
        AssistantOutputRoute.VOICE,
        RouteCandidate.Usage(AudioAttributes.USAGE_VOICE_COMMUNICATION),
        usesCommunicationMode = true,
    ),
    // Bluetooth call volume; only offered where the stream exists.
    STREAM_6("stream_6", AssistantOutputRoute.VOICE, RouteCandidate.Stream(6)),
    // Last of its channel: the output check plays it after every method without the voice mode.
    VOICE_MODE_STREAM_17(
        "voice_mode_17",
        AssistantOutputRoute.VOICE,
        RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_BTTS),
        usesVoiceMode = true,
    ),
    STREAM_14("stream_14", AssistantOutputRoute.NAVIGATION, RouteCandidate.Stream(SherpaTtsEngine.BYD_STREAM_NAVI)),
    STREAM_15("stream_15", AssistantOutputRoute.NAVIGATION, RouteCandidate.Stream(15)),
    FOCUS_STREAM_15("focus_stream_15", AssistantOutputRoute.NAVIGATION, RouteCandidate.Stream(15), usesFocus = true),
    NAVIGATION_USAGE(
        "usage_navigation",
        AssistantOutputRoute.NAVIGATION,
        RouteCandidate.Usage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
    ),
    NOTIFICATION_EVENT_USAGE(
        "usage_notification_event",
        AssistantOutputRoute.NOTIFICATION,
        RouteCandidate.Usage(AudioAttributes.USAGE_NOTIFICATION_EVENT),
    ),
    NOTIFICATION_USAGE(
        "usage_notification",
        AssistantOutputRoute.NOTIFICATION,
        RouteCandidate.Usage(AudioAttributes.USAGE_NOTIFICATION),
    ),
    ;

    companion object {
        /** The methods offered for [route] in check order; empty for [AssistantOutputRoute.AUTO]. */
        fun forRoute(route: AssistantOutputRoute): List<AssistantOutputMethod> = entries.filter { it.route == route }
    }
}
