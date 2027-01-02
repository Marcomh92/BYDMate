package com.bydmate.app.diagnostics

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.RequiresApi
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.service.TrackingService
import com.bydmate.app.voice.AutoVoiceDuck
import com.bydmate.app.voice.VoiceAudioPrefs
import java.util.concurrent.Executor

/**
 * One group of readings the monitor samples; [read] may throw. A [isBrief] source can change and
 * change back within a second, so it is read more often and must be cheap.
 */
internal class AudioMonitorSource(
    val name: String,
    val isBrief: Boolean = false,
    val read: () -> List<Pair<String, Any?>>,
)

/**
 * The names of this head unit and of the devices paired with it, which are often a person's name.
 * Empty when Bluetooth is absent; throws when the permission is missing.
 */
@SuppressLint("MissingPermission") // targetSdk 29: the manifest's BLUETOOTH covers it, the caller fails soft
internal fun bluetoothNames(context: Context): List<String> {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
    return listOfNotNull(adapter.name) + adapter.bondedDevices.orEmpty().mapNotNull { it.name }
}

/** The car as the audio monitor sees it; the seam that keeps the sampler testable on the JVM. */
internal interface AudioMonitorSystem {
    val sources: List<AudioMonitorSource>

    /**
     * Reports the changes the platform announces, under the name of the source they belong to,
     * until the returned handle is closed.
     */
    fun observe(onChange: (String, List<Pair<String, Any?>>) -> Unit): AutoCloseable
}

/** [AudioMonitorSystem] over the framework's audio, media session, call and vehicle state. */
@Suppress("TooManyFunctions") // one reader per source plus the platform callbacks
internal class AndroidAudioMonitorSystem(private val context: Context) : AudioMonitorSystem {

    private val audio by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    override val sources: List<AudioMonitorSource> = listOf(
        AudioMonitorSource(MODE, isBrief = true) { listOf(MODE to audio.mode) },
        AudioMonitorSource(ROUTE, read = ::route),
        AudioMonitorSource("ringer") { listOf("ringer" to audio.ringerMode) },
        AudioMonitorSource(AudioMonitorVolumeWatch.STREAMS, read = ::streams),
        AudioMonitorSource("music") { listOf("active" to audio.isMusicActive) },
        AudioMonitorSource(PLAYBACK) { playback(audio.activePlaybackConfigurations) },
        AudioMonitorSource(RECORDING) { recording(audio.activeRecordingConfigurations) },
        AudioMonitorSource(OUTPUTS, read = ::outputs),
        AudioMonitorSource("sessions", read = ::sessions),
        AudioMonitorSource("call", isBrief = true, read = ::call),
        AudioMonitorSource("car", read = ::car),
        AudioMonitorSource("output", read = ::outputSettings),
        AudioMonitorSource("voice_mode", read = ::voiceMode),
    )

