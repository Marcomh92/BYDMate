package com.bydmate.app.voice.online

import com.bydmate.app.R
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage

/** One selectable online STT model. [tier] is presentational grouping only. */
data class SttModelOption(val id: String, val tier: SpeechModelTier, val labelRes: Int)

/**
 * One online STT provider: display strings, key gate and selectable models. Mirrors
 * [OnlineProvider] (TTS): adding a provider is a descriptor here plus its [OnlineSttClient]
 * registration, not edits across the app.
 *
 * [keyPrefs] lists every settings key the provider needs (all must be set and non-blank, matching
 * [com.bydmate.app.agent.LlmConnectionResolver]).
 */
data class SttProvider(
    val id: String,
    val labelRes: Int,
    val hintRes: Int,
    val keyPrefs: List<String>,
    val models: List<SttModelOption>,
    val defaultModel: String,
)

/**
 * Single source of truth for the online STT providers, their selectable models and key gates.
 * Pure data; no Android calls, no I/O.
 */
object SttProviderCatalog {
    const val SOURCE_AUTO = "auto"
    const val ID_OPENROUTER = "openrouter"
    const val ID_GOOGLE = "google"

    /** Pseudo-model: the client's per-language default picks the concrete OpenRouter model. */
    const val MODEL_AUTO = "auto"
    /** Pseudo-model: use the Google connection's own chat model (prompted transcription path). */
    const val MODEL_CHAT = "chat"

    const val OR_WHISPER_TURBO_MODEL = "openai/whisper-large-v3-turbo"
    const val OR_GPT_TRANSCRIBE_MODEL = "openai/gpt-transcribe"
    const val OR_GEMINI_TRANSCRIBE_MODEL = "google/gemini-3.5-transcribe"
    const val OR_MAI_TRANSCRIBE_MODEL = "microsoft/mai-transcribe-2"
    const val OR_PARAKEET_MODEL = "nvidia/parakeet-tdt-0.6b-v3"

    /**
     * Legacy fast model the OpenRouter client still defaults to for its `FAST_LANGUAGES`.
     * Deprecated upstream (shutdown 2027-02-26): not offered in the selector, kept only as the
     * existing automatic default for those languages.
     */
    const val OR_GPT4O_MINI_MODEL = "openai/gpt-4o-mini-transcribe"

    private val OPENROUTER_MODELS = listOf(
        SttModelOption(MODEL_AUTO, SpeechModelTier.FAST, R.string.settings_stt_online_model_auto),
        SttModelOption(
            OR_WHISPER_TURBO_MODEL,
            SpeechModelTier.FAST,
            R.string.settings_stt_online_model_whisper_turbo,
        ),
        SttModelOption(OR_PARAKEET_MODEL, SpeechModelTier.FAST, R.string.settings_stt_online_model_parakeet),
        SttModelOption(
            OR_GPT_TRANSCRIBE_MODEL,
            SpeechModelTier.QUALITY,
            R.string.settings_stt_online_model_gpt_transcribe,
        ),
        SttModelOption(
            OR_GEMINI_TRANSCRIBE_MODEL,
            SpeechModelTier.QUALITY,
            R.string.settings_stt_online_model_gemini_transcribe,
        ),
        SttModelOption(OR_MAI_TRANSCRIBE_MODEL, SpeechModelTier.QUALITY, R.string.settings_stt_online_model_mai),
    )

    private val GOOGLE_MODELS = listOf(
        SttModelOption(MODEL_CHAT, SpeechModelTier.FAST, R.string.settings_stt_online_model_chat),
    )

    /** Ordered by Auto fallback priority: the first ready provider wins (OpenRouter before Google). */
    val ALL: List<SttProvider> = listOf(
        SttProvider(
            id = ID_OPENROUTER,
            labelRes = R.string.settings_stt_provider_openrouter,
            hintRes = R.string.settings_stt_provider_openrouter_hint,
            keyPrefs = listOf(SettingsRepository.KEY_OPENROUTER_API_KEY, SettingsRepository.KEY_OPENROUTER_MODEL),
            models = OPENROUTER_MODELS,
            defaultModel = MODEL_AUTO,
        ),
        SttProvider(
            id = ID_GOOGLE,
            labelRes = R.string.settings_stt_provider_google,
            hintRes = R.string.settings_stt_provider_google_hint,
            keyPrefs = listOf(SettingsRepository.KEY_GOOGLE_API_KEY),
            models = GOOGLE_MODELS,
            defaultModel = MODEL_CHAT,
        ),
    )

    fun byId(id: String?): SttProvider? = ALL.firstOrNull { it.id == id }

    /** Pref key holding the provider's selected model (`stt_model_<providerId>`). */
    fun modelPref(providerId: String): String = "stt_model_$providerId"

    /** Valid stored model id for [providerId], falling back to that provider's default. */
    fun resolveModel(providerId: String, stored: String?): String {
        val provider = byId(providerId) ?: return ""
        return provider.models.firstOrNull { it.id == stored }?.id ?: provider.defaultModel
    }

    /** True when every key pref the provider needs is set, as reported by [isSet]. */
    fun keysSatisfied(providerId: String, isSet: (String) -> Boolean): Boolean =
        byId(providerId)?.keyPrefs?.all(isSet) == true

    /** Resolves a stored `stt_source` value: a known provider id, else [SOURCE_AUTO]. */
    fun resolveSource(stored: String?): String =
        ALL.firstOrNull { it.id == stored }?.id ?: SOURCE_AUTO
}
