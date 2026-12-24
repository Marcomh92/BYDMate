package com.bydmate.app.ui.debug

import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.TtsEngine
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Bridges the singleton voice, trip and PBAP collaborators into the debug-only head-unit spike
 * (plan Section 6.2 P8-S2).
 *
 * [HeadUnitSpikeViewModel] deliberately carries no `@HiltViewModel` annotation: that would bind the
 * debug-only class into the release `ViewModelComponent` regardless of `BuildConfig.DEBUG`. The
 * screen instead reads its collaborators through this entry point and builds the view model with a
 * plain factory, so the whole spike stays behind the `BuildConfig.DEBUG` gate.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface HeadUnitSpikeEntryPoint {
    fun ttsEngine(): TtsEngine
    fun continuousAsr(): ContinuousAsr
    fun tripRecorder(): TripRecorder
    fun pbapContactsSource(): PbapContactsSource
}
