@file:Suppress("LongParameterList") // Hilt factories take every collaborator of the bound class

package com.bydmate.app.di

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import com.bydmate.app.BuildConfig
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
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
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.LinkTrace
import com.bydmate.app.phonelink.LinkTransportFactory
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.LinkText
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.ZoneId
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * Hilt wiring for the phone link layer (`phonelink/`, plan section 4.3).
 *
 * The link is a singleton graph owned by the application: the connection manager, the client and
 * the link sources live for the whole process. `LinkConnectionManager.start()` runs as the
 * `link_connection` step of the v3 startup list (`AssistantV3Startup`, started from
 * `BYDMateApp.onCreate`).
 */
@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // one @Provides per phone link graph node
object PhoneLinkModule {

    /** Application scope of the phone link coroutines. */
    @Provides
    @Singleton
    @Named("phonelink")
    fun providePhoneLinkScope(
        @ApplicationContext context: Context,
        @Named("io") io: CoroutineDispatcher,
    ): CoroutineScope = CoroutineScope(SupervisorJob() + io + assistantV3ExceptionHandler(context, "phonelink"))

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
    fun provideLinkContentGate(
        @Named("phonelink") scope: CoroutineScope,
        clockSync: LinkClockSync,
    ): LinkContentGate = LinkContentGate(
        scope = scope,
        wallClock = { clockSync.phoneNowMs() },
        elapsedClock = { SystemClock.elapsedRealtime() },
    )

    /**
     * The one phone clock and calendar zone (D-4): phone-aligned time from [clockSync], elapsed
     * real time including deep sleep, and the phone's zone from the last `session.hello`.
     */
    @Provides
    @Singleton
    fun providePhoneTimeSource(clockSync: LinkClockSync): PhoneTimeSource = object : PhoneTimeSource {
        override fun phoneNowMs(): Long = clockSync.phoneNowMs()

        override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

        override fun calendarZone(): ZoneId = phoneZoneOf(clockSync)
    }

    /**
     * Evicts held phone content of one kind when the driver switches that capability off (D-1):
     * holders registered with [LinkContentGate] for that kind drop what they hold at once.
     */
    @Provides
    @Singleton
    fun providePhoneContentEvictionPort(contentGate: LinkContentGate): PhoneContentEvictionPort =
        PhoneContentEvictionPort { kind -> contentGate.clearKind(kind) }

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

    /**
     * Backend router: the real phone, or the debug fake phone in debug builds while fake mode is on.
     * The phone-link scope runs the fake session's `session.hello` / `session.unpair` transitions.
     */
    @Provides
    @Singleton
    fun provideLinkBackendRouter(
        real: LinkRpc,
        fake: FakePhoneSource?,
        @Named("phonelink") scope: CoroutineScope,
    ): LinkBackendRouter = LinkBackendRouter(
        real = real,
        fake = fake,
        debugEnabled = BuildConfig.DEBUG,
        scope = scope,
        helloRequest = SessionHelloRequest(
            carVersion = BuildConfig.VERSION_NAME,
            carName = carDisplayName(),
        ),
    )

    @Provides
    @Singleton
    fun provideLinkCalendarSource(backend: LinkBackendRouter): LinkCalendarSource = LinkCalendarSource(backend)

    @Provides
    @Singleton
    fun provideLinkMessagesSource(backend: LinkBackendRouter, pushBus: LinkPushBus): LinkMessagesSource =
        LinkMessagesSource(backend, pushBus)

    /**
     * Contact detail cache (LNK-7): timestamps are taken on the phone clock so the gate's
     * phone-aligned prune compares like with like.
     */
    @Provides
    @Singleton
    fun provideLinkContactsSource(
        backend: LinkBackendRouter,
        contentGate: LinkContentGate,
        clockSync: LinkClockSync,
    ): LinkContactsSource = LinkContactsSource(
        backend = backend,
        contentGate = contentGate,
        wallClock = { clockSync.phoneNowMs() },
    )

    @Provides
    @Singleton
    fun provideLinkCallsSource(backend: LinkBackendRouter): LinkCallsSource = LinkCallsSource(backend)

    /**
     * Call-state pushes for the call controller (D-1, LNK-7): guarded by [LinkContentGate],
     * judged against the phone clock through [LinkClockSync.phoneNowMs], and aware of the
     * calls permission through [PhoneContentAccess].
     */
    @Provides
    @Singleton
    fun provideLinkCallStateSource(
        pushBus: LinkPushBus,
        contentGate: LinkContentGate,
        @Named("phonelink") scope: CoroutineScope,
        clockSync: LinkClockSync,
        phoneContent: PhoneContentAccess,
        client: LinkClient,
    ): LinkCallStateSource = LinkCallStateSource(
        pushBus = pushBus,
        contentGate = contentGate,
        scope = scope,
        phoneContent = phoneContent,
        sessionUp = { client.state.value is LinkState.Connected },
        wallClock = { clockSync.phoneNowMs() },
    )

    /**
     * The phone calendar cache (D-1, LNK-7, LNK-10): judged on the phone clock
     * ([LinkClockSync.phoneNowMs]) and the phone's calendar permission ([PhoneContentAccess]).
     */
    @Provides
    @Singleton
    fun provideLinkCalendarCache(
        source: LinkCalendarSource,
        pushBus: LinkPushBus,
        clockSync: LinkClockSync,
        contentGate: LinkContentGate,
        @Named("phonelink") scope: CoroutineScope,
        client: LinkClient,
        phoneContent: PhoneContentAccess,
    ): LinkCalendarCache = LinkCalendarCache(
        source = source,
        pushBus = pushBus,
        clockSync = clockSync,
        contentGate = contentGate,
        scope = scope,
        linkState = client.state,
        wallClock = { clockSync.phoneNowMs() },
        phoneContent = phoneContent,
    )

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
        phoneContent: PhoneContentAccess,
    ): LinkFirstExchange = LinkFirstExchange(
        backend = backend,
        client = client,
        settings = settings,
        pairingStore = pairingStore,
        pushBus = pushBus,
        calendarCache = calendarCache,
        trace = trace,
        scope = scope,
        phoneContent = phoneContent,
    )

    @Provides
    @Singleton
    fun provideLinkTransportFactory(
        bluetooth: AndroidLinkBluetooth,
        debugOptions: LinkDebugOptions,
    ): LinkTransportFactory = LinkTransportFactory(bluetooth, debugOptions)

    /**
     * Ignition power as the link observes it (D-10): ON, OFF or UNKNOWN from
     * [IgnitionSource.powerState]. The fall to OFF clears link content (AV-16); UNKNOWN never
     * blocks the link or pairing and never counts as off.
     */
    @Provides
    @Singleton
    fun provideLinkPowerSignal(ignitionSource: IgnitionSource): LinkPowerSignal = object : LinkPowerSignal {
        override val power: StateFlow<PowerState> = ignitionSource.powerState
    }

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
