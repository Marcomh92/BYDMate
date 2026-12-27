package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.agent.contacts.AndroidContactsProvider
import com.bydmate.app.agent.contacts.CompositeContactsProvider
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.VendorContactsSource
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.nav.RoutePlanPersistence
import com.bydmate.app.agent.nav.SharedPrefsRoutePlanPersistence
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.memory.MemoryMigration
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AppHelpPort
import com.bydmate.app.assistant.ports.AutomationPort
import com.bydmate.app.assistant.ports.CarDataPort
import com.bydmate.app.assistant.ports.ChargerPort
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.MediaPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.NameHintsPort
import com.bydmate.app.assistant.ports.NavigatorAppsPort
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.SystemPort
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.VehiclePort
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WebSearchPort
import com.bydmate.app.assistant.services.AppHelpService
import com.bydmate.app.assistant.services.AutomationService
import com.bydmate.app.assistant.services.CarDataService
import com.bydmate.app.assistant.services.ChargerService
import com.bydmate.app.assistant.services.ContactsService
import com.bydmate.app.assistant.services.DialerService
import com.bydmate.app.assistant.services.GeocodeChain
import com.bydmate.app.assistant.services.LocationService
import com.bydmate.app.assistant.services.MediaService
import com.bydmate.app.assistant.services.MemoryEventSink
import com.bydmate.app.assistant.services.MemoryService
import com.bydmate.app.assistant.services.NavigationEventSink
import com.bydmate.app.assistant.services.NavigatorApps
import com.bydmate.app.assistant.services.PlaceSearchService
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.RouteLegAdvancer
import com.bydmate.app.assistant.services.RoutePlanLock
import com.bydmate.app.assistant.services.RouteStarter
import com.bydmate.app.assistant.services.RouteStatusService
import com.bydmate.app.assistant.services.SavedPlacesService
import com.bydmate.app.assistant.services.SystemService
import com.bydmate.app.assistant.services.TravelTimeService
import com.bydmate.app.assistant.services.VehicleService
import com.bydmate.app.assistant.services.WeatherService
import com.bydmate.app.assistant.services.WebSearchService
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.data.automation.SplitRestorer
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.util.AppStrings
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Long-lived scope of the assistant's background navigation checks (the route-start foreground
 * probe and the route-end watcher): the checks must outlive the turn that started them.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AssistantApplicationScope

/**
 * Binds every assistant domain port (Section 4.2) to its P3 service: 14 ports are the `@Singleton
 * @Inject` services themselves, and the plain (non-`@Inject`) collaborators — the shared
 * [MemoryStore], [MemoryService], [SavedPlacesService], [MemoryMigration], [RouteStarter],
 * [RouteStatusService], the two engine event sinks, the contacts provider, the contacts
 * single-flight scope and [AssistantApplicationScope] — are built by the companion factories
 * because they need the `voice` preferences, the engine event queue, an IO dispatcher or a
 * coroutine scope.
 *
 * Dagger cycle break: [MemoryEventSink] and [NavigationEventSink] reach [AssistantEngine] through
 * [Provider], because the engine owns a [com.bydmate.app.assistant.core.TurnRunner] whose tool
 * registry holds the tools that depend on these ports.
 */
@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // one @Binds method per domain port
abstract class AssistantPortsModule {

    @Binds
    @Singleton
    abstract fun placeSearchPort(impl: PlaceSearchService): PlaceSearchPort

    @Binds
    @Singleton
    abstract fun chargerPort(impl: ChargerService): ChargerPort

    @Binds
    @Singleton
    abstract fun contactsPort(impl: ContactsService): ContactsPort

    @Binds
    @Singleton
    abstract fun dialerPort(impl: DialerService): DialerPort

    @Binds
    @Singleton
    abstract fun routeLauncherPort(impl: RouteStarter): RouteLauncherPort

    @Binds
    @Singleton
    abstract fun navigatorAppsPort(impl: NavigatorApps): NavigatorAppsPort

    @Binds
    @Singleton
    abstract fun routeStatusPort(impl: RouteStatusService): RouteStatusPort

    @Binds
    @Singleton
    abstract fun travelTimePort(impl: TravelTimeService): TravelTimePort

