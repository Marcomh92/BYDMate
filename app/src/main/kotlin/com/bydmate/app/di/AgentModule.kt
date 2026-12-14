package com.bydmate.app.di

import com.bydmate.app.agent.AgentBackend
import com.bydmate.app.agent.CarPassportBuilder
import com.bydmate.app.agent.CarPassportStore
import com.bydmate.app.agent.DriverMemory
import com.bydmate.app.agent.LlmAgentBackend
import com.bydmate.app.voice.VoiceGate
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AgentModule {
    @Binds abstract fun bindAgentBackend(impl: LlmAgentBackend): AgentBackend

    companion object {
        // Terse-mode signal for AgentOrchestrator: same speed source ActionDispatcher's
        // >80 km/h window-open gate uses. No new fid read — fail-soft to false on unknown speed.
        @Provides
        fun provideIsMoving(gate: VoiceGate): () -> Boolean =
            { (gate.vehicleSnapshot()?.speed ?: 0) > 0 }

        // Driver facts for the system prompt. The orchestrator reads this once per session and
        // freezes the result in System[1] so the cached prefix stays valid (A12); a remember_fact
        // or single forget_fact lands in the prompt of the NEXT session, while forget-all resets
        // the freeze immediately. Detached turns (automations) never include it.
        @Provides
        @Singleton
        fun provideDriverMemoryBlock(memory: DriverMemory): () -> String =
            { memory.promptBlock() }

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
}
