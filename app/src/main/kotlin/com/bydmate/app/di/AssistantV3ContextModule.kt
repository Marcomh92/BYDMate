package com.bydmate.app.di

import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.ports.PhoneLinkStatePort
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.phonelink.LinkClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wiring of the Section 4.10 item 4 `<context>` seams (P8-U4): the phone link state and the
 * pull sources for `next`, `unread` and `call`.
 *
 * [providePhoneLinkStatePort] reads the live [LinkClient.state], so `phone="connected|off"`
 * follows the paired phone with no later wiring. The three capability sources are the head-unit
 * services of the batch-3 units: [CalendarService] for `next` (P10-U2), [MessagesService] for
 * `unread` (P11-U2) and [CallControlService] for `call` (P12-U2).
 * `AssistantModule.provideContextAssembler` already passes all four through, so each attribute
 * reports the service's snapshot as soon as its provider is built.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3ContextModule {

    /**
     * Maps the live phone link state onto `<context phone>`: a connected paired phone is
     * `connected`, any other paired state is `off`, and an unpaired phone omits the attribute.
     */
    @Provides
    @Singleton
    fun providePhoneLinkStatePort(client: LinkClient): PhoneLinkStatePort =
        PhoneLinkStatePort { PhoneLinkStatePort.of(client.state.value) }

    /** `<context next>`: the phone calendar's upcoming events from [CalendarService]. */
    @Provides
    @Singleton
    fun provideUpcomingEventsSource(calendar: CalendarService): UpcomingEventsSource = calendar

    /** `<context unread>`: the inbox threads held by [MessagesService]. */
    @Provides
    @Singleton
    fun provideUnreadThreadsSource(messages: MessagesService): UnreadThreadsSource = messages

    /**
     * `<context call>`: the active call tracked by [CallControlService]. The service is resolved
     * lazily: it depends on the assistant engine (through its call-event sink), which depends on
     * the context assembler, so an eager seam would close a Hilt dependency cycle.
     */
    @Provides
    @Singleton
    fun provideActiveCallSource(callControl: Provider<CallControlService>): ActiveCallSource =
        ActiveCallSource { nowMs -> callControl.get().active(nowMs) }
}
