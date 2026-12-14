package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * Declares the [AgentToolContributor] multibinding so an install with no packs still resolves
 * an empty set. Packs are contributed elsewhere with `@Binds @IntoSet`.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AgentFeatureToolsModule {
    @Multibinds
    abstract fun agentToolContributors(): Set<AgentToolContributor>
}
