package com.bydmate.app.di

import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.data.automation.AndroidNavigationUriLauncher
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the Android implementation of the navigation launch port. */
@Module
@InstallIn(SingletonComponent::class)
abstract class NavigationModule {

    @Binds
    @Singleton
    abstract fun navigationUriLauncher(impl: AndroidNavigationUriLauncher): NavigationUriLauncher
}
