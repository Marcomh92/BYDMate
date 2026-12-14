package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage

/**
 * Resolves the runtime TTS source for [stored], [gender] and [language], falling back to
 * [OnlineVoiceCatalog.GEMINI] when the stored source cannot speak [language] (e.g. after a
 * backup restore or mid-change). Pure; never writes preferences.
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
    OnlineProviderCatalog.isOnline(stored) ->
        if (OnlineProviderCatalog.supportsLanguage(stored, language)) stored else OnlineVoiceCatalog.GEMINI
    else -> stored
}