    @Binds
    @Singleton
    abstract fun locationPort(impl: LocationService): LocationPort

    @Binds
    @Singleton
    abstract fun weatherPort(impl: WeatherService): WeatherPort

    @Binds
    @Singleton
    abstract fun vehiclePort(impl: VehicleService): VehiclePort

    @Binds
    @Singleton
    abstract fun carDataPort(impl: CarDataService): CarDataPort

    @Binds
    @Singleton
    abstract fun mediaPort(impl: MediaService): MediaPort

    @Binds
    @Singleton
    abstract fun systemPort(impl: SystemService): SystemPort

    @Binds
    @Singleton
    abstract fun webSearchPort(impl: WebSearchService): WebSearchPort

    @Binds
    @Singleton
    abstract fun automationPort(impl: AutomationService): AutomationPort

    @Binds
    @Singleton
    abstract fun appHelpPort(impl: AppHelpService): AppHelpPort

    @Binds
    @Singleton
    abstract fun memoryPort(impl: MemoryService): MemoryPort

    @Binds
    @Singleton
    abstract fun nameHintsPort(impl: MemoryStore): NameHintsPort

    @Binds
    @Singleton
    abstract fun savedPlacesPort(impl: SavedPlacesService): SavedPlacesPort

    @Suppress("TooManyFunctions") // one factory per plain (non-@Inject) port service, its event sink and the scope
    companion object {
        /** Application scope the route-start foreground probe and the route-end watcher run in. */
        @Provides
        @Singleton
        @AssistantApplicationScope
        fun provideAssistantApplicationScope(@ApplicationContext context: Context): CoroutineScope =
            CoroutineScope(SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, "assistant"))

        /**
         * Persistence of the tracked route plan (D4.1): an app-private SharedPreferences file
         * so a process restart keeps the plan for [NavigationStateStore] to restore.
         */
        @Provides
        @Singleton
        fun provideRoutePlanPersistence(@ApplicationContext context: Context): RoutePlanPersistence =
            SharedPrefsRoutePlanPersistence(context.applicationContext)

        /**
         * The layered phone-book provider [ContactsService] reads: ContactsContract (visible +
         * invisible directory + raw fallback), vendor-provider discovery, and the PBAP fallback
         * behind it, so tests can still substitute a fake provider.
         */
        @Provides
        @Singleton
        fun provideContactsProvider(
            @ApplicationContext context: Context,
            primary: AndroidContactsProvider,
            vendor: VendorContactsSource,
            pbap: PbapContactsSource,
            @Named("io") io: CoroutineDispatcher,
        ): ContactsProvider = CompositeContactsProvider(context, primary, vendor, pbap, io)

        /**
         * Application scope of the app-scoped single-flight contacts fetches and the contacts
         * prewarmer: a phonebook fetch must outlive the tool call that started it, so a caller
         * reaching its deadline only stops waiting, never the fetch itself (D1.3, PAT-002).
         */
        @Provides
        @Singleton
        @Named("contacts")
        fun provideContactsScope(
            @ApplicationContext context: Context,
            @Named("io") io: CoroutineDispatcher,
        ): CoroutineScope = CoroutineScope(SupervisorJob() + io + assistantV3ExceptionHandler(context, "contacts"))

        /**
         * The one [MemoryStore] singleton: the `assistant_memory_v3` store in the `voice` prefs.
         * It is the [com.bydmate.app.assistant.core.DriverMemorySource] of System[1], the store
         * of [MemoryService] and the migration target of [MemoryMigration], so every component
         * reads and writes the same cached state.
         */
        @Provides
        @Singleton
        fun provideMemoryStore(
            @ApplicationContext context: Context,
            settings: AssistantSettings,
            places: PlaceRepository,
        ): MemoryStore = MemoryStore(
            prefs = context.applicationContext.getSharedPreferences(AssistantSettings.PREFS_NAME, Context.MODE_PRIVATE),
            settings = settings,
            places = places,
        )

        /**
         * Routes Settings memory edits (`memory_changed in Settings`) into the engine's next-turn
         * event queue. [Provider] breaks the cycle engine -> turn runner -> tools -> memory port ->
         * this sink -> engine.
         */
        @Provides
        @Singleton
        fun provideMemoryEventSink(engine: Provider<AssistantEngine>): MemoryEventSink =
            MemoryEventSink { event -> engine.get().recordSurfaceEvent(event) }

