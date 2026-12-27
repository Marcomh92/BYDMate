package com.bydmate.app.di

import android.content.Context
import android.os.SystemClock
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.messages.MessageProposalHandler
import com.bydmate.app.assistant.capabilities.messages.MessagesTool
import com.bydmate.app.assistant.capabilities.messages.SendMessageTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.ports.MessageMutesPort
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.services.MessageMutes
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.signals.IgnitionEdge
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.startup.assistantV3ExceptionHandler
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.LinkBackendRouter
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.ui.assistant.strip.Notifier
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Wiring of the head-unit messages capability (Section 4.6, P11-U2): the SMS sending source,
 * [MessagesService] (also an `UnreadThreadsSource`; the orchestrator binds that seam in the
 * context module after the batch), the `messages` and `send_message` tools and the
 * `MESSAGE_WRITE` proposal handler.
 *
 * Its own module keeps the shared assistant modules untouched; the handler joins the
 * `Set<ProposalHandler>` multibinding that `AssistantV3ProposalsModule` collects.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3MessagesModule {

    private const val SCOPE_NAME = "assistantV3MessagesScope"

    /** Coroutine scope of the message inbox collectors and the phone mark-read calls. */
    @Provides
    @Singleton
    @Named(SCOPE_NAME)
    fun provideMessagesScope(@ApplicationContext context: Context): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + assistantV3ExceptionHandler(context, SCOPE_NAME),
    )

    /** The phone's `sms.send` write behind the SMS fallback of `send_message`. */
    @Provides
    @Singleton
    fun provideLinkSmsSource(backend: LinkBackendRouter): LinkSmsSource = LinkSmsSource(backend)

    /** The driver's mutes; the car switching off ends the trip mutes (M-3). */
    @Provides
    @Singleton
    fun provideMessageMutes(
        settings: AssistantSettings,
        phoneTime: PhoneTimeSource,
        @Named(SCOPE_NAME) scope: CoroutineScope,
        ignition: Provider<IgnitionSource>,
    ): MessageMutes = MessageMutes(settings, phoneTime, scope).also { mutes ->
        // Both are needed: an ordinary off publishes no OFF edge, and a slept-through off with the
        // wake in the same sample never shows in `powered`.
        scope.launch {
            ignition.get().powered.collect { isPowered -> if (!isPowered) mutes.endTripMutes() }
        }
        scope.launch {
            ignition.get().edges.collect { transition ->
                if (transition.edge == IgnitionEdge.OFF) mutes.endTripMutes()
            }
        }
    }

    /** The mute list as the settings screen sees it. */
    @Provides
    @Singleton
    fun provideMessageMutesPort(mutes: MessageMutes): MessageMutesPort = mutes

    /** The message inbox and read-out service, started eagerly for its link collectors and AV-16 clearing. */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // every constructor input of the service is a distinct collaborator
    fun provideMessagesService(
        settings: AssistantSettings,
        linkMessages: LinkMessagesSource,
        notifier: Notifier,
        stage: Stage,
        contentGate: LinkContentGate,
        engine: Provider<AssistantEngine>,
        initiatives: Provider<InitiativeEngine>,
        @Named(SCOPE_NAME) scope: CoroutineScope,
        phoneTime: PhoneTimeSource,
        phoneContent: PhoneContentAccess,
        bridge: Provider<AssistantVoiceBridge>,
        mutes: MessageMutes,
    ): MessagesService = MessagesService(
        settings = settings,
        linkMessages = linkMessages,
        notifier = notifier,
        stage = stage,
        contentGate = contentGate,
        engine = engine,
        initiatives = initiatives,
        scope = scope,
        phoneTime = phoneTime,
        phoneContent = phoneContent,
        mutes = mutes,
        // Resolved at the first question: the bridge depends on the tools, which need this service.
        registerAnswers = { answers -> bridge.get().setMessageAnswers(answers) },
        withdrawQuestion = { bridge.get().withdrawMessageQuestion() },
        elapsedMs = SystemClock::elapsedRealtime,
    ).also { it.start() }

    /** The messages port the tools and proposal handler see, over the singleton service. */
    @Provides
    @Singleton
    fun provideMessagesPort(service: MessagesService): MessagesPort = service

    /** Offers `messages` when the persisted messages capability is available. */
    @Provides
    @IntoSet
    fun provideMessagesTool(tool: MessagesTool): Tool = tool

    /** Offers `send_message` when the persisted messages capability is available. */
    @Provides
    @IntoSet
    fun provideSendMessageTool(tool: SendMessageTool): Tool = tool

    /** Contributes the message write handler for `confirm` and confirmation-card taps. */
    @Provides
    @IntoSet
    fun provideMessageProposalHandler(handler: MessageProposalHandler): ProposalHandler = handler
}
