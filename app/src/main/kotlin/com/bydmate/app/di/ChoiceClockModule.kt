package com.bydmate.app.di

import android.os.SystemClock
import com.bydmate.app.agent.choice.ChoiceClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the monotonic clock the choice-session TTL runs on. */
@Module
@InstallIn(SingletonComponent::class)
object ChoiceClockModule {
    @Provides
    @Singleton
    fun choiceClock(): ChoiceClock = ChoiceClock { SystemClock.elapsedRealtime() }
}
