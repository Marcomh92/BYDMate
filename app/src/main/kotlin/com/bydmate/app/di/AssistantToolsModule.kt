package com.bydmate.app.di

import com.bydmate.app.assistant.tools.Tool
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * Declares the [Tool] multibinding so an install with no tools still resolves an empty set.
 * Tool packs are contributed elsewhere with `@Binds @IntoSet` or `@Provides @IntoSet`.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AssistantToolsModule {
    @Multibinds
    abstract fun assistantTools(): Set<Tool>
}