    private val voicePreferences by lazy {
        context.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun observe(onChange: (String, List<Pair<String, Any?>>) -> Unit): AutoCloseable {
        val thread = HandlerThread("audio-monitor").apply { start() }
        val handler = Handler(thread.looper)
        val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                runCatching { onChange(PLAYBACK, playback(configs)) }
            }
        }
        val recordingCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                runCatching { onChange(RECORDING, recording(configs)) }
            }
        }
        val deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                runCatching { onChange(OUTPUTS, outputs()) }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                runCatching { onChange(OUTPUTS, outputs()) }
            }
        }
        // Each registration stands alone: a firmware that refuses one keeps the others.
        runCatching { audio.registerAudioPlaybackCallback(playbackCallback, handler) }
        runCatching { audio.registerAudioRecordingCallback(recordingCallback, handler) }
        runCatching { audio.registerAudioDeviceCallback(deviceCallback, handler) }
        val removeReceiver = registerAudioBroadcasts(context, handler, onChange)
        val removeListeners = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            addModeListeners({ handler.post(it) }, onChange)
        } else {
            {}
        }
        return AutoCloseable {
            runCatching { audio.unregisterAudioPlaybackCallback(playbackCallback) }
            runCatching { audio.unregisterAudioRecordingCallback(recordingCallback) }
            runCatching { audio.unregisterAudioDeviceCallback(deviceCallback) }
            removeReceiver()
            removeListeners()
            thread.quitSafely()
        }
    }

    /** Adds the mode and communication device listeners; returns what removes them. */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun addModeListeners(
        executor: Executor,
        onChange: (String, List<Pair<String, Any?>>) -> Unit,
    ): () -> Unit {
        val modeListener = AudioManager.OnModeChangedListener { mode ->
            runCatching { onChange(MODE, listOf(MODE to mode)) }
        }
        val deviceListener = AudioManager.OnCommunicationDeviceChangedListener {
            runCatching { onChange(ROUTE, route()) }
        }
        runCatching { audio.addOnModeChangedListener(executor, modeListener) }
        runCatching { audio.addOnCommunicationDeviceChangedListener(executor, deviceListener) }
        return {
            runCatching { audio.removeOnModeChangedListener(modeListener) }
            runCatching { audio.removeOnCommunicationDeviceChangedListener(deviceListener) }
        }
    }

    @Suppress("DEPRECATION") // the speakerphone and SCO flags are what a head unit still routes by
    private fun route(): List<Pair<String, Any?>> {
        val flags = listOf("speaker" to audio.isSpeakerphoneOn, "sco" to audio.isBluetoothScoOn)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return flags
        return flags + ("comm_device" to device(audio.communicationDevice))
    }

    private fun streams(): List<Pair<String, Any?>> = (0..LAST_STREAM).mapNotNull { stream ->
        runCatching {
            val max = audio.getStreamMaxVolume(stream)
            if (max <= 0) return@runCatching null
            val muted = if (audio.isStreamMute(stream)) "/muted" else ""
            "s$stream" to "${audio.getStreamVolume(stream)}/$max$muted"
        }.getOrNull()
    }

    // Sorted: the framework does not keep the order, and a shuffle is not a change.
    private fun playback(configs: List<AudioPlaybackConfiguration>): List<Pair<String, Any?>> {
        val players = configs.map { config ->
            val attributes: AudioAttributes = config.audioAttributes
            val routed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "/device:${device(config.audioDeviceInfo)}"
            } else {
                ""
            }
            "usage:${attributes.usage}/content:${attributes.contentType}/flags:${attributes.flags}$routed"
        }
        return listOf("players" to players.sorted())
    }

    private fun recording(configs: List<AudioRecordingConfiguration>): List<Pair<String, Any?>> {
        val recorders = configs.map {
            "source:${it.clientAudioSource}/device:${device(it.audioDevice)}/silenced:${it.isClientSilenced}"
        }
        return listOf("recorders" to recorders.sorted())
    }

    // Type and id only: a Bluetooth device's product name is the name of somebody's phone.
    private fun device(info: AudioDeviceInfo?): String = if (info == null) "none" else "${info.type}.${info.id}"

    private fun outputs(): List<Pair<String, Any?>> =
        listOf("devices" to audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map(::device).sorted())

    private fun sessions(): List<Pair<String, Any?>> {
        val sessions = MediaSessionListenerService.activeControllers(context)
            .map { "${it.packageName}:${it.playbackState?.state}" }
        return listOf("sessions" to sessions)
    }

    private fun call(): List<Pair<String, Any?>> {
        val phase = when {
            CallActivityProbe.inCall() -> PHASE_ACTIVE
            CallActivityProbe.active() -> PHASE_RINGING
            else -> PHASE_IDLE
        }
        return listOf(PHASE to phase)
    }

    private fun car(): List<Pair<String, Any?>> {
        val data = TrackingService.lastData.value
        return listOf(GEAR to data?.gear, "speed" to data?.speed)
    }

    // How the assistant is set to be heard: a change made while driving shows as one.
    private fun outputSettings(): List<Pair<String, Any?>> = listOf(
        "route" to VoiceAudioPrefs.outputRoute(voicePreferences).prefValue,
        "saved" to VoiceAudioPrefs.savedMethod(voicePreferences)?.prefValue,
        "usable" to VoiceAudioPrefs.usableMethod(voicePreferences)?.prefValue,
        "on_listen" to VoiceAudioPrefs.mediaOnListen(voicePreferences).prefValue,
        "on_speak" to VoiceAudioPrefs.mediaOnSpeak(voicePreferences).prefValue,
        "volume" to VoiceAudioPrefs.volumePercent(voicePreferences),
    )

    private fun voiceMode(): List<Pair<String, Any?>> = listOf(
        "marker" to voicePreferences.getBoolean(AutoVoiceDuck.KEY_MARKER, false),
        "maybe_on" to voicePreferences.all[AutoVoiceDuck.KEY_MAYBE_ON],
        "last" to voicePreferences.getString(AutoVoiceDuck.KEY_LAST, null),
    )

    companion object {
        // Names the sampler reacts to.
        const val MODE = "mode"
        const val PHASE = "phase"
        const val GEAR = "gear"
        const val PHASE_IDLE = "idle"
        const val PHASE_RINGING = "ringing"
        const val PHASE_ACTIVE = "active"

        private const val ROUTE = "route"
        private const val PLAYBACK = "playback"
        private const val RECORDING = "recording"
        private const val OUTPUTS = "outputs"
        // The highest BYD custom stream seen in public logs is 17.
        private const val LAST_STREAM = 20
    }
}
