package com.bydmate.app.ui.settings

import com.bydmate.app.phonelink.LinkFirstExchange
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Exposes the singleton [LinkFirstExchange] to [SettingsViewModel] so capture-setting changes
 * can be pushed to a connected phone without changing the ViewModel constructor.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AssistantV3LinkPushEntryPoint {
    fun linkFirstExchange(): LinkFirstExchange
}
