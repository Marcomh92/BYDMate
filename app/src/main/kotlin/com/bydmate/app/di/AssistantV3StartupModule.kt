package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.assistant.services.BriefingComposer
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.services.IncomingCallAnnouncer
import com.bydmate.app.assistant.services.LeaveTimeMonitor
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.services.RunningLateMonitor
import com.bydmate.app.assistant.services.TripCompanion
import com.bydmate.app.assistant.startup.AssistantV3Startup
import com.bydmate.app.data.reminders.ReminderEngine
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCallStateSource
import com.bydmate.app.phonelink.LinkConnectionManager
import com.bydmate.app.phonelink.LinkFirstExchange
import com.bydmate.app.voice.VoiceJournal
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wiring of [AssistantV3Startup]: every self-starting v3 singleton is taken as a [Provider], so
 * injecting the holder in `BYDMateApp.onCreate` resolves no service before the crash handler is
 * installed. `BYDMateApp` runs [AssistantV3Startup.start] after that.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3StartupModule {

    /** The ordered start steps of the phone link and assistant v3 self-starting services. */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // one provider per self-starting v3 service
    fun provideAssistantV3Startup(
        @ApplicationContext context: Context,
        voiceJournal: Provider<VoiceJournal>,
        linkConnectionManager: Provider<LinkConnectionManager>,
        linkFirstExchange: Provider<LinkFirstExchange>,
        linkCalendarCache: Provider<LinkCalendarCache>,
        linkCallStateSource: Provider<LinkCallStateSource>,
        messagesService: Provider<MessagesService>,
        callControlService: Provider<CallControlService>,
        incomingCallAnnouncer: Provider<IncomingCallAnnouncer>,
        reminderEngine: Provider<ReminderEngine>,
        briefingComposer: Provider<BriefingComposer>,
        tripCompanion: Provider<TripCompanion>,
        leaveTimeMonitor: Provider<LeaveTimeMonitor>,
        runningLateMonitor: Provider<RunningLateMonitor>,
    ): AssistantV3Startup = AssistantV3Startup(
        context = context.applicationContext,
        voiceJournal = { voiceJournal.get() },
        services = listOf(
            AssistantV3Startup.Service("link_connection") { linkConnectionManager.get().start() },
            AssistantV3Startup.Service("link_first_exchange") { linkFirstExchange.get().start() },
            AssistantV3Startup.Service("link_calendar_cache") { linkCalendarCache.get().start() },
            AssistantV3Startup.Service("link_call_state") { linkCallStateSource.get().start() },
            AssistantV3Startup.Service("messages") { messagesService.get().start() },
            AssistantV3Startup.Service("call_control") { callControlService.get().start() },
            AssistantV3Startup.Service("incoming_call_announcer") { incomingCallAnnouncer.get().start() },
            AssistantV3Startup.Service("reminder_engine") { reminderEngine.get() },
            AssistantV3Startup.Service("briefing_composer") { briefingComposer.get() },
            AssistantV3Startup.Service("trip_companion") { tripCompanion.get() },
            AssistantV3Startup.Service("leave_time_monitor") { leaveTimeMonitor.get() },
            AssistantV3Startup.Service("running_late_monitor") { runningLateMonitor.get() },
        ),
    )
}
