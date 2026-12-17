package com.bydmate.app.di

import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.agent.cards.CardSurfaceArbiter
import com.bydmate.app.agent.choice.ChoiceSurfaceArbiter
import com.bydmate.app.ui.overlay.CardOverlayManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the overlay-backed card renderer and the choice-surface broker behind their testable ports. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CardPresenterModule {
    @Binds
    @Singleton
    abstract fun cardPresenter(impl: CardOverlayManager): CardPresenter

    @Binds
    @Singleton
    abstract fun choiceSurfaceArbiter(impl: CardSurfaceArbiter): ChoiceSurfaceArbiter
}
