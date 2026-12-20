@file:Suppress("MatchingDeclarationName") // the LanguageNeed enum plus the top-level languageNeeds helper

package com.bydmate.app.ui.settings

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.isVisibleOnlineSource

/** What is still missing on disk or in settings for the selected assistant language to work. */
enum class LanguageNeed {
    RECOGNITION_MODEL,
    SPEECH_DETECTOR,
    CLOUD_KEY,
    VOICE,
}

/** Reports what needs to be downloaded or configured before [language] is ready to use.
 *  For an online TTS source the cloud key requirement comes from [OnlineProviderCatalog]'s
 *  declared key prefs (each provider owns its key gate); an offline source with an online-only
 *  language still needs a cloud agent key, satisfied by OpenRouter or Google AI Studio. */
@Suppress("LongParameterList")
fun languageNeeds(
    language: VoiceLanguage,
    openRouterKeySet: Boolean,
    googleKeySet: Boolean = false,
    asrReady: Set<String>,
    vadReady: Boolean,
    ttsSource: String,
    ttsVoice: String,
    ttsReady: Set<String>,
    elevenLabsKeySet: Boolean = false,
    minimaxKeySet: Boolean = false,
): List<LanguageNeed> = buildList {
    addAsrNeed(language, asrReady, vadReady)
    val keySet: (String) -> Boolean = { pref ->
        when (pref) {
            SettingsRepository.KEY_OPENROUTER_API_KEY -> openRouterKeySet
            SettingsRepository.KEY_GOOGLE_API_KEY -> googleKeySet
            SettingsRepository.KEY_MINIMAX_TTS_KEY -> minimaxKeySet
            SettingsRepository.KEY_ELEVENLABS_API_KEY -> elevenLabsKeySet
            else -> false
        }
    }
    val needsCloudKeyForTts = isVisibleOnlineSource(ttsSource)
    if ((!language.offline || needsCloudKeyForTts) && !cloudKeyReady(ttsSource, openRouterKeySet, googleKeySet, keySet)) {
        add(LanguageNeed.CLOUD_KEY)
    }
    addVoiceNeed(language, ttsSource, ttsVoice, ttsReady)
}

private fun MutableList<LanguageNeed>.addAsrNeed(
    language: VoiceLanguage,
    asrReady: Set<String>,
    vadReady: Boolean,
) {
    val asrSpec = AsrModelSpec.runnableForLanguage(language) { it.id in asrReady }
    if (asrSpec != null && asrSpec.id !in asrReady) {
        add(LanguageNeed.RECOGNITION_MODEL)
    } else if (!vadReady) {
        // ASR model download bundles VAD, so ask for VAD alone only when no ASR model download is pending.
        add(LanguageNeed.SPEECH_DETECTOR)
    }
}

private fun cloudKeyReady(
    ttsSource: String,
    openRouterKeySet: Boolean,
    googleKeySet: Boolean,
    keySet: (String) -> Boolean,
): Boolean =
    if (isVisibleOnlineSource(ttsSource)) {
        OnlineProviderCatalog.keysSatisfied(ttsSource, keySet)
    } else {
        openRouterKeySet || googleKeySet
    }

private fun MutableList<LanguageNeed>.addVoiceNeed(
    language: VoiceLanguage,
    ttsSource: String,
    ttsVoice: String,
    ttsReady: Set<String>,
) {
    if (ttsSource != TtsRouter.OFFLINE || TtsVoiceCatalog.ALL.none { it.speaks(language) }) return
    val voice = TtsVoiceCatalog.byId(ttsVoice)
    if (!voice.speaks(language) || voice.id !in ttsReady) {
        add(LanguageNeed.VOICE)
    }
}
