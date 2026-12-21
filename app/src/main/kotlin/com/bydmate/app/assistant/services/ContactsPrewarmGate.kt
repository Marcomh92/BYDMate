package com.bydmate.app.assistant.services

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.bydmate.app.assistant.core.AssistantSettings

/**
 * True when the contacts prewarmer may read the phonebooks for an assistant voice session.
 *
 * Prewarming requires `READ_CONTACTS` and an assistant that runs for voice: the `voice_enabled`
 * master switch is on and the engine-off check of `AssistantEngine` does not disable the
 * assistant for the selected voice language (`agentEnabled() || !voiceLanguage().offline`).
 * Without the permission every provider read would only fail, and with the assistant off the
 * prewarm would fetch contacts no session can use.
 */
internal suspend fun contactsPrewarmAllowed(context: Context, settings: AssistantSettings): Boolean {
    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
        PackageManager.PERMISSION_GRANTED
    if (!granted) return false
    if (!settings.voiceEnabled()) return false
    return settings.agentEnabled() || !settings.voiceLanguage().offline
}
