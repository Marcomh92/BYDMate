package com.bydmate.app.di

import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.ui.overlay.CardOverlayManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the overlay-backed information-card renderer behind the testable port. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CardPresenterModule {
    @Binds
    @Singleton
    abstract fun cardPresenter(impl: CardOverlayManager): CardPresenter
}
