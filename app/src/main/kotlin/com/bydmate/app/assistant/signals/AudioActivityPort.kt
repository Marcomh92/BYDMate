package com.bydmate.app.assistant.signals

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Process
import com.bydmate.app.BuildConfig

/**
 * Debug-build hook that lets the bench fake a navigation guidance prompt (W-01, D-2).
 *
 * [AndroidAudioActivityPort] consults this seam only when `BuildConfig.DEBUG` is true, so a
 * release build ignores it and nothing in `app/src/main` installs an override. In debug builds
 * the startup provider declared in the debug manifest (`BenchVoiceInstaller`) installs a
 * predicate that is true while the bench's `navPromptMs` window runs.
 */
object DebugAudioActivitySeam {
    /** Whether a fake navigation prompt is playing, or null to read the real AudioManager. */
    @Volatile
    var navigationPromptPlaying: (() -> Boolean)? = null
}

/**
 * Navigation guidance prompt activity sampled for the navigation hold (D-2, Section 4.8.3):
 * [playing] is the raw "a prompt is playing right now" state. The 1 s tail after a prompt
 * belongs to [com.bydmate.app.assistant.initiative.InitiativeEngine].
 */
data class NavigationPromptSignal(val playing: Boolean = false)

/**
 * Audio activity the initiative hold rules read (Section 4.8.3): navigation prompt playback and
 * the call audio mode. Provided by `AssistantV3InitiativeModule`.
 */
interface AudioActivityPort {
    /**
     * True while navigation guidance prompt audio is playing right now. This is prompt playback
     * only: a navigator that merely has an active route does not hold speech (D-2).
     */
    fun isNavigationGuidancePlaying(): Boolean

    /**
     * True while a navigation guidance prompt is playing right now. Kept as an alias of
     * [isNavigationGuidancePlaying] for existing implementations.
     */
    fun isNavigationPromptPlaying(): Boolean = isNavigationGuidancePlaying()

    /** [isNavigationPromptPlaying] as the value the initiative wiring reads. */
    fun navigationPromptSignal(): NavigationPromptSignal =
        NavigationPromptSignal(playing = isNavigationPromptPlaying())

    /** True while the audio mode is ringtone, in call or in communication (Section 4.7.4). */
    fun isCallAudioMode(): Boolean

    /** Current [AudioManager.getMode], or null when AudioManager is unavailable. */
    fun audioMode(): Int? = null
}

/**
 * [AudioActivityPort] backed by `AudioManager.getActivePlaybackConfigurations()` and
 * `AudioManager.getMode` (Section 4.8.3).
 *
 * Every configuration the manager lists with usage
 * [AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE] counts: an ordinary app gets active
 * players only, anonymised, so neither a playing state nor the owner can be read from an entry.
 * The assistant's own voice can use that usage too, so nothing counts while [ownSpeechPlaying];
 * an entry is also skipped when the platform does name this app ([ownUid], [ownAudioSessionIds],
 * read by reflection like `HeadUnitSpikeAudioProbe`). There is no route-wide navigator fallback
 * (D-2): when the car cannot report prompt playback, no navigation hold applies. In debug builds
 * [DebugAudioActivitySeam] can supply a prompt predicate before the AudioManager is consulted
 * (bench `navPromptMs`, W-01); release builds ignore the seam.
 */
class AndroidAudioActivityPort(
    context: Context,
    private val ownUid: Int = Process.myUid(),
    private val ownAudioSessionIds: () -> Set<Int> = { emptySet() },
    private val ownSpeechPlaying: () -> Boolean = { false },
) : AudioActivityPort {
    private val audioManager: AudioManager? =
        runCatching { context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
            .getOrNull()

    override fun isNavigationGuidancePlaying(): Boolean = hasActiveGuidancePlayback()

    override fun isNavigationPromptPlaying(): Boolean = hasActiveGuidancePlayback()

    private fun hasActiveGuidancePlayback(): Boolean {
        if (BuildConfig.DEBUG && DebugAudioActivitySeam.navigationPromptPlaying?.invoke() == true) return true
        if (ownSpeechPlaying()) return false
        val manager = audioManager ?: return false
        val configs = runCatching { manager.activePlaybackConfigurations }.getOrNull() ?: return false
        val excludedSessions = ownAudioSessionIds()
        return configs.any { config ->
            val usage = runCatching { config.audioAttributes.usage }.getOrNull()
            usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE &&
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
}
