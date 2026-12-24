@file:Suppress("LongParameterList") // Hilt factories take every collaborator of the bound class

package com.bydmate.app.di

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import com.bydmate.app.BuildConfig
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.phonelink.AndroidLinkBluetooth
import com.bydmate.app.phonelink.BtChannelArbiter
import com.bydmate.app.phonelink.FakePhoneSource
import com.bydmate.app.phonelink.LinkBackendRouter
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkCapabilitiesStore
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkConnectionManager
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkDebugOptions
import com.bydmate.app.phonelink.LinkFirstExchange
import com.bydmate.app.phonelink.LinkKeyStore
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkPairingManager
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.LinkPowerSignal
import com.bydmate.app.phonelink.LinkPushBus
import com.bydmate.app.phonelink.LinkRpc
import com.bydmate.app.phonelink.LinkTrace
import com.bydmate.app.phonelink.LinkTransportFactory
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.LinkText
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * Hilt wiring for the phone link layer (`phonelink/`, plan section 4.3).
 *
 * The link is a singleton graph owned by the application: the connection manager, the client and
 * the link sources live for the whole process. [startLinkConnectionManager] is started from
 * `BYDMateApp.onCreate`.
 */
@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // one @Provides per phone link graph node
object PhoneLinkModule {

    /** Application scope of the phone link coroutines. */
    @Provides
    @Singleton
    @Named("phonelink")
    fun providePhoneLinkScope(@Named("io") io: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + io)

    /** Private preferences of the pairing record; never backed up (`phonelink_secure`). */
    @Provides
    @Singleton
    @Named("phonelinkSecure")
    fun providePhoneLinkSecurePrefs(@ApplicationContext context: Context): SharedPreferences =
        context.getSharedPreferences(LinkPairingStore.PREFS_NAME, Context.MODE_PRIVATE)

    /** Private preferences of the debug-only transport option. */
    @Provides
    @Singleton
    @Named("phonelinkDebug")
    fun providePhoneLinkDebugPrefs(@ApplicationContext context: Context): SharedPreferences =
        context.getSharedPreferences(LinkDebugOptions.PREFS_NAME, Context.MODE_PRIVATE)

    @Provides
    @Singleton
    fun provideLinkKeyStore(): LinkKeyStore = LinkKeyStore()

    @Provides
    @Singleton
    fun provideLinkTrace(): LinkTrace = LinkTrace()

    @Provides
    @Singleton
    fun provideLinkClockSync(): LinkClockSync = LinkClockSync()

    @Provides
    @Singleton
    fun provideLinkPairingStore(
        @Named("phonelinkSecure") prefs: SharedPreferences,
        keyStore: LinkKeyStore,
    ): LinkPairingStore = LinkPairingStore(prefs, keyStore)

    @Provides
    @Singleton
    fun provideLinkDebugOptions(@Named("phonelinkDebug") prefs: SharedPreferences): LinkDebugOptions =
        LinkDebugOptions(prefs, BuildConfig.DEBUG)

    @Provides
    @Singleton
    fun provideLinkCapabilitiesStore(settings: AssistantSettings): LinkCapabilitiesStore =
        LinkCapabilitiesStore(settings)

    @Provides
    @Singleton
    fun provideLinkPushBus(@Named("phonelink") scope: CoroutineScope): LinkPushBus = LinkPushBus(scope)

    @Provides
    @Singleton
    fun provideLinkContentGate(@Named("phonelink") scope: CoroutineScope): LinkContentGate =
        LinkContentGate(scope)

    @Provides
    @Singleton
    fun provideBtChannelArbiter(): BtChannelArbiter = BtChannelArbiter()

    @Provides
    @Singleton
    fun provideLinkBluetooth(@ApplicationContext context: Context): AndroidLinkBluetooth = AndroidLinkBluetooth(context)

    @Provides
    @Singleton
    fun provideLinkMonotonicClock(): LinkClock = LinkClock { SystemClock.elapsedRealtime() }

    @Provides
    @Singleton
    fun provideLinkClient(
        capabilitiesStore: LinkCapabilitiesStore,
        clockSync: LinkClockSync,
        trace: LinkTrace,
        pushBus: LinkPushBus,
        @Named("phonelink") scope: CoroutineScope,
        @Named("io") io: CoroutineDispatcher,
        monotonic: LinkClock,
    ): LinkClient = LinkClient(capabilitiesStore, clockSync, trace, pushBus, scope, io, monotonic)

    /** Real phone backend: the contract client through [LinkRpc]. */
    @Provides
    @Singleton
    fun provideLinkRealBackend(client: LinkClient, clockSync: LinkClockSync): LinkRpc = LinkRpc(client, clockSync)

    /** Debug-only fake phone; release builds get null so the fake is never constructed. */
    @Provides
    @Singleton
    fun provideFakePhoneSource(pushBus: LinkPushBus): FakePhoneSource? =
        if (BuildConfig.DEBUG) FakePhoneSource(pushBus) else null

