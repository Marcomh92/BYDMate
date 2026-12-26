package com.bydmate.app.bench

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.signals.AudioActivityPort
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.phonelink.AndroidLinkBluetooth
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkConnectionManager
import com.bydmate.app.phonelink.LinkDebugOptions
import com.bydmate.app.phonelink.LinkPairingManager
import com.bydmate.app.phonelink.LinkPushBus
import com.bydmate.app.voice.VoiceController
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Debug-only access to the app's production singletons for the bench mode (W-01).
 *
 * The whole `bench` package lives in `app/src/debug`, so neither this entry point nor its users
 * can reach a release APK. The method names must match the binding types in the Hilt graph:
 * `provideLinkBluetooth` returns [AndroidLinkBluetooth].
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface BenchEntryPoint {
    fun carSignalsFeed(): CarSignalsFeed
    fun ignitionSource(): IgnitionSource
    fun initiativeEngine(): InitiativeEngine
    fun linkPairingManager(): LinkPairingManager
    fun linkConnectionManager(): LinkConnectionManager
    fun linkClient(): LinkClient
    fun linkDebugOptions(): LinkDebugOptions
    fun linkBluetooth(): AndroidLinkBluetooth
    fun assistantSettings(): AssistantSettings
    fun linkPushBus(): LinkPushBus
    fun callStatePort(): CallStatePort
    fun audioActivityPort(): AudioActivityPort
    fun stage(): Stage
    fun voiceController(): VoiceController
    fun settingsRepository(): SettingsRepository
}
