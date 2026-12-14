package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.call.CallToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers the call tool with the feature-tool dispatcher. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CallContributorModule {

    @Binds
    @IntoSet
    abstract fun callTools(impl: CallToolContributor): AgentToolContributor
}
