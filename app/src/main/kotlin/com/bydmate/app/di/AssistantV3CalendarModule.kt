package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.assistant.capabilities.calendar.CalendarChangeTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.CalendarTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteHandler
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.assistant.services.GeocodeChain
import com.bydmate.app.assistant.services.LinkCalendarPort
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkContentGate
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Wiring of the head-unit calendar capability (Section 4.4, P10-U2): the calendar port over
 * the phone link, the leave-by resolver, [CalendarService] (also an
 * `UpcomingEventsSource`; the orchestrator binds that seam in the context module after the
 * batch), the write store and handler, and the `calendar` and `calendar_change` tools.
 *
 * Its own module keeps the shared assistant modules untouched; the handler joins the
 * `Set<ProposalHandler>` multibinding that `AssistantV3ProposalsModule` collects.
 */
@Module
@InstallIn(SingletonComponent::class)
@Suppress("TooManyFunctions") // one Hilt provider per bound object of the capability
object AssistantV3CalendarModule {

    private const val SCOPE_NAME = "assistantV3CalendarScope"

    /** Coroutine scope of the calendar snapshot collectors and the 10-minute leave-by ticker. */
    @Provides
    @Singleton
    @Named(SCOPE_NAME)
    fun provideCalendarScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, SCOPE_NAME),
    )

    /** The phone calendar behind the v3 port, with the busy retry of Section 4.3.4. */
    @Provides
    @Singleton
    fun provideCalendarPort(source: LinkCalendarSource): CalendarPort = LinkCalendarPort(source)

    /**
     * Leave-by resolution: saved places, Home/Work/memory labels, confident geocode, travel time.
     * Registered with [LinkContentGate] as AV-16 content holder for its geocode cache, with the
     * calendar kind so switching phone calendar off clears it at once (D-1).
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // DI wiring of the resolver's ports and settings
    fun provideCalendarLeaveBy(
        settings: AssistantSettings,
        savedPlaces: SavedPlacesPort,
        memory: MemoryPort,
        travelTime: TravelTimePort,
        geocode: GeocodeChain,
        contentGate: LinkContentGate,
        phoneTime: PhoneTimeSource,
    ): CalendarLeaveByResolver = CalendarLeaveByResolver(
        settings = settings,
        savedPlaces = savedPlaces,
        memory = memory,
        travelTime = travelTime,
        resolveAddress = geocode::resolveConfident,
        wallClock = phoneTime::phoneNowMs,
    ).also { contentGate.register(it, PhoneContentKind.CALENDAR) }

    /** The calendar service, started eagerly so its snapshot and AV-16 clearing are registered. */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // every constructor input of the service is a distinct port or setting
    fun provideCalendarService(
        port: CalendarPort,
        cache: LinkCalendarCache,
        settings: AssistantSettings,
        phoneTime: PhoneTimeSource,
        phoneContent: PhoneContentAccess,
        contentGate: LinkContentGate,
        leaveBy: CalendarLeaveByResolver,
        ignition: IgnitionSource,
        @Named(SCOPE_NAME) scope: CoroutineScope,
    ): CalendarService = CalendarService(
        port = port,
        cache = cache,
        settings = settings,
        phoneTime = phoneTime,
        contentGate = contentGate,
        leaveBy = leaveBy,
        powered = ignition.powered,
        scope = scope,
        phoneContent = phoneContent,
    ).also { it.start() }

    /**
     * The calendar read seam over the singleton [CalendarService]: capability callers that need
     * the phone zone or an event's effective detail level depend on the port, never the service.
     */
    @Provides
    @Singleton
    fun provideCalendarReadPort(service: CalendarService): CalendarReadPort = service

    /** The staged calendar writes behind their proposals' `opKey`s. */
    @Provides
    @Singleton
    fun provideCalendarWriteStore(): CalendarWriteStore = CalendarWriteStore()

    /** The confirmed-write handler: talks to the phone and speaks the app confirmation. */
    @Provides
    @Singleton
    fun provideCalendarWriteHandler(
        port: CalendarPort,
        store: CalendarWriteStore,
        settings: AssistantSettings,
        cache: LinkCalendarCache,
        stage: Stage,
    ): CalendarWriteHandler = CalendarWriteHandler(
        port = port,
        store = store,
        settings = settings,
        cache = cache,
        stage = stage,
    )

    /** Provides `calendar_change` through Hilt (its constructor is internal to the capability). */
    @Provides
    @Singleton
    fun provideCalendarChangeTool(
        port: CalendarPort,
        settings: AssistantSettings,
        clockSync: LinkClockSync,
        service: CalendarService,
        store: CalendarWriteStore,
    ): CalendarChangeTool = CalendarChangeTool(port, settings, clockSync, service, store)

    /** Provides `calendar` through Hilt (its constructor is internal to the capability). */
    @Provides
    @Singleton
    fun provideCalendarTool(service: CalendarService, phoneTime: PhoneTimeSource): CalendarTool =
        CalendarTool(service, phoneTime)

    /** Offers `calendar` to VOICE and TYPED turns when the calendar capability is available. */
    @Provides
    @IntoSet
    fun provideCalendarToolBinding(tool: CalendarTool): Tool = tool

    /** Offers `calendar_change` to VOICE and TYPED turns when the calendar capability is available. */
    @Provides
    @IntoSet
    fun provideCalendarChangeToolBinding(tool: CalendarChangeTool): Tool = tool

    /** Contributes the calendar write handler for `confirm` to run. */
    @Provides
    @IntoSet
    fun provideCalendarWriteHandlerBinding(handler: CalendarWriteHandler): ProposalHandler = handler
}