        /** [MemoryPort] over the shared store; "forget everything" also clears the earlier-today digests. */
        @Provides
        @Singleton
        fun provideMemoryService(
            store: MemoryStore,
            events: MemoryEventSink,
            earlierToday: EarlierTodayStore,
        ): MemoryService = MemoryService(store = store, events = events, earlierToday = earlierToday)

        /** [SavedPlacesPort] over saved Places, with the geocode chain backing address lookup. */
        @Provides
        @Singleton
        fun provideSavedPlacesService(places: PlaceRepository, geocode: GeocodeChain): SavedPlacesService =
            SavedPlacesService(places = places, addressLookup = geocode)

        /**
         * One-time import of the legacy `agent_memory` data into [MemoryStore]. [AssistantEngine]
         * awaits `migrateIfNeeded()` before a live turn starts, and `BYDMateApp.onCreate` runs it
         * on every start (including the first start after a backup restore); it is a no-op once
         * the marker in the `voice` prefs is set.
         */
        @Provides
        @Singleton
        fun provideMemoryMigration(
            @ApplicationContext context: Context,
            store: MemoryStore,
            places: PlaceRepository,
        ): MemoryMigration = MemoryMigration(
            prefs = context.applicationContext.getSharedPreferences(AssistantSettings.PREFS_NAME, Context.MODE_PRIVATE),
            store = store,
            places = places,
        )

        /**
         * Routes navigation events (`navigator did not come to the foreground`, `route ended`)
         * into the engine's next-turn event queue, shared by [RouteStarter] and
         * [RouteStatusService]. [Provider] breaks the same engine cycle as [provideMemoryEventSink].
         */
        @Provides
        @Singleton
        fun provideNavigationEventSink(engine: Provider<AssistantEngine>): NavigationEventSink =
            NavigationEventSink { event -> engine.get().recordSurfaceEvent(event) }

        /** [RouteLauncherPort] with the engine's event sink, app strings and the application scope for its checks. */
        @Provides
        @Singleton
        @Suppress("LongParameterList") // one collaborator per route-start step (Section 4.13)
        fun provideRouteStarter(
            @ApplicationContext context: Context,
            resolver: NavigationProviderResolver,
            googleMaps: GoogleMapsNavigationProvider,
            googlePackages: GoogleMapsPackageResolver,
            state: NavigationStateStore,
            launcher: NavigationUriLauncher,
            navigatorApps: NavigatorAppsPort,
            geocode: GeocodeChain,
            travelTime: TravelTimePort,
            memory: MemoryPort,
            events: NavigationEventSink,
            @AssistantApplicationScope scope: CoroutineScope,
            appStrings: AppStrings,
            splitSession: SplitSessionManager,
            settings: AssistantSettings,
            planLock: RoutePlanLock,
            splitRestorer: SplitRestorer,
        ): RouteStarter = RouteStarter(
            context = context.applicationContext,
            resolver = resolver,
            googleMaps = googleMaps,
            googlePackages = googlePackages,
            state = state,
            launcher = launcher,
            navigatorApps = navigatorApps,
            geocode = geocode,
            travelTime = travelTime,
            memory = memory,
            events = events,
            scope = scope,
            appStrings = appStrings,
            splitSession = splitSession,
            googleMultistopMode = settings::googleMultistopMode,
            navigatorId = resolver::chosen,
            planLock = planLock,
            splitRestorer = splitRestorer,
        )

        /** [RouteStatusPort] watching the active route in the application scope for the route-end event. */
        @Provides
        @Singleton
        @Suppress("LongParameterList") // six provider parameters: state, range assessor, events, scope, location source, leg advancer
        fun provideRouteStatusService(
            state: NavigationStateStore,
            rangeAssessor: RangeAssessor,
            events: NavigationEventSink,
            @AssistantApplicationScope scope: CoroutineScope,
            location: CurrentLocationSource,
            advancer: RouteLegAdvancer,
        ): RouteStatusService = RouteStatusService(
            state = state,
            rangeAssessor = rangeAssessor,
            events = events,
            scope = scope,
            location = location,
            advancer = advancer,
        )
    }
}
