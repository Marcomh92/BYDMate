package com.bydmate.app.voice.online

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage

/** Latency/quality character of a selectable online model. Purely presentational grouping. */
enum class SpeechModelTier { FAST, QUALITY }

/**
 * One selectable model of an online TTS provider. [streaming] says the transport can stream
 * (capability may still degrade per transport, e.g. Gemini over OpenRouter is unary).
 */
data class SpeechModelOption(
    val id: String,
    val tier: SpeechModelTier,
    val streaming: Boolean,
    val sampleRate: Int,
)

/**
 * Everything the UI, policy, backup probe and diagnostics need to know about one online TTS
 * provider. Adding a provider means adding a descriptor here, not editing ten `when` branches.
 *
 * [keyPrefs] lists the settings keys that satisfy the provider (any one non-blank is enough);
 * [languages] null means every assistant language is supported. [enabled] false hides the provider
 * from every user-facing surface and keeps it from being resolved as the active source; its
 * backend and data stay in place so a single flag flip re-enables it.
 */
data class OnlineProvider(
    val id: String,
    val label: String,
    val keyPrefs: List<String>,
    val models: List<SpeechModelOption>,
    val defaultModel: String,
    val selectableVoices: Boolean,
    val languages: Set<String>?,
    val streaming: Boolean,
    val enabled: Boolean = true,
)

/**
 * Single source of truth for the online TTS providers, their models and their key gates.
 * Pure data; no Android calls, no I/O.
 */
object OnlineProviderCatalog {
    const val GEMINI = "gemini"
    const val CHIRP = "chirp"
    const val SEED = "seed"
    const val MINIMAX = "minimax"
    const val ELEVENLABS = "elevenlabs"

    // Bare Google AI Studio ids. The streaming transport (`:streamGenerateContent`) is
    // Google-direct only; OpenRouter serves the same models behind a `google/` vendor prefix
    // (see OpenRouterTtsBackend.openRouterModelId).
    const val GEMINI_QUALITY_MODEL = "gemini-3.8-flash-tts"
    const val GEMINI_FAST_MODEL = "gemini-3.8-flash-lite-tts"

    /** Chirp 3: HD is one model on the Cloud Text-to-Speech REST wire. */
    const val CHIRP_MODEL = "chirp3-hd"

    /** Languages Cloud Text-to-Speech exposes Chirp 3: HD voices for (KK and UZ absent). */
    val CHIRP_LANGUAGES: Set<String> = setOf("ru", "en", "es", "pl", "ro", "uk", "ar", "de", "tr", "nl")

    const val SEED_MODEL = "bytedance-seed/seed-tts-3-0"
    const val MINIMAX_MODEL = "speech-2.8-turbo"

    const val ELEVEN_FLASH_MODEL = "eleven_flash_v2_5"
    const val ELEVEN_QUALITY_MODEL = "eleven_multilingual_v2"

    /** Languages Seed's multilingual voices speak (mirrors the voice catalog). */
    val SEED_LANGUAGES: Set<String> = setOf("ru", "en", "es", "pl", "ro", "uk", "ar", "de", "tr")

    /** Sample rate shared by every selectable streaming/unary model in this catalog. */
    const val SAMPLE_RATE = 24_000

    // Default first, matching the model card's ordering.
    private val GEMINI_MODELS = listOf(
        SpeechModelOption(GEMINI_FAST_MODEL, SpeechModelTier.FAST, streaming = true, SAMPLE_RATE),
        SpeechModelOption(GEMINI_QUALITY_MODEL, SpeechModelTier.QUALITY, streaming = true, SAMPLE_RATE),
    )

    private val CHIRP_MODELS = listOf(
        // Presentational flag: the flag marks the transport; REST text:synthesize is unary.
        SpeechModelOption(CHIRP_MODEL, SpeechModelTier.QUALITY, streaming = false, SAMPLE_RATE),
    )

    private val SEED_MODELS = listOf(
        SpeechModelOption(SEED_MODEL, SpeechModelTier.QUALITY, streaming = false, SAMPLE_RATE),
    )

    private val MINIMAX_MODELS = listOf(
        SpeechModelOption(MINIMAX_MODEL, SpeechModelTier.QUALITY, streaming = true, SAMPLE_RATE),
    )

