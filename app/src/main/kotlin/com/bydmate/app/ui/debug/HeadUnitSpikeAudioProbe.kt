package com.bydmate.app.ui.debug

import android.media.AudioAttributes
import android.media.AudioManager

/**
 * Reads the AudioManager state and the active playback configurations for checks 1, 3, 4, 12,
 * 13, 16 and 18.
 *
 * Every call is wrapped so a vendor AudioManager that refuses a query reports an error instead
 * of taking the spike screen down.
 */
internal class HeadUnitSpikeAudioProbe(
    private val audioManager: AudioManager,
    private val ownUid: Int,
) {

    /** Snapshot of the audio mode, ringer mode, flags and stream volumes. */
    fun read(): SpikeAudioState = SpikeAudioState(
        mode = runCatching { audioManager.mode }.getOrDefault(-1),
        ringerMode = runCatching { audioManager.ringerMode }.getOrDefault(-1),
        isMusicActive = runCatching { audioManager.isMusicActive }.getOrDefault(false),
        isBluetoothScoOn = runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false),
        isSpeakerphoneOn = runCatching { audioManager.isSpeakerphoneOn }.getOrDefault(false),
        musicVolume = streamVolume(AudioManager.STREAM_MUSIC).first,
        musicVolumeMax = streamVolume(AudioManager.STREAM_MUSIC).second,
        voiceCallVolume = streamVolume(AudioManager.STREAM_VOICE_CALL).first,
        voiceCallVolumeMax = streamVolume(AudioManager.STREAM_VOICE_CALL).second,
        ringVolume = streamVolume(AudioManager.STREAM_RING).first,
        ringVolumeMax = streamVolume(AudioManager.STREAM_RING).second,
    )

    /**
     * The active playback configurations sorted with own-UID entries first, paired with a failure
     * reason when the head unit refuses `getActivePlaybackConfigurations()`.
     *
     * `getClientUid()`, `getPlayerType()`, `getAudioSessionId()` and `isActive()` on
     * `AudioPlaybackConfiguration` are hidden `@SystemApi` members absent from the public SDK
     * stubs, so they are read by reflection; a head unit that blocks them reports -1 / false.
     */
    fun readConfigs(): Pair<List<SpikePlaybackConfig>, String?> = runCatching {
        audioManager.activePlaybackConfigurations.orEmpty().map { config ->
            val attributes = config.audioAttributes
            val usage = attributes.usage
            val clientUid = hiddenInt(config, "getClientUid")
            SpikePlaybackConfig(
                clientUid = clientUid,
                isOwnUid = clientUid == ownUid,
                playerType = hiddenInt(config, "getPlayerType"),
                usage = usage,
                usageName = usageName(usage),
                contentType = attributes.contentType,
                audioSessionId = hiddenInt(config, "getAudioSessionId"),
                isActive = hiddenBoolean(config, "isActive"),
            )
        }.sortedWith(compareBy({ !it.isOwnUid }, { it.usage }, { it.audioSessionId }))
    }.fold(
        onSuccess = { it to null },
        onFailure = { error ->
            emptyList<SpikePlaybackConfig>() to "${error.javaClass.simpleName}: ${error.message}"
        },
    )

    /**
     * Check 3 verdict over a playback sample taken while the navigator speaks (D-2): pass when an
     * active navigation-guidance configuration from another UID is present, fail when another
     * app's active playback is present but none is marked navigation guidance, and couldn't
     * measure when no foreign active playback or no readable configuration was seen.
     */
    fun evaluateGuidanceSample(
        configs: List<SpikePlaybackConfig>,
        configsReadable: Boolean,
        sampleMs: Long,
        sampleError: String? = null,
    ): SpikeProbeReport {
        val activeGuidance = configs.filter { it.isNavigationGuidance && !it.isOwnUid && it.isActive }
        val activeForeign = configs.filter { it.isActive && !it.isOwnUid }
        val verdict = when {
            !configsReadable -> SpikeVerdict.CANNOT_MEASURE
            activeGuidance.isNotEmpty() -> SpikeVerdict.PASS
            activeForeign.isNotEmpty() -> SpikeVerdict.FAIL
            else -> SpikeVerdict.CANNOT_MEASURE
        }
        val reason = when (verdict) {
            SpikeVerdict.PASS -> "active navigation-guidance configuration from another UID seen"
            SpikeVerdict.FAIL -> "another player was active but no active configuration carried navigation-guidance usage"
            SpikeVerdict.CANNOT_MEASURE -> if (!configsReadable) {
                "playback configurations unreadable (${sampleError ?: "error"})"
            } else {
                "no active playback from another player seen (was a prompt playing?)"
            }
        }
        val value = "durationMs=$sampleMs reason=$reason configs=[${configs.joinToString(" ; ") { it.short() }}]"
        return SpikeProbeReport(value, verdict)
    }

    private fun hiddenInt(target: Any, name: String): Int =
        runCatching { target.javaClass.getMethod(name).invoke(target) as Int }.getOrDefault(-1)

    private fun hiddenBoolean(target: Any, name: String): Boolean =
        runCatching { target.javaClass.getMethod(name).invoke(target) as Boolean }.getOrDefault(false)

    /**
     * Readable usage name for the Section 11 record. `AudioAttributes.usageToString` is hidden
     * too: reflection is tried first, then a table of the usages a playback configuration can
     * carry, so the report stays readable when reflection is blocked.
     */
    private fun usageName(usage: Int): String {
        val reflected = runCatching {
            AudioAttributes::class.java
                .getMethod("usageToString", Int::class.javaPrimitiveType)
                .invoke(null, usage) as? String
        }.getOrNull()
        return reflected?.takeIf { it.isNotBlank() } ?: USAGE_NAMES[usage] ?: "USAGE_$usage"
    }

    private fun streamVolume(stream: Int): Pair<Int, Int> = runCatching {
        audioManager.getStreamVolume(stream) to audioManager.getStreamMaxVolume(stream)
    }.getOrDefault(-1 to -1)

    private companion object {
        val USAGE_NAMES: Map<Int, String> = mapOf(
            AudioAttributes.USAGE_UNKNOWN to "USAGE_UNKNOWN",
            AudioAttributes.USAGE_MEDIA to "USAGE_MEDIA",
            AudioAttributes.USAGE_VOICE_COMMUNICATION to "USAGE_VOICE_COMMUNICATION",
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING to "USAGE_VOICE_COMMUNICATION_SIGNALLING",
            AudioAttributes.USAGE_ALARM to "USAGE_ALARM",
            AudioAttributes.USAGE_NOTIFICATION to "USAGE_NOTIFICATION",
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE to "USAGE_NOTIFICATION_RINGTONE",
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST to "USAGE_NOTIFICATION_COMMUNICATION_REQUEST",
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT to "USAGE_NOTIFICATION_COMMUNICATION_INSTANT",
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED to "USAGE_NOTIFICATION_COMMUNICATION_DELAYED",
            AudioAttributes.USAGE_NOTIFICATION_EVENT to "USAGE_NOTIFICATION_EVENT",
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY to "USAGE_ASSISTANCE_ACCESSIBILITY",
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE",
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION to "USAGE_ASSISTANCE_SONIFICATION",
            AudioAttributes.USAGE_GAME to "USAGE_GAME",
            AudioAttributes.USAGE_ASSISTANT to "USAGE_ASSISTANT",
        )
    }
}
