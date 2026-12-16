package com.bydmate.app.di

import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.TrackingLocationSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the live tracking-service position behind the place-details location port. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CurrentLocationModule {

    @Binds
    @Singleton
    abstract fun currentLocation(impl: TrackingLocationSource): CurrentLocationSource
}
