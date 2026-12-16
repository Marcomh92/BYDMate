package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.place.PlaceDetailsToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers the single-place details lookup with the feature-tool dispatcher. */
@Module
@InstallIn(SingletonComponent::class)
abstract class PlaceContributorModule {

    @Binds
    @IntoSet
    abstract fun placeTools(impl: PlaceDetailsToolContributor): AgentToolContributor
}