    private val ELEVEN_MODELS = listOf(
        SpeechModelOption(ELEVEN_FLASH_MODEL, SpeechModelTier.FAST, streaming = true, SAMPLE_RATE),
        SpeechModelOption(ELEVEN_QUALITY_MODEL, SpeechModelTier.QUALITY, streaming = true, SAMPLE_RATE),
    )

    val ALL: List<OnlineProvider> = listOf(
        OnlineProvider(
            id = GEMINI,
            label = "Gemini",
            keyPrefs = listOf(SettingsRepository.KEY_OPENROUTER_API_KEY, SettingsRepository.KEY_GOOGLE_API_KEY),
            models = GEMINI_MODELS,
            defaultModel = GEMINI_FAST_MODEL,
            selectableVoices = true,
            languages = null,
            streaming = true,
        ),
        OnlineProvider(
            id = CHIRP,
            label = "Chirp 3: HD",
            keyPrefs = listOf(SettingsRepository.KEY_GOOGLE_API_KEY),
            models = CHIRP_MODELS,
            defaultModel = CHIRP_MODEL,
            selectableVoices = true,
            languages = CHIRP_LANGUAGES,
            streaming = false,
            // Cloud Text-to-Speech answers 401 CREDENTIALS_MISSING to API keys (OAuth only);
            // Gemini serves the same voices. Set true once the app has OAuth/service-account auth.
            enabled = false,
        ),
        OnlineProvider(
            id = SEED,
            label = "Seed",
            keyPrefs = listOf(SettingsRepository.KEY_OPENROUTER_API_KEY),
            models = SEED_MODELS,
            defaultModel = SEED_MODEL,
            selectableVoices = true,
            languages = SEED_LANGUAGES,
            streaming = false,
        ),
        OnlineProvider(
            id = MINIMAX,
            label = "MiniMax",
            keyPrefs = listOf(SettingsRepository.KEY_MINIMAX_TTS_KEY),
            models = MINIMAX_MODELS,
            defaultModel = MINIMAX_MODEL,
            selectableVoices = false,
            languages = setOf("ru"),
            streaming = true,
        ),
        OnlineProvider(
            id = ELEVENLABS,
            label = "ElevenLabs",
            keyPrefs = listOf(SettingsRepository.KEY_ELEVENLABS_API_KEY),
            models = ELEVEN_MODELS,
            defaultModel = ELEVEN_FLASH_MODEL,
            selectableVoices = true,
            languages = null,
            streaming = true,
        ),
    )

    fun byId(id: String): OnlineProvider? = ALL.firstOrNull { it.id == id }

    /** Providers the user can see and select; excludes those with [OnlineProvider.enabled] false. */
    val VISIBLE: List<OnlineProvider> = ALL.filter { it.enabled }

    /** True when [id] names a known online provider, hidden or not (backend wiring, key gates). */
    fun isOnline(id: String): Boolean = byId(id) != null

    /** Providers that expose a per-gender voice picker. */
    val voiceSelectableSources: List<String> = ALL.filter { it.selectableVoices }.map { it.id }

    fun models(id: String): List<SpeechModelOption> = byId(id)?.models.orEmpty()

    fun defaultModel(id: String): String = byId(id)?.defaultModel.orEmpty()

    /** Preference key holding the chosen model for [id]. */
    fun modelPref(id: String): String = "tts_model_$id"

    /** Stored model for [id] when it still exists in the catalog, else the default. */
    fun resolveModel(id: String, stored: String?): String =
        models(id).firstOrNull { it.id == stored }?.id ?: defaultModel(id)

    fun modelOption(id: String, model: String?): SpeechModelOption? =
        models(id).firstOrNull { it.id == model } ?: models(id).firstOrNull { it.id == defaultModel(id) }

    /** True when the provider can speak [language] (null language set = every language). */
    fun supportsLanguage(id: String, language: VoiceLanguage): Boolean {
        val provider = byId(id) ?: return false
        return provider.languages == null || language.code in provider.languages
    }

    /** Settings keys that would satisfy [id]; empty for an unknown provider. */
    fun keyPrefs(id: String): List<String> = byId(id)?.keyPrefs.orEmpty()

    /** True when at least one of [id]'s declared key prefs is reported set by [isSet]. */
    fun keysSatisfied(id: String, isSet: (String) -> Boolean): Boolean =
        keyPrefs(id).any(isSet)
}
