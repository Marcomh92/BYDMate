package com.bydmate.app.di

import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.tools.Tool
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dagger.multibindings.IntoSet
import javax.inject.Singleton

/**
 * Wiring of the v3 proposal tools and handlers (Section 4.10 item 2, P8-U2).
 *
 * Contributes `confirm` to the `Set<Tool>` multibinding and collects the write capabilities'
 * [ProposalHandler]s into [ProposalHandlers]; the empty [ElementsIntoSet] lets the graph resolve
 * before any write capability is installed. Write units contribute their handler with
 * `@Provides @IntoSet fun provide...(): ProposalHandler`.
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantV3ProposalsModule {

    /** Offers `confirm` to VOICE and TYPED turns when any write capability is available. */
    @Provides
    @IntoSet
    fun provideConfirmTool(tool: ConfirmTool): Tool = tool

    /** Empty handler set so [ProposalHandlers] resolves without a write capability installed. */
    @Provides
    @ElementsIntoSet
    fun provideProposalHandlerSet(): Set<@JvmSuppressWildcards ProposalHandler> = emptySet()

    /** The handlers of the confirmed v3 write proposals, looked up by [ProposalHandler.kind]. */
    @Provides
    @Singleton
    fun provideProposalHandlers(handlers: Set<@JvmSuppressWildcards ProposalHandler>): ProposalHandlers =
        ProposalHandlers(handlers)
}
