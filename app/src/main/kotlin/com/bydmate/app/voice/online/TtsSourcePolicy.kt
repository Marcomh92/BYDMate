package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage

/** True when [id] names an online provider the user can currently select (not hidden). */
fun isVisibleOnlineSource(id: String): Boolean = OnlineProviderCatalog.VISIBLE.any { it.id == id }

/** Maps a stored source naming a hidden online provider (e.g. legacy "chirp") to Gemini; any other value is returned as is. */
fun visibleTtsSource(stored: String): String =
    if (OnlineProviderCatalog.isOnline(stored) && !isVisibleOnlineSource(stored)) OnlineVoiceCatalog.GEMINI else stored

/**
 * Resolves the runtime TTS source for [stored], [gender] and [language], falling back to
 * [OnlineVoiceCatalog.GEMINI] when the stored source cannot speak [language] (e.g. after a
 * backup restore or mid-change) or when it names a hidden provider (see
 * [OnlineProvider.enabled]). Pure; never writes preferences.
 *
 * Seed is voice-specific (most of its voices are Russian-only even though the provider itself is
 * multilingual), so it keeps the per-voice check; every other provider declares its languages in
 * [OnlineProviderCatalog].
 */
fun effectiveTtsSource(
    stored: String,
    gender: TtsGender,
    language: VoiceLanguage,
): String = when {
    stored == TtsRouter.OFFLINE ->
        if (TtsVoiceCatalog.ALL.any { it.speaks(language) }) stored else OnlineVoiceCatalog.GEMINI
    stored == OnlineVoiceCatalog.SEED ->
        if (OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, gender, language).isEmpty()) {
            OnlineVoiceCatalog.GEMINI
        } else {
            stored
        }
    visibleTtsSource(stored) != stored -> OnlineVoiceCatalog.GEMINI
    OnlineProviderCatalog.isOnline(stored) ->
        if (OnlineProviderCatalog.supportsLanguage(stored, language)) stored else OnlineVoiceCatalog.GEMINI
    else -> stored
}
