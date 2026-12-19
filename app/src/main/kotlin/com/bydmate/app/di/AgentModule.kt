package com.bydmate.app.di

import com.bydmate.app.agent.CarPassportBuilder
import com.bydmate.app.agent.CarPassportStore
import com.bydmate.app.voice.VoiceGate
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AgentModule {

    // Stable slow-changing Car Passport injected into System[1].
    @Named("carPassport")
    @Provides
    @Singleton
    fun provideCarPassport(store: CarPassportStore): () -> String? =
        { store.current() }

    // Detached Car Passport without personal lists (places/automations) for automation turns.
    @Named("carPassportDetached")
    @Provides
    @Singleton
    fun provideCarPassportDetached(store: CarPassportStore): () -> String? =
        { store.current(includePersonalLists = false) }

    // Live per-turn micro-tag attached to the User message.
    @Named("liveVehicleTag")
    @Provides
    fun provideLiveVehicleTag(gate: VoiceGate): () -> String? =
        { CarPassportBuilder.liveMicroTag(gate.vehicleSnapshot()) }
}
