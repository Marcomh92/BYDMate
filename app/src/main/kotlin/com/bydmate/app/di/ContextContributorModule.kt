package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.context.ContextToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers the read-only context tools with the feature-tool dispatcher. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ContextContributorModule {

    @Binds
    @IntoSet
    abstract fun contextTools(impl: ContextToolContributor): AgentToolContributor
}
