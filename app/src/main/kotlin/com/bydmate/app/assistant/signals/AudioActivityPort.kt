package com.bydmate.app.assistant.signals

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Process
import com.bydmate.app.navdata.NavGuidanceHub

/**
 * Audio activity the initiative hold rules read (Section 4.8.3): navigation guidance playing and
 * the call audio mode. Provided by `AssistantV3InitiativeModule`.
 */
interface AudioActivityPort {
    /** True while navigation guidance audio is playing (or the navigator reports active guidance). */
    fun isNavigationGuidancePlaying(): Boolean

    /**
     * True while a navigation guidance prompt is playing right now, a narrower signal than
     * [isNavigationGuidancePlaying] without the route-wide navigator-active fallback. Used after
     * the navigation hold cap. Defaults to [isNavigationGuidancePlaying] for existing fakes.
     */
    fun isNavigationPromptPlaying(): Boolean = isNavigationGuidancePlaying()

    /** True while the audio mode is ringtone, in call or in communication (Section 4.7.4). */
    fun isCallAudioMode(): Boolean

    /** Current [AudioManager.getMode], or null when AudioManager is unavailable. */
    fun audioMode(): Int? = null
}

/**
 * [AudioActivityPort] backed by `AudioManager.getActivePlaybackConfigurations()` and
 * `AudioManager.getMode` (Section 4.8.3).
 *
 * An active playback configuration with usage [AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE]
 * counts unless it belongs to this app (UID [ownUid] or one of [ownAudioSessionIds]); the hidden
 * `AudioPlaybackConfiguration` members are read by reflection, the same way
 * `HeadUnitSpikeAudioProbe` does. [navFallbackActive] (`NavGuidanceHub.isActiveNow`) is the second
 * signal until P8-S2 confirms the playback check.
 */
class AndroidAudioActivityPort(
    context: Context,
    private val ownUid: Int = Process.myUid(),
    private val ownAudioSessionIds: () -> Set<Int> = { emptySet() },
    private val navFallbackActive: () -> Boolean = { NavGuidanceHub.isActiveNow() },
) : AudioActivityPort {
    private val audioManager: AudioManager? =
        runCatching { context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
            .getOrNull()

    override fun isNavigationGuidancePlaying(): Boolean =
        hasActiveGuidancePlayback() || navFallbackActive()

    override fun isNavigationPromptPlaying(): Boolean = hasActiveGuidancePlayback()

    private fun hasActiveGuidancePlayback(): Boolean {
        val manager = audioManager ?: return false
        val configs = runCatching { manager.activePlaybackConfigurations }.getOrNull() ?: return false
        val excludedSessions = ownAudioSessionIds()
        return configs.any { config ->
            val usage = runCatching { config.audioAttributes.usage }.getOrNull()
            usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE &&
                hiddenBoolean(config, "isActive") &&
                hiddenInt(config, "getClientUid", -1) != ownUid &&
                hiddenInt(config, "getAudioSessionId", -1) !in excludedSessions
        }
    }

    override fun isCallAudioMode(): Boolean {
        val mode = audioMode() ?: return false
        return mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }

    override fun audioMode(): Int? = runCatching { audioManager?.mode }.getOrNull()

    private fun hiddenInt(target: Any, name: String, fallback: Int): Int =
        runCatching { target.javaClass.getMethod(name).invoke(target) as Int }.getOrDefault(fallback)

    private fun hiddenBoolean(target: Any, name: String): Boolean =
        runCatching { target.javaClass.getMethod(name).invoke(target) as Boolean }.getOrDefault(false)
}
