package com.bydmate.app.assistant.services

import android.content.Context
import android.util.Log
import com.bydmate.app.voice.VoiceLanguage

/**
 * Voice language selected in settings, or [VoiceLanguage.RU] when the preference is missing or
 * unreadable.
 *
 * [logTag] names the calling service in the warning logged for an unreadable preference.
 */
@Suppress("TooGenericExceptionCaught") // an unreadable preference falls back to the default voice language
internal fun currentVoiceLanguage(context: Context, logTag: String): VoiceLanguage = try {
    VoiceLanguage.fromCode(
        context.getSharedPreferences(VOICE_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(VoiceLanguage.PREF_KEY, null),
    )
} catch (error: Exception) {
    Log.w(logTag, "voice language read failed: ${error.javaClass.simpleName}")
    VoiceLanguage.RU
}

private const val VOICE_PREFS_NAME = "voice"
