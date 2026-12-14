package com.bydmate.app.di

import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.ui.overlay.ChoiceOverlayManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the overlay-backed "pick one" renderer behind the testable port. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ChoicePresenterModule {
    @Binds
    @Singleton
    abstract fun choicePresenter(impl: ChoiceOverlayManager): ChoicePresenter
}
