@file:Suppress("MatchingDeclarationName") // the LanguageNeed enum plus the top-level languageNeeds helper

package com.bydmate.app.ui.settings

import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter

/** What is still missing on disk or in settings for the selected assistant language to work. */
enum class LanguageNeed {
    RECOGNITION_MODEL,
    SPEECH_DETECTOR,
    CLOUD_KEY,
    VOICE,
}

/** Reports what needs to be downloaded or configured before [language] is ready to use.
 *  A cloud key means either provider: the Gemini voice and the cloud agent accept the Google AI
 *  Studio key as well as OpenRouter, while Seed still rides OpenRouter only. */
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
): List<LanguageNeed> = buildList {
    val asrSpec = AsrModelSpec.runnableForLanguage(language) { it.id in asrReady }
    if (asrSpec != null && asrSpec.id !in asrReady) {
        add(LanguageNeed.RECOGNITION_MODEL)
    } else if (!vadReady) {
        // ASR model download bundles VAD, so ask for VAD alone only when no ASR model download is pending.
        add(LanguageNeed.SPEECH_DETECTOR)
    }
    val needsCloudKeyForTts = ttsSource == OnlineVoiceCatalog.GEMINI || ttsSource == OnlineVoiceCatalog.SEED
    val cloudKeyReady = if (ttsSource == OnlineVoiceCatalog.SEED) {
        openRouterKeySet
    } else {
        openRouterKeySet || googleKeySet
    }
    if ((!language.offline || needsCloudKeyForTts) && !cloudKeyReady) {
        add(LanguageNeed.CLOUD_KEY)
    }
    if (ttsSource == TtsRouter.OFFLINE && TtsVoiceCatalog.ALL.any { it.speaks(language) }) {
        val voice = TtsVoiceCatalog.byId(ttsVoice)
        if (!voice.speaks(language) || voice.id !in ttsReady) {
            add(LanguageNeed.VOICE)
        }
    }
}
