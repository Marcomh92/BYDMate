package com.bydmate.app.ui.debug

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
import com.bydmate.app.voice.VoiceController
import com.bydmate.app.voice.VoiceEarcon
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Bridges the singleton voice, trip, call, link and PBAP collaborators into the debug-only
 * head-unit spike (plan Section 6.2 P8-S2 and W-25).
 *
 * [HeadUnitSpikeViewModel] deliberately carries no `@HiltViewModel` annotation: that would bind the
 * debug-only class into the release `ViewModelComponent` regardless of `BuildConfig.DEBUG`. The
 * screen instead reads its collaborators through this entry point and builds the view model with a
 * plain factory, so the whole spike stays behind the `BuildConfig.DEBUG` gate.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // Hilt entry point: one accessor per singleton the debug spike needs
interface HeadUnitSpikeEntryPoint {
    fun ttsEngine(): TtsEngine
    fun continuousAsr(): ContinuousAsr
    fun tripRecorder(): TripRecorder
    fun pbapContactsSource(): PbapContactsSource

    // Car signals and power state: checks 5 and 10 (park/off sequence, READY, gear, belt).
    fun carSignalsFeed(): CarSignalsFeed
    fun ignitionSource(): IgnitionSource

    // Calls and audio activity: checks 3, 12, 13, 15, 17 and 18.
    fun audioActivityPort(): AudioActivityPort
    fun callStatePort(): CallStatePort
    fun linkCallStateSource(): LinkCallStateSource
    fun linkClient(): LinkClient
    fun callControlService(): CallControlService
    fun stage(): Stage
    fun voiceController(): VoiceController
    fun assistantSettings(): AssistantSettings

    // Earcon on the BYD stream: check 19.
    fun voiceEarcon(): VoiceEarcon
}
