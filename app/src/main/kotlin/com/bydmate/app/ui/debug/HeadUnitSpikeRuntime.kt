package com.bydmate.app.ui.debug

import android.content.Context
import android.media.AudioManager
import android.os.Process
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.signals.AudioActivityPort
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceAudioPrefs
import com.bydmate.app.voice.VoiceController
import com.bydmate.app.voice.VoiceEarcon

/**
 * Lazy holder of the spike's collaborators and probes for one screen view model.
 *
 * Everything is resolved on first use so constructing the view model on the main thread does
 * nothing but hold the application context and the Hilt entry point. Probes that read the audio
 * stack, decode speech or resolve singletons are always called from a background dispatcher
 * (W-25: H2 — nothing here runs on the main thread unless a caller calls it there).
 */
internal class HeadUnitSpikeRuntime(
    context: Context,
    private val entry: HeadUnitSpikeEntryPoint,
) {
    val appContext: Context = context.applicationContext
    val store: HeadUnitSpikeStore by lazy { HeadUnitSpikeStore.open(appContext) }
    val audioManager: AudioManager by lazy {
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val audioProbe: HeadUnitSpikeAudioProbe by lazy { HeadUnitSpikeAudioProbe(audioManager, Process.myUid()) }
    val micProbe: HeadUnitSpikeMicProbe by lazy { HeadUnitSpikeMicProbe() }
    val clockProbe: HeadUnitSpikeClockProbe by lazy { HeadUnitSpikeClockProbe(appContext) }
    val callProbe: HeadUnitSpikeCallProbe by lazy { HeadUnitSpikeCallProbe(appContext) }
    val bluetoothProbe: HeadUnitSpikeBluetoothProbe by lazy { HeadUnitSpikeBluetoothProbe(appContext) }
    val speechProbe: HeadUnitSpikeSpeechProbe by lazy { HeadUnitSpikeSpeechProbe(this) }

    val entryPoint: HeadUnitSpikeEntryPoint get() = entry
    val ttsEngine: TtsEngine by lazy { entry.ttsEngine() }
    val continuousAsr: ContinuousAsr by lazy { entry.continuousAsr() }
    val tripRecorder: TripRecorder by lazy { entry.tripRecorder() }
    val pbapContactsSource: PbapContactsSource by lazy { entry.pbapContactsSource() }
    val carSignalsFeed: CarSignalsFeed by lazy { entry.carSignalsFeed() }
    val ignitionSource: IgnitionSource by lazy { entry.ignitionSource() }
    val audioActivityPort: AudioActivityPort by lazy { entry.audioActivityPort() }
    val callStatePort: CallStatePort by lazy { entry.callStatePort() }
    val linkCallState: LinkCallStateSource by lazy { entry.linkCallStateSource() }
    val linkClient: LinkClient by lazy { entry.linkClient() }
    val callControl: CallControlService by lazy { entry.callControlService() }
    val stage: Stage by lazy { entry.stage() }
    val voiceController: VoiceController by lazy { entry.voiceController() }
    val assistantSettings: AssistantSettings by lazy { entry.assistantSettings() }
    val voiceEarcon: VoiceEarcon by lazy { entry.voiceEarcon() }
    val voicePrefs by lazy {
        appContext.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    }
}
