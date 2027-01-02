package com.bydmate.app.di

import com.bydmate.app.media.AndroidChannelVolumes
import com.bydmate.app.media.ChannelVolumes
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the stream volumes behind the channel volumes dialog in Settings. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ChannelVolumesModule {

    @Binds
    abstract fun bindChannelVolumes(impl: AndroidChannelVolumes): ChannelVolumes
}