    /** Backend router: the real phone, or the debug fake phone in debug builds while fake mode is on. */
    @Provides
    @Singleton
    fun provideLinkBackendRouter(real: LinkRpc, fake: FakePhoneSource?): LinkBackendRouter =
        LinkBackendRouter(real = real, fake = fake, debugEnabled = BuildConfig.DEBUG)

    @Provides
    @Singleton
    fun provideLinkCalendarSource(backend: LinkBackendRouter): LinkCalendarSource = LinkCalendarSource(backend)

    @Provides
    @Singleton
    fun provideLinkMessagesSource(backend: LinkBackendRouter, pushBus: LinkPushBus): LinkMessagesSource =
        LinkMessagesSource(backend, pushBus)

    @Provides
    @Singleton
    fun provideLinkContactsSource(backend: LinkBackendRouter, contentGate: LinkContentGate): LinkContactsSource =
        LinkContactsSource(backend, contentGate)

    @Provides
    @Singleton
    fun provideLinkCallsSource(backend: LinkBackendRouter): LinkCallsSource = LinkCallsSource(backend)

    @Provides
    @Singleton
    fun provideLinkCallStateSource(
        pushBus: LinkPushBus,
        contentGate: LinkContentGate,
        @Named("phonelink") scope: CoroutineScope,
    ): LinkCallStateSource = LinkCallStateSource(pushBus, contentGate, scope)

    @Provides
    @Singleton
    fun provideLinkCalendarCache(
        source: LinkCalendarSource,
        pushBus: LinkPushBus,
        clockSync: LinkClockSync,
        contentGate: LinkContentGate,
        @Named("phonelink") scope: CoroutineScope,
        client: LinkClient,
    ): LinkCalendarCache = LinkCalendarCache(source, pushBus, clockSync, contentGate, scope, client.state)

    @Provides
    @Singleton
    fun provideLinkFirstExchange(
        backend: LinkBackendRouter,
        client: LinkClient,
        settings: AssistantSettings,
        pairingStore: LinkPairingStore,
        pushBus: LinkPushBus,
        calendarCache: LinkCalendarCache,
        trace: LinkTrace,
        @Named("phonelink") scope: CoroutineScope,
    ): LinkFirstExchange = LinkFirstExchange(backend, client, settings, pairingStore, pushBus, calendarCache, trace, scope)

    @Provides
    @Singleton
    fun provideLinkTransportFactory(
        bluetooth: AndroidLinkBluetooth,
        debugOptions: LinkDebugOptions,
    ): LinkTransportFactory = LinkTransportFactory(bluetooth, debugOptions)

    /** Ignition power as the link observes it: the falling edge clears link content (AV-16). */
    @Provides
    @Singleton
    fun provideLinkPowerSignal(ignitionSource: IgnitionSource): LinkPowerSignal =
        LinkPowerSignal { ignitionSource.powered }

    @Provides
    @Singleton
    fun provideLinkConnectionManager(
        bluetooth: AndroidLinkBluetooth,
        arbiter: BtChannelArbiter,
        pairingStore: LinkPairingStore,
        client: LinkClient,
        clockSync: LinkClockSync,
        trace: LinkTrace,
        contentGate: LinkContentGate,
        capabilitiesStore: LinkCapabilitiesStore,
        transportFactory: LinkTransportFactory,
        powerSignal: LinkPowerSignal,
        @Named("phonelink") scope: CoroutineScope,
        @Named("io") io: CoroutineDispatcher,
        monotonic: LinkClock,
    ): LinkConnectionManager = LinkConnectionManager(
        bluetooth = bluetooth,
        arbiter = arbiter,
        pairingStore = pairingStore,
        client = client,
        clockSync = clockSync,
        trace = trace,
        contentGate = contentGate,
        capabilitiesStore = capabilitiesStore,
        transportFactory = transportFactory,
        powerSignal = powerSignal,
        scope = scope,
        ioDispatcher = io,
        monotonic = monotonic,
        appVersion = BuildConfig.VERSION_NAME,
        carName = carDisplayName(),
    )

    @Provides
    @Singleton
    fun provideLinkPairingManager(
        connectionManager: LinkConnectionManager,
        pairingStore: LinkPairingStore,
        keyStore: LinkKeyStore,
        monotonic: LinkClock,
        trace: LinkTrace,
        @Named("phonelink") scope: CoroutineScope,
        @Named("io") io: CoroutineDispatcher,
    ): LinkPairingManager = LinkPairingManager(
        connectionManager = connectionManager,
        pairingStore = pairingStore,
        keyStore = keyStore,
        monotonic = monotonic,
        trace = trace,
        scope = scope,
        ioDispatcher = io,
        carName = carDisplayName(),
    )

    /** The car's display name (`car_name`, LP.4): manufacturer and model, at most 40 code points (LP.4). */
    private fun carDisplayName(): String {
        val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return LinkText.truncateCodePoints(name, Limits.TEXT_DISPLAY_NAME_MAX).ifEmpty { "BYDMate" }
    }
}
