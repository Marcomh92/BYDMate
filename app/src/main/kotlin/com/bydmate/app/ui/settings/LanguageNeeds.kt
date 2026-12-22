@file:Suppress("MatchingDeclarationName") // the LanguageNeed enum plus the top-level languageNeeds helper

package com.bydmate.app.ui.settings

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.SttRoute
import com.bydmate.app.voice.SttRouteResolver
import com.bydmate.app.voice.SttSelection
import com.bydmate.app.voice.SttUnavailableReason
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.defaultSttSelection
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.SttProviderCatalog
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.isVisibleOnlineSource
import com.bydmate.app.voice.sttSelectionOf

/** What is still missing on disk or in settings for the selected assistant language to work. */
enum class LanguageNeed {
    RECOGNITION_MODEL,
    SPEECH_DETECTOR,
    CLOUD_KEY,
    VOICE,
}

/** Reports what needs to be downloaded or configured before [language] is ready to use.
 *  Recognition needs check the offline target first (explicit selection or the Auto baseline
 *  target, via [SttRouteResolver.offlineTarget]): while that local model is missing,
 *  [LanguageNeed.RECOGNITION_MODEL] is reported even when a cloud key is configured, because
 *  setup keeps offering the local download while the runtime Auto route may already use cloud.
 *  When the offline target is present or the language has none, the runtime
 *  [SttRouteResolver] route decides between [LanguageNeed.CLOUD_KEY] and
 *  [LanguageNeed.RECOGNITION_MODEL]. For an online TTS source the cloud key requirement comes
 *  from [OnlineProviderCatalog]'s declared key prefs (each provider owns its key gate); an
 *  offline source with an online-only language still needs a cloud agent key, satisfied by
 *  OpenRouter or Google AI Studio. */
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
    stt: SttSelection = defaultSttSelection(liveTranscription = false),
): List<LanguageNeed> = buildList {
    val providerReady: (String) -> Boolean = providerGate(openRouterKeySet, googleKeySet)
    addAsrNeed(language, asrReady, vadReady, providerReady, stt)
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
}.distinct()

/** Builds the single [SttSelection] snapshot from a loaded [SettingsUiState]. */
internal fun SettingsUiState.toSttSelection(
    liveTranscription: Boolean = assistantLiveTranscription,
): SttSelection = sttSelectionOf(
    offlineChoice = sttOfflineChoice,
    source = sttSource,
    modelForProvider = { id -> sttOnlineModels[id] ?: "" },
    localFallback = sttLocalFallback,
    liveTranscription = liveTranscription,
)

/** True when [providerId]'s catalog-declared keys are all present in this state. */
internal fun SettingsUiState.sttProviderReady(providerId: String): Boolean =
    providerGate(openRouterConfigured, googleConfigured)(providerId)

/** Resolves the live STT route for [language] from a loaded [SettingsUiState] snapshot. */
internal fun sttRouteFor(language: VoiceLanguage, state: SettingsUiState): SttRoute =
    SttRouteResolver.resolve(
        language = language,
        selection = state.toSttSelection(),
        isReady = { it.id in state.asrReady },
        providerReady = state::sttProviderReady,
    )

/**
 * Offline model setup/language-needs should show for [language] (explicit choice or Auto
 * baseline target even before download); null for cloud-only languages and forced cloud.
 */
internal fun sttOfflineTargetFor(language: VoiceLanguage, state: SettingsUiState): AsrModelSpec? =
    SttRouteResolver.offlineTarget(
        language = language,
        selection = state.toSttSelection(),
        isReady = { it.id in state.asrReady },
    )

private fun prefConfigured(
    pref: String,
    openRouterConfigured: Boolean,
    googleConfigured: Boolean,
): Boolean = when (pref) {
    SettingsRepository.KEY_OPENROUTER_API_KEY,
    SettingsRepository.KEY_OPENROUTER_MODEL -> openRouterConfigured
    SettingsRepository.KEY_GOOGLE_API_KEY -> googleConfigured
    else -> false
}

private fun providerGate(
    openRouterConfigured: Boolean,
    googleConfigured: Boolean,
): (String) -> Boolean = { providerId ->
    SttProviderCatalog.keysSatisfied(providerId) { pref ->
        prefConfigured(pref, openRouterConfigured, googleConfigured)
    }
}

private fun MutableList<LanguageNeed>.addAsrNeed(
    language: VoiceLanguage,
    asrReady: Set<String>,
    vadReady: Boolean,
    providerReady: (String) -> Boolean,
    selection: SttSelection,
) {
    // Offline-first setup keeps offering the local download even when Auto runs on cloud.
    val target = SttRouteResolver.offlineTarget(language, selection) { it.id in asrReady }
    if (target != null && target.id !in asrReady) {
        add(LanguageNeed.RECOGNITION_MODEL)
    } else {
        when (val route = SttRouteResolver.resolve(language, selection, { it.id in asrReady }, providerReady)) {
            is SttRoute.Offline -> if (!route.ready) add(LanguageNeed.RECOGNITION_MODEL)
            is SttRoute.Cloud -> Unit
            is SttRoute.Unavailable ->
                if (route.reason == SttUnavailableReason.NO_CLOUD_KEY) add(LanguageNeed.CLOUD_KEY)
                else add(LanguageNeed.RECOGNITION_MODEL)
        }
    }
    if (LanguageNeed.RECOGNITION_MODEL !in this && !vadReady) {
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
