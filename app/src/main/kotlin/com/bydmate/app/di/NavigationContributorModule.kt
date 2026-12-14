package com.bydmate.app.di

import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.agent.AgentToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers the navigation tools with the feature-tool dispatcher. */
@Module
@InstallIn(SingletonComponent::class)
abstract class NavigationContributorModule {

    @Binds
    @IntoSet
    abstract fun navigationTools(impl: NavigationToolContributor): AgentToolContributor
}
