package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.BraveToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers the key-gated Brave Search tool pack with the feature-tool dispatcher. */
@Module
@InstallIn(SingletonComponent::class)
abstract class BraveContributorModule {

    @Binds
    @IntoSet
    abstract fun braveTools(impl: BraveToolContributor): AgentToolContributor
}
