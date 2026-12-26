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
internal suspend fun contactsPrewarmAllowed(context: Context, settings: AssistantSettings): Boolean =
    contactsPrewarmBlocker(context, settings) == null

/** Content-free log reason why [contactsPrewarmAllowed] is false; null when it is true. */
internal suspend fun contactsPrewarmBlocker(context: Context, settings: AssistantSettings): String? {
    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
        PackageManager.PERMISSION_GRANTED
    if (!granted) return CONTACTS_PERMISSION_MISSING
    if (!settings.voiceEnabled()) return "voice_off"
    if (!settings.agentEnabled() && settings.voiceLanguage().offline) return "assistant_off"
    return null
}

/** The [contactsPrewarmBlocker] reason for a missing `READ_CONTACTS` grant. */
internal const val CONTACTS_PERMISSION_MISSING = "no_contacts_permission"
