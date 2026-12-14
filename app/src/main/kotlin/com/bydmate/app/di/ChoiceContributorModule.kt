package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.choice.ChoiceToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Installs the `present_options` pack into the agent tool registry. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ChoiceContributorModule {
    @Binds
    @IntoSet
    abstract fun choiceToolContributor(impl: ChoiceToolContributor): AgentToolContributor
}
