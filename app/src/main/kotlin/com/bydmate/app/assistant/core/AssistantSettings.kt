package com.bydmate.app.assistant.core

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.llm.LlmSettingsProvider
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.MediaAction
import com.bydmate.app.voice.SttOfflineSelection
import com.bydmate.app.voice.SttRouteResolver
import com.bydmate.app.voice.SttSelection
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceAudioPrefs
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.SttProviderCatalog
import java.util.Locale

/** Reasoning effort sent as provider extras (`assistant_reasoning_effort`, Section 4.20). */
enum class ReasoningEffort(val wire: String) {
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium");

    companion object {
        /** Maps a stored wire value to an effort; blank or unknown values fall back to [MINIMAL]. */
        fun fromWire(value: String?): ReasoningEffort =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: MINIMAL
    }
}

/** Reply length style (`assistant_reply_style`): System[0] `{REPLY_STYLE}` and the length backstop. */
enum class ReplyStyle(val wire: String) {
    BRIEF("brief"),
    NORMAL("normal");

    companion object {
        /** Maps a stored wire value to a style; blank or unknown values fall back to [BRIEF]. */
        fun fromWire(value: String?): ReplyStyle =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: BRIEF
    }
}

/** Card text size (`assistant_card_text_size`): Large scales card text by [AssistantSettings.CARD_TEXT_LARGE_SCALE]. */
enum class CardTextSize(val wire: String) {
    STANDARD("standard"),
    LARGE("large");

    companion object {
        /** Maps a stored wire value to a size; blank or unknown values fall back to [STANDARD]. */
        fun fromWire(value: String?): CardTextSize =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: STANDARD
    }
}

/**
 * Preferred placement of assistant cards relative to the pill/dialog (`assistant_card_position`):
 * below the dialog (default), above it, or to its left or right.
 */
enum class AssistantCardPosition(val wire: String) {
    BELOW("below"),
    ABOVE("above"),
    LEFT("left"),
    RIGHT("right");

    companion object {
        /** Maps a stored wire value to a position; blank or unknown values fall back to [BELOW]. */
        fun fromWire(value: String?): AssistantCardPosition =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: BELOW
    }
}

/**
 * Typed access to the assistant settings (Section 4.20).
 *
 * All new keys live in the `voice` SharedPreferences file; kept keys that already lived in the
 * Room settings table (`google_model`, `poi_source`, API keys, LLM connection slots, connector,
 * `agent_enabled`) are read through [SettingsRepository] and their getters are suspending. The
 * stored value is validated on every read: out-of-range numbers are clamped and unknown discrete
 * values fall back to their default, so a corrupt or old value never breaks the engine.
 *
 * [LlmSettingsProvider]: [reasoningEffort] answers the transport's reasoning-effort boundary from
 * `assistant_reasoning_effort`.
 *
 * Model-facing settings (AV-15): [modelFacingSignature] snapshots every setting that shapes the
 * session's system messages (reply style, proactive memory, cards on/off, language, persona
 * name/character/gender and "Earlier today"). [ConversationStore] compares it on every turn and
 * starts a new conversation when it changed, so those settings apply from the next conversation
 * while every other setting applies immediately.
 */
@Suppress("TooManyFunctions") // typed getters and setters for every Section 4.20 key
class AssistantSettings(
    private val prefs: SharedPreferences,
    private val settingsRepository: SettingsRepository? = null,
) : LlmSettingsProvider {

    // --- Model and reasoning ---

    /**
     * The `assistant_reasoning_effort` setting as a typed value (default [ReasoningEffort.MINIMAL]).
     */
    fun reasoningEffortSetting(): ReasoningEffort = ReasoningEffort.fromWire(readStringOrNull(KEY_REASONING_EFFORT))

    /** Stores the reasoning effort; the transport reads it from [reasoningEffort]. */
    fun setReasoningEffort(effort: ReasoningEffort) {
        putString(KEY_REASONING_EFFORT, effort.wire)
    }

    /** Transport boundary: the stored effort's wire value (`minimal`, `low` or `medium`). */
    override suspend fun reasoningEffort(): String = reasoningEffortSetting().wire

    /**
     * The `google_model` setting (Google direct connection), or [LlmConnectionResolver.DEFAULT_GOOGLE_MODEL]
     * when the stored value is blank.
     */
    suspend fun googleModel(): String =
        roomString(SettingsRepository.KEY_GOOGLE_MODEL).trim().ifBlank { DEFAULT_GOOGLE_MODEL }

    // --- Conversation ---

    /** `assistant_idle_minutes`: how long an idle conversation lives, clamped to [MIN_IDLE_MINUTES]..[MAX_IDLE_MINUTES]. */
    fun idleMinutes(): Int = readInt(KEY_IDLE_MINUTES, DEFAULT_IDLE_MINUTES).coerceIn(MIN_IDLE_MINUTES, MAX_IDLE_MINUTES)

    /** Stores the idle timeout in minutes, clamped to [MIN_IDLE_MINUTES]..[MAX_IDLE_MINUTES]; returns the stored value. */
    fun setIdleMinutes(minutes: Int): Int {
        val value = minutes.coerceIn(MIN_IDLE_MINUTES, MAX_IDLE_MINUTES)
        putInt(KEY_IDLE_MINUTES, value)
        return value
    }

    /** `assistant_follow_up_sec`: mic time after a statement; one of [FOLLOW_UP_SECONDS], else the default 8 s. */
    fun followUpSeconds(): Int = normalizeFollowUpSeconds(readInt(KEY_FOLLOW_UP_SEC, DEFAULT_FOLLOW_UP_SEC))

    /** Stores the follow-up listening time; values outside [FOLLOW_UP_SECONDS] are stored as the default 8 s. */
    fun setFollowUpSeconds(seconds: Int): Int {
        val value = normalizeFollowUpSeconds(seconds)
        putInt(KEY_FOLLOW_UP_SEC, value)
        return value
    }

    /**
     * `assistant_silence_threshold_ms`: trailing silence that ends the driver's phrase and sends it
     * for recognition, clamped to [MIN_SILENCE_THRESHOLD_MS]..[MAX_SILENCE_THRESHOLD_MS].
     */
    fun silenceThresholdMs(): Int =
        runCatching { readInt(KEY_SILENCE_THRESHOLD_MS, DEFAULT_SILENCE_THRESHOLD_MS) }
            .getOrDefault(DEFAULT_SILENCE_THRESHOLD_MS)
            .coerceIn(MIN_SILENCE_THRESHOLD_MS, MAX_SILENCE_THRESHOLD_MS)

    /** Stores the silence threshold in milliseconds, clamped; returns the stored value. */
    fun setSilenceThresholdMs(milliseconds: Int): Int {
        val value = milliseconds.coerceIn(MIN_SILENCE_THRESHOLD_MS, MAX_SILENCE_THRESHOLD_MS)
        putInt(KEY_SILENCE_THRESHOLD_MS, value)
        return value
    }

    /** `assistant_live_transcription`: show interim recognized text while the driver speaks. */
    fun liveTranscriptionEnabled(): Boolean =
        runCatching { readBoolean(KEY_LIVE_TRANSCRIPTION, DEFAULT_LIVE_TRANSCRIPTION) }
            .getOrDefault(DEFAULT_LIVE_TRANSCRIPTION)

    /** Stores the live-transcription toggle. */
    fun setLiveTranscriptionEnabled(enabled: Boolean) {
        putBoolean(KEY_LIVE_TRANSCRIPTION, enabled)
    }

    // --- Speech-to-text model selection ---

    /** `stt_offline_model_<lang>`: offline choice for [language] (`auto`, `cloud` or a model id). */
    fun sttOfflineChoice(language: VoiceLanguage): String = sttOfflineChoiceFromPrefs(prefs, language)

    /** Stores the offline choice for [language]; unknown choices store `auto`; returns stored. */
    fun setSttOfflineChoice(language: VoiceLanguage, choice: String): String {
        val value = normalizeSttOfflineChoice(language, choice)
        putString(sttOfflineModelKey(language), value)
        return value
    }

    /** `stt_source`: online STT provider id (`openrouter`, `google`) or [SttProviderCatalog.SOURCE_AUTO]. */
    fun sttSource(): String = sttSourceFromPrefs(prefs)

    /** Stores the online STT provider choice; unknown ids store `auto`; returns stored. */
    fun setSttSource(source: String): String {
        val value = SttProviderCatalog.resolveSource(source)
        putString(KEY_STT_SOURCE, value)
        return value
    }

    /** `stt_model_<provider>`: validated online model id for [providerId] (default when unknown). */
    fun sttModel(providerId: String): String = sttModelFromPrefs(prefs, providerId)

    /** Stores the online model for [providerId]; unknown models store the provider default. */
    fun setSttModel(providerId: String, modelId: String): String {
        val value = SttProviderCatalog.resolveModel(providerId, modelId)
        if (value.isNotEmpty()) putString(SttProviderCatalog.modelPref(providerId), value)
        return value
    }

    /** `stt_local_fallback`: fall back to the ready local model when cloud transcription fails. */
    fun sttLocalFallbackEnabled(): Boolean = sttLocalFallbackFromPrefs(prefs)

    /** Stores the local-fallback toggle. */
    fun setSttLocalFallbackEnabled(enabled: Boolean) {
        putBoolean(KEY_STT_LOCAL_FALLBACK, enabled)
    }

    /** `assistant_wait_cue`: whether the Stage plays its one short wait phrase after [AssistantBudgets.WAIT_CUE_MS]. */
    fun waitCueEnabled(): Boolean = readBoolean(KEY_WAIT_CUE, true)

    /** Stores the wait cue setting. */
    fun setWaitCueEnabled(enabled: Boolean) {
        putBoolean(KEY_WAIT_CUE, enabled)
    }

    /**
     * `capture_navigator_text`: opt-in in-memory navigator text capture for the local
     * diagnostic dump; off by default and auto-off after 15 minutes.
     */
    fun captureNavigatorText(): Boolean = readBoolean(KEY_CAPTURE_NAVIGATOR_TEXT, false)

    /** Stores the navigator text capture opt-in; the caller starts or stops the in-memory holder. */
    fun setCaptureNavigatorText(enabled: Boolean) = putBoolean(KEY_CAPTURE_NAVIGATOR_TEXT, enabled)

    // --- Model-facing settings (apply from the next conversation, AV-15) ---

    /** `assistant_reply_style`: Brief (default) or Normal. */
    fun replyStyle(): ReplyStyle = ReplyStyle.fromWire(readStringOrNull(KEY_REPLY_STYLE))

    /** Stores the reply style (model-facing: applies from the next conversation). */
    fun setReplyStyle(style: ReplyStyle) {
        putString(KEY_REPLY_STYLE, style.wire)
    }

    /** `assistant_proactive_memory`: whether the agent saves lasting things without being asked. */
    fun proactiveMemory(): Boolean = readBoolean(KEY_PROACTIVE_MEMORY, true)

    /** Stores the proactive-memory toggle (model-facing: applies from the next conversation). */
    fun setProactiveMemory(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_MEMORY, enabled)
    }

    /** `assistant_cards`: card tools, default cards and confirmation cards are on. */
    fun cardsEnabled(): Boolean = readBoolean(KEY_CARDS, true)

    /** Stores the cards toggle (model-facing: applies from the next conversation). */
    fun setCardsEnabled(enabled: Boolean) {
        putBoolean(KEY_CARDS, enabled)
    }

    /**
     * A snapshot of every setting that shapes System[0] and System[1]: reply style, proactive
     * memory, cards on/off, language, the persona identity (name, character, gender) and
     * "Earlier today". [ConversationStore] compares it on every turn and starts a new
     * conversation when it changed, so the new values reach the model from the next
     * conversation while an existing session's system messages stay byte-stable (AV-08). The
     * name is appended last so arbitrary characters in it cannot alias a later field.
     */
    fun modelFacingSignature(): String = buildString {
        append("reply=").append(replyStyle().wire)
        append(";memory=").append(if (proactiveMemory()) "on" else "off")
        append(";cards=").append(if (cardsEnabled()) "on" else "off")
        append(";lang=").append(voiceLanguage().code)
        append(";persona=").append(agentPersona().id)
        append(";gender=").append(if (agentGender() == TtsGender.FEMALE) "f" else "m")
        append(";earlier=").append(if (earlierTodayEnabled()) "on" else "off")
        append(";name=").append(agentName())
    }

    /** True when [key] is one of the settings covered by [modelFacingSignature]. */
    fun isModelFacingKey(key: String): Boolean = key in MODEL_FACING_KEYS

    // --- Earlier today ---

    /** `assistant_earlier_today`: whether "earlier today" digests are recorded and shown to the model. */
    fun earlierTodayEnabled(): Boolean = readBoolean(KEY_EARLIER_TODAY, true)

    /** Stores the earlier-today toggle. */
    fun setEarlierTodayEnabled(enabled: Boolean) {
        putBoolean(KEY_EARLIER_TODAY, enabled)
    }

    // --- Cards ---

    /** `assistant_card_seconds`: visible time of entity and info cards; one of [CARD_SECONDS], else the default 15 s. */
    fun cardSeconds(): Int = normalizeCardSeconds(readInt(KEY_CARD_SECONDS, DEFAULT_CARD_SECONDS))

    /** Stores the card time; values outside [CARD_SECONDS] are stored as the default 15 s. */
    fun setCardSeconds(seconds: Int): Int {
        val value = normalizeCardSeconds(seconds)
        putInt(KEY_CARD_SECONDS, value)
        return value
    }

    /**
     * Visible time of one card in ms: "Card time", plus
     * [AssistantBudgets.LIST_CONFIRMATION_EXTRA_CARD_MS] for list and confirmation cards (Section 4.10).
     */
    fun cardTtlMs(isListOrConfirmation: Boolean): Long =
        cardSeconds() * 1_000L +
            if (isListOrConfirmation) AssistantBudgets.LIST_CONFIRMATION_EXTRA_CARD_MS else 0L

    /** `assistant_card_text_size`: Standard (default) or Large. */
    fun cardTextSize(): CardTextSize = CardTextSize.fromWire(readStringOrNull(KEY_CARD_TEXT_SIZE))

    /** Stores the card text size. */
    fun setCardTextSize(size: CardTextSize) {
        putString(KEY_CARD_TEXT_SIZE, size.wire)
    }

    /**
     * `assistant_card_position`: preferred side of the chat where cards open (default
     * [AssistantCardPosition.BELOW]). Visual only, so it applies immediately and is not
     * model-facing.
     */
    fun cardPosition(): AssistantCardPosition = AssistantCardPosition.fromWire(readStringOrNull(KEY_CARD_POSITION))

    /** Stores the preferred card position. */
    fun setCardPosition(value: AssistantCardPosition) {
        putString(KEY_CARD_POSITION, value.wire)
    }

    // --- Overlay pill position ---

    /**
     * Saved left edge of the floating assistant pill in pixels, or null when no position was
     * saved ([KEY_ORB_X_ABS] absent or still the [ORB_X_UNSET] sentinel).
     */
    fun pillX(): Int? = readInt(KEY_ORB_X_ABS, ORB_X_UNSET).takeIf { it != ORB_X_UNSET }

    /**
     * Saved top edge of the floating assistant pill in pixels, or null when no position was
     * saved ([KEY_ORB_Y] absent or still the [ORB_Y_UNSET] sentinel).
     */
    fun pillY(): Int? = readInt(KEY_ORB_Y, ORB_Y_UNSET).takeIf { it != ORB_Y_UNSET }

    /**
     * Stores the floating pill position in raw pixels; the overlay clamps it to the safe screen
     * area when restoring and dragging.
     */
    fun setPillPosition(x: Int, y: Int) {
        prefs.edit()
            .putInt(KEY_ORB_X_ABS, x)
            .putInt(KEY_ORB_Y, y)
            .apply()
    }

    // --- Calls ---

    /** `assistant_confirm_all_calls`: the gate always asks before dialing a call. */
    fun confirmAllCalls(): Boolean = readBoolean(KEY_CONFIRM_ALL_CALLS, false)

    /** Stores the "Always confirm calls" toggle. */
    fun setConfirmAllCalls(enabled: Boolean) {
        putBoolean(KEY_CONFIRM_ALL_CALLS, enabled)
    }

    /** `assistant_announce_calls`: the app speaks "Calling {name}" before dialing. */
    fun announceCalls(): Boolean = readBoolean(KEY_ANNOUNCE_CALLS, true)

    /** Stores the "Announce calls" toggle. */
    fun setAnnounceCalls(enabled: Boolean) {
        putBoolean(KEY_ANNOUNCE_CALLS, enabled)
    }

    // --- Memory ---

    /** `agent_memory_max_facts`: fact limit, clamped to [MIN_MEMORY_MAX_FACTS]..[MAX_MEMORY_MAX_FACTS]. */
    fun memoryMaxFacts(): Int = readInt(KEY_MEMORY_MAX_FACTS, DEFAULT_MEMORY_MAX_FACTS)
        .coerceIn(MIN_MEMORY_MAX_FACTS, MAX_MEMORY_MAX_FACTS)

    /** Stores the fact limit, clamped to [MIN_MEMORY_MAX_FACTS]..[MAX_MEMORY_MAX_FACTS]; returns the stored value. */
    fun setMemoryMaxFacts(count: Int): Int {
        val value = count.coerceIn(MIN_MEMORY_MAX_FACTS, MAX_MEMORY_MAX_FACTS)
        putInt(KEY_MEMORY_MAX_FACTS, value)
        return value
    }

    // --- Personality, language and voice (kept settings) ---

    /** `voice_language`: the driver's language for speech, System[0] and phrase catalogs (default Russian). */
    fun voiceLanguage(): VoiceLanguage = VoiceLanguage.fromCode(readStringOrNull(VoiceLanguage.PREF_KEY))

    /** Stores the voice language (model-facing: applies from the next conversation). */
    fun setVoiceLanguage(language: VoiceLanguage) {
        putString(VoiceLanguage.PREF_KEY, language.code)
    }

    /** `agent_name`: the assistant's configured name, or blank when unnamed. */
    fun agentName(): String = readString(KEY_AGENT_NAME, "").trim()

    /** `agent_persona`: the personality (default Navigator). */
    fun agentPersona(): AgentPersona = AgentPersona.fromId(readStringOrNull(KEY_AGENT_PERSONA))

    /** `agent_gender`: the TTS voice gender (default male). */
    fun agentGender(): TtsGender =
        if (readString(KEY_AGENT_GENDER, "m") == "f") TtsGender.FEMALE else TtsGender.MALE

    /** The full persona identity frozen into System[1] via `AgentPersonaPrompt.block`. */
    fun agentIdentity(): AgentIdentity = AgentIdentity(
        name = agentName(),
        persona = agentPersona(),
        gender = agentGender(),
        language = voiceLanguage(),
    )

    /** `voice_enabled` as mirrored into the `voice` prefs by the settings UI (same source as `VoiceGate`). */
    fun voiceEnabled(): Boolean = readBoolean(SettingsRepository.KEY_VOICE_ENABLED, false)

    /** `tts_enabled` as mirrored into the `voice` prefs by the settings UI (same source as `VoiceGate`). */
    fun ttsEnabled(): Boolean = readBoolean(SettingsRepository.KEY_TTS_ENABLED, false)

    /** `tts_source`: the TTS engine source (default "offline"). */
    fun ttsSource(): String = readString(KEY_TTS_SOURCE, DEFAULT_TTS_SOURCE)

    /** `tts_voice`: the selected voice id (default [DEFAULT_TTS_VOICE_ID]). */
    fun ttsVoiceId(): String = readString(KEY_TTS_VOICE, DEFAULT_TTS_VOICE_ID)

    /** `tts_rate`: speech rate multiplier (default 1.0). */
    fun ttsRate(): Float = readFloat(KEY_TTS_RATE, DEFAULT_TTS_RATE)

    /** `tts_liveliness`: liveliness level (default 33). */
    fun ttsLiveliness(): Int = readInt(KEY_TTS_LIVELINESS, DEFAULT_TTS_LIVELINESS)

    /** `assistant_volume`: assistant volume in percent, clamped by [VoiceAudioPrefs]. */
    fun assistantVolumePercent(): Int = VoiceAudioPrefs.volumePercent(prefs)

    /** `assistant_output_route`: where assistant TTS is routed. */
    fun assistantOutputRoute(): AssistantOutputRoute = VoiceAudioPrefs.outputRoute(prefs)

    /** `media_on_listen`: media action while listening. */
    fun mediaOnListen(): MediaAction = VoiceAudioPrefs.mediaOnListen(prefs)

    /** `media_on_speak`: media action while speaking. */
    fun mediaOnSpeak(): MediaAction = VoiceAudioPrefs.mediaOnSpeak(prefs)

    // --- Navigator selection (voice prefs) ---

    /** `route_navigator` normalized by [RouteNavigatorUris] (blank or unknown becomes Google). */
    fun routeNavigator(): String = RouteNavigatorUris.normalize(readStringOrNull(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR))

    /** `google_multistop_mode`: Google Maps multi-stop strategy; blank or unknown becomes [GoogleMultistopMode.LEGS]. */
    fun googleMultistopMode(): GoogleMultistopMode =
        GoogleMultistopMode.fromWire(readStringOrNull(RouteNavigatorUris.KEY_GOOGLE_MULTISTOP_MODE))

    /** Stores the Google Maps multi-stop strategy; the route planner reads it on the next launch. */
    fun setGoogleMultistopMode(mode: GoogleMultistopMode) =
        putString(RouteNavigatorUris.KEY_GOOGLE_MULTISTOP_MODE, mode.wire)

    // --- Places and search (kept Room keys) ---

    /** `poi_source` (trimmed, lowercase); blank means `auto`, matching the existing resolver contract. */
    suspend fun poiSource(): String = roomString(SettingsRepository.KEY_POI_SOURCE).trim().lowercase(Locale.ROOT)

    /** `google_maps_api_key`, trimmed; blank when unset. */
    suspend fun googleMapsApiKey(): String = roomString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY).trim()

    /** `brave_api_key`, trimmed; blank when unset. */
    suspend fun braveApiKey(): String = roomString(SettingsRepository.KEY_BRAVE_API_KEY).trim()

    /** `exa_api_key`, trimmed; blank when unset. */
    suspend fun exaApiKey(): String = roomString(SettingsRepository.KEY_EXA_API_KEY).trim()

    /** `charge_connector`: the car's charging connector (default GB/T). */
    suspend fun chargeConnector(): ChargeConnector =
        settingsRepository?.getChargeConnector() ?: ChargeConnector.fromKey(null)

    // --- LLM connection slots (kept Room keys) ---

    /** `openrouter_api_key`. */
    suspend fun openRouterApiKey(): String = roomString(SettingsRepository.KEY_OPENROUTER_API_KEY)

    /** `openrouter_model`. */
    suspend fun openRouterModel(): String = roomString(SettingsRepository.KEY_OPENROUTER_MODEL)

    /** `google_api_key`. */
    suspend fun googleApiKey(): String = roomString(SettingsRepository.KEY_GOOGLE_API_KEY)

    /** `opencode_go_api_key`. */
    suspend fun openCodeGoApiKey(): String = roomString(SettingsRepository.KEY_OPENCODE_GO_API_KEY)

    /** `opencode_go_model`. */
    suspend fun openCodeGoModel(): String = roomString(SettingsRepository.KEY_OPENCODE_GO_MODEL)

    /** `custom_llm_name`. */
    suspend fun customLlmName(): String = roomString(SettingsRepository.KEY_CUSTOM_NAME)

    /** `custom_llm_base_url`. */
    suspend fun customLlmBaseUrl(): String = roomString(SettingsRepository.KEY_CUSTOM_BASE_URL)

    /** `custom_llm_api_key`. */
    suspend fun customLlmApiKey(): String = roomString(SettingsRepository.KEY_CUSTOM_API_KEY)

    /** `custom_llm_model`. */
    suspend fun customLlmModel(): String = roomString(SettingsRepository.KEY_CUSTOM_MODEL)

    /** `custom_llm_extra_json`. */
    suspend fun customLlmExtraJson(): String = roomString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON)

    /** `agent_primary_conn`: the chosen primary connection slot id, or blank when unset. */
    suspend fun primaryConnectionId(): String = roomString(SettingsRepository.KEY_AGENT_PRIMARY_CONN).trim()

    /** `agent_fallback_conn`: the chosen fallback connection slot id, or blank when unset. */
    suspend fun fallbackConnectionId(): String = roomString(SettingsRepository.KEY_AGENT_FALLBACK_CONN).trim()

    /** `agent_enabled`: whether the smart assistant engine is on. */
    suspend fun agentEnabled(): Boolean =
        settingsRepository?.isAgentEnabled() ?: readBoolean(SettingsRepository.KEY_AGENT_ENABLED, false)

    // --- Migrations ---

    /**
     * Runs the one-time migrations into the new Section 4.20 keys; idempotent and safe to call on
     * every start. A marker in the `voice` prefs makes each migration run once.
     *
     * - `session_resume_window_sec` (Room, seconds) becomes `assistant_idle_minutes`: seconds to
     *   minutes rounded up, at least 2, at most 60. Only written when `assistant_idle_minutes` is
     *   not set yet; skipped without a marker when no [SettingsRepository] was supplied or the
     *   Room read fails, so a later instance retries it. The Room key stays for backups.
     * - `close_after_command` (voice prefs; true = close the mic after a command) becomes
     *   `assistant_follow_up_sec`: true becomes 0, otherwise the default 8. Only written when
     *   `assistant_follow_up_sec` is not set yet; the legacy key is deleted once migrated.
     */
    suspend fun migrateIfNeeded() {
        migrateIdleMinutes()
        migrateFollowUpSeconds()
    }

    private suspend fun migrateIdleMinutes() {
        val repository = settingsRepository ?: return
        if (readBoolean(KEY_IDLE_MINUTES_MIGRATED, false)) return
        val hasNewValue = prefs.all.containsKey(KEY_IDLE_MINUTES)
        val legacy = runCatching {
            repository.getString(SettingsRepository.KEY_SESSION_RESUME_WINDOW_SEC, "")
        }.getOrNull() ?: return
        val migratedMinutes = legacy.trim().toIntOrNull()?.let { secondsToIdleMinutes(it) }
        prefs.edit().apply {
            if (!hasNewValue && migratedMinutes != null) putInt(KEY_IDLE_MINUTES, migratedMinutes)
            putBoolean(KEY_IDLE_MINUTES_MIGRATED, true)
        }.apply()
    }

    private fun migrateFollowUpSeconds() {
        if (readBoolean(KEY_FOLLOW_UP_MIGRATED, false)) {
            // A backup from a pre-purge build can carry the marker with the legacy key still present.
            if (prefs.contains(KEY_LEGACY_CLOSE_AFTER_COMMAND)) {
                prefs.edit().remove(KEY_LEGACY_CLOSE_AFTER_COMMAND).apply()
            }
            return
        }
        val hasNewValue = prefs.all.containsKey(KEY_FOLLOW_UP_SEC)
        val migratedSeconds = legacyFollowUpSeconds(prefs.all[KEY_LEGACY_CLOSE_AFTER_COMMAND])
        prefs.edit().apply {
            if (!hasNewValue && migratedSeconds != null) putInt(KEY_FOLLOW_UP_SEC, migratedSeconds)
            putBoolean(KEY_FOLLOW_UP_MIGRATED, true)
            remove(KEY_LEGACY_CLOSE_AFTER_COMMAND)
        }.apply()
    }

    // --- Preference helpers ---

    private suspend fun roomString(key: String): String {
        val repository = settingsRepository ?: return ""
        return runCatching { repository.getString(key, "") }.getOrDefault("")
    }

    private fun readStringOrNull(key: String): String? = prefs.all[key] as? String

    private fun readString(key: String, default: String): String = readStringOrNull(key) ?: default

    private fun readInt(key: String, default: Int): Int = when (val raw = prefs.all[key]) {
        is Int -> raw
        is Long -> raw.toInt()
        is String -> raw.trim().toIntOrNull() ?: default
        else -> default
    }

    private fun readFloat(key: String, default: Float): Float = when (val raw = prefs.all[key]) {
        is Float -> raw
        is Number -> raw.toFloat()
        is String -> raw.trim().toFloatOrNull() ?: default
        else -> default
    }

    private fun readBoolean(key: String, default: Boolean): Boolean = when (val raw = prefs.all[key]) {
        is Boolean -> raw
        is String -> when (raw.trim().lowercase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            else -> default
        }
        else -> default
    }

    private fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    private fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    private fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    companion object {
        /** SharedPreferences file holding all new Section 4.20 keys and the kept voice keys. */
        const val PREFS_NAME = "voice"

        // New keys (Section 4.20)
        const val KEY_REASONING_EFFORT = "assistant_reasoning_effort"
        const val KEY_IDLE_MINUTES = "assistant_idle_minutes"
        const val KEY_FOLLOW_UP_SEC = "assistant_follow_up_sec"
        const val KEY_SILENCE_THRESHOLD_MS = "assistant_silence_threshold_ms"
        const val KEY_LIVE_TRANSCRIPTION = "assistant_live_transcription"
        const val KEY_WAIT_CUE = "assistant_wait_cue"
        const val KEY_REPLY_STYLE = "assistant_reply_style"
        const val KEY_EARLIER_TODAY = "assistant_earlier_today"
        const val KEY_CARDS = "assistant_cards"
        const val KEY_CARD_SECONDS = "assistant_card_seconds"
        const val KEY_CARD_TEXT_SIZE = "assistant_card_text_size"
        const val KEY_CARD_POSITION = "assistant_card_position"
        const val KEY_CONFIRM_ALL_CALLS = "assistant_confirm_all_calls"
        const val KEY_ANNOUNCE_CALLS = "assistant_announce_calls"
        const val KEY_PROACTIVE_MEMORY = "assistant_proactive_memory"
        const val KEY_CAPTURE_NAVIGATOR_TEXT = "capture_navigator_text"
        const val KEY_STT_SOURCE = "stt_source"
        const val KEY_STT_LOCAL_FALLBACK = "stt_local_fallback"

        /** Prefix of `stt_offline_model_<lang>`: one offline STT choice per language code. */
        const val KEY_STT_OFFLINE_PREFIX = "stt_offline_model_"

        /** `assistant_memory_v3`: JSON store of memory v3 in the `voice` prefs, owned by P3-U1. */
        const val KEY_MEMORY_V3 = "assistant_memory_v3"

        /**
         * "Earlier today" digest entries in the `voice` prefs. Backups must exclude this key
         * (BackupManager, P4-U1): the digests belong to the day and are not restored.
         */
        const val KEY_EARLIER_TODAY_DIGESTS = "assistant_earlier_today_digests"

        /** `agent_memory_max_facts`: fact limit, kept key with the v2 default and range. */
        const val KEY_MEMORY_MAX_FACTS = "agent_memory_max_facts"

        // Legacy key read by the follow-up migration only; deleted once that migration ran or by
        // "Forget everything" (MemoryStore.forgetAll).
        const val KEY_LEGACY_CLOSE_AFTER_COMMAND = "close_after_command"

        // Migration markers
        const val KEY_IDLE_MINUTES_MIGRATED = "assistant_idle_minutes_migrated"
        const val KEY_FOLLOW_UP_MIGRATED = "assistant_follow_up_migrated"

        // Kept voice keys read through this class
        const val KEY_AGENT_NAME = "agent_name"
        const val KEY_AGENT_PERSONA = "agent_persona"
        const val KEY_AGENT_GENDER = "agent_gender"
        const val KEY_TTS_SOURCE = "tts_source"
        const val KEY_TTS_VOICE = "tts_voice"
        const val KEY_TTS_RATE = "tts_rate"
        const val KEY_TTS_LIVELINESS = "tts_liveliness"

        // Legacy pill-position wire keys kept from the floating overlay's raw prefs; both live in
        // the `voice` prefs file and are written together by AssistantSettings.setPillPosition.
        const val KEY_ORB_X_ABS = "orb_x_abs"
        const val KEY_ORB_Y = "orb_y"

        // Sentinels for "no saved pill position yet". Int.MIN_VALUE can never be a legitimate left
        // edge; 0 is a legitimate y, so the y sentinel is -1.
        const val ORB_X_UNSET = Int.MIN_VALUE
        const val ORB_Y_UNSET = -1

        // Defaults and allowed values
        const val DEFAULT_IDLE_MINUTES = 10
        const val MIN_IDLE_MINUTES = 2
        const val MAX_IDLE_MINUTES = 60
        const val DEFAULT_FOLLOW_UP_SEC = 8
        const val DEFAULT_SILENCE_THRESHOLD_MS = 800
        const val MIN_SILENCE_THRESHOLD_MS = 300
        const val MAX_SILENCE_THRESHOLD_MS = 10_000
        const val DEFAULT_LIVE_TRANSCRIPTION = true
        const val DEFAULT_STT_LOCAL_FALLBACK = true
        const val DEFAULT_CARD_SECONDS = 15
        const val DEFAULT_MEMORY_MAX_FACTS = 30
        const val MIN_MEMORY_MAX_FACTS = 5
        const val MAX_MEMORY_MAX_FACTS = 50
        const val CARD_TEXT_LARGE_SCALE = 1.15f
        const val DEFAULT_TTS_SOURCE = "offline"
        const val DEFAULT_TTS_VOICE_ID = "dmitri"
        const val DEFAULT_TTS_RATE = 1.0f
        const val DEFAULT_TTS_LIVELINESS = 33

        /** Allowed `assistant_follow_up_sec` values (seconds). */
        val FOLLOW_UP_SECONDS: List<Int> = listOf(0, 5, 8, 15)

        /** Allowed `assistant_card_seconds` values (seconds). */
        val CARD_SECONDS: List<Int> = listOf(10, 15, 20, 30)

        /** Settings whose change starts a new conversation at the next turn (AV-15). */
        val MODEL_FACING_KEYS: Set<String> = setOf(
            KEY_REPLY_STYLE,
            KEY_PROACTIVE_MEMORY,
            KEY_CARDS,
            VoiceLanguage.PREF_KEY,
            KEY_AGENT_NAME,
            KEY_AGENT_PERSONA,
            KEY_AGENT_GENDER,
            KEY_EARLIER_TODAY,
        )

        /** The Google direct connection's default model, shared with the LLM connections. */
        const val DEFAULT_GOOGLE_MODEL = LlmConnectionResolver.DEFAULT_GOOGLE_MODEL

        /** Creates settings over the `voice` prefs file of [context]. */
        fun from(context: Context, settingsRepository: SettingsRepository? = null): AssistantSettings = AssistantSettings(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            settingsRepository,
        )

        /**
         * Reads the follow-up listening window from [prefs]. When `assistant_follow_up_sec` is
         * present it is used directly: one of [FOLLOW_UP_SECONDS], otherwise
         * [DEFAULT_FOLLOW_UP_SEC] (an invalid new value does not fall through to the legacy key).
         * Only when the new key is absent, the legacy `close_after_command` is read (true → 0 s,
         * false → 8 s), else [DEFAULT_FOLLOW_UP_SEC]. An unreadable prefs snapshot falls back to
         * the default 8 s. Shared by the voice gate and the preset snapshot so both decode legacy
         * values the same way.
         */
        fun followUpSecondsFromPrefs(prefs: SharedPreferences): Int {
            val all = runCatching { prefs.all }.getOrNull().orEmpty()
            if (KEY_FOLLOW_UP_SEC in all) {
                val stored = when (val raw = all[KEY_FOLLOW_UP_SEC]) {
                    is Int -> raw
                    is Long -> raw.toInt()
                    is String -> raw.trim().toIntOrNull()
                    else -> null
                }
                return stored?.takeIf { it in FOLLOW_UP_SECONDS } ?: DEFAULT_FOLLOW_UP_SEC
            }
            return legacyFollowUpSeconds(all[KEY_LEGACY_CLOSE_AFTER_COMMAND]) ?: DEFAULT_FOLLOW_UP_SEC
        }

        /**
         * Reads the silence threshold in milliseconds from [prefs], clamped to
         * [MIN_SILENCE_THRESHOLD_MS]..[MAX_SILENCE_THRESHOLD_MS]; absent, unreadable or junk
         * values fall back to [DEFAULT_SILENCE_THRESHOLD_MS]. Shared by the voice gate and the ASR
         * wiring so both decode the stored value the same way.
         */
        fun silenceThresholdMsFromPrefs(prefs: SharedPreferences): Int {
            val all = runCatching { prefs.all }.getOrNull().orEmpty()
            // Clamp in Long space so an out-of-range Long (e.g. Long.MAX_VALUE) cannot wrap
            // through Int truncation before the clamp.
            val stored: Long? = when (val raw = all[KEY_SILENCE_THRESHOLD_MS]) {
                is Int -> raw.toLong()
                is Long -> raw
                is String -> raw.trim().toLongOrNull()
                else -> null
            }
            return (stored ?: DEFAULT_SILENCE_THRESHOLD_MS.toLong())
                .coerceIn(MIN_SILENCE_THRESHOLD_MS.toLong(), MAX_SILENCE_THRESHOLD_MS.toLong())
                .toInt()
        }

        /**
         * Reads the live-transcription toggle from [prefs]; absent or unreadable values mean on
         * ([DEFAULT_LIVE_TRANSCRIPTION]), matching [liveTranscriptionEnabled].
         */
        fun liveTranscriptionEnabledFromPrefs(prefs: SharedPreferences): Boolean =
            liveTranscriptionFrom(snapshot(prefs))

        private fun liveTranscriptionFrom(all: Map<String, *>): Boolean =
            when (val raw = all[KEY_LIVE_TRANSCRIPTION]) {
                is Boolean -> raw
                is String -> when (raw.trim().lowercase(Locale.ROOT)) {
                    "true" -> true
                    "false" -> false
                    else -> DEFAULT_LIVE_TRANSCRIPTION
                }
                else -> DEFAULT_LIVE_TRANSCRIPTION
            }

        private fun snapshot(prefs: SharedPreferences): Map<String, *> =
            runCatching { prefs.all }.getOrNull().orEmpty()

        /** Pref key holding [language]'s offline STT choice (`stt_offline_model_<code>`). */
        fun sttOfflineModelKey(language: VoiceLanguage): String = "$KEY_STT_OFFLINE_PREFIX${language.code}"

        /**
         * Valid offline choice values for [language]: `auto`, `cloud`, or the id of one of its
         * selectable models ([AsrModelSpec.candidatesFor]).
         */
        private fun validSttOfflineChoices(language: VoiceLanguage): Set<String> =
            setOf(SttRouteResolver.OFFLINE_AUTO, SttRouteResolver.OFFLINE_CLOUD) +
                AsrModelSpec.candidatesFor(language).map { it.id }

        /** Maps a raw stored offline choice to a valid value for [language], else `auto`. */
        internal fun normalizeSttOfflineChoice(language: VoiceLanguage, raw: String?): String {
            val value = raw?.trim().orEmpty()
            return if (value in validSttOfflineChoices(language)) value else SttRouteResolver.OFFLINE_AUTO
        }

        /**
         * Reads [language]'s offline STT choice from [prefs]; absent, junk or unreadable values
         * fall back to `auto`. Shared by the settings UI and the voice routing.
         */
        fun sttOfflineChoiceFromPrefs(prefs: SharedPreferences, language: VoiceLanguage): String =
            normalizeSttOfflineChoice(language, snapshot(prefs)[sttOfflineModelKey(language)] as? String)

        /** Reads `stt_source` from [prefs]: a known provider id, else `auto`. */
        fun sttSourceFromPrefs(prefs: SharedPreferences): String =
            SttProviderCatalog.resolveSource(snapshot(prefs)[KEY_STT_SOURCE] as? String)

        /** Reads [providerId]'s stored online model from [prefs], validated (else provider default). */
        fun sttModelFromPrefs(prefs: SharedPreferences, providerId: String): String =
            sttModelFrom(snapshot(prefs), providerId)

        private fun sttModelFrom(all: Map<String, *>, providerId: String): String =
            SttProviderCatalog.resolveModel(providerId, all[SttProviderCatalog.modelPref(providerId)] as? String)

        /** Reads `stt_local_fallback` from [prefs]; absent or unreadable values mean on. */
        fun sttLocalFallbackFromPrefs(prefs: SharedPreferences): Boolean =
            sttLocalFallbackFrom(snapshot(prefs))

        private fun sttLocalFallbackFrom(all: Map<String, *>): Boolean =
            when (val raw = all[KEY_STT_LOCAL_FALLBACK]) {
                is Boolean -> raw
                is String -> when (raw.trim().lowercase(Locale.ROOT)) {
                    "true" -> true
                    "false" -> false
                    else -> DEFAULT_STT_LOCAL_FALLBACK
                }
                else -> DEFAULT_STT_LOCAL_FALLBACK
            }

        /**
         * Today's STT preferences for [language] as one snapshot. The cloud client wiring calls
         * this per resolution, so a changed setting applies at the next listening session.
         */
        fun sttSelectionFromPrefs(prefs: SharedPreferences, language: VoiceLanguage): SttSelection =
            sttSelectionFrom(snapshot(prefs), language)

        /**
         * Readiness-independent selection identity for [language], read from one prefs snapshot.
         * Copies the voice prefs map, so hot callers (the per-PCM-chunk audio gate) must cache
         * the result and invalidate it on preference changes instead of calling this directly.
         */
        fun sttBoundKeyFromPrefs(prefs: SharedPreferences, language: VoiceLanguage): String =
            SttRouteResolver.boundKey(language, sttSelectionFrom(snapshot(prefs), language))

        private fun sttSelectionFrom(all: Map<String, *>, language: VoiceLanguage): SttSelection = SttSelection(
            offline = SttOfflineSelection.fromChoice(
                normalizeSttOfflineChoice(language, all[sttOfflineModelKey(language)] as? String),
            ),
            source = SttProviderCatalog.resolveSource(all[KEY_STT_SOURCE] as? String),
            modelForProvider = { providerId -> sttModelFrom(all, providerId) },
            localFallback = sttLocalFallbackFrom(all),
            liveTranscription = liveTranscriptionFrom(all),
        )

        /**
         * Model ids explicitly named in an offline selection pref across all languages; model
         * deletion guards must keep these on disk even when another language's migration or a
         * delete request targets them.
         */
        fun selectedSttSpecIds(prefs: SharedPreferences): Set<String> =
            selectedSttSpecIdsFrom(snapshot(prefs))

        /**
         * Model ids deletion must keep: explicit selections across every language plus each Auto
         * language's ready local baseline. A not-yet-ready baseline is not locked (nothing on
         * disk to protect); callers pass readiness from the model managers.
         */
        fun lockedSttSpecIds(prefs: SharedPreferences, isReady: (AsrModelSpec) -> Boolean): Set<String> {
            val all = snapshot(prefs)
            val autoBaselines = VoiceLanguage.entries.mapNotNull { language ->
                val choice = normalizeSttOfflineChoice(language, all[sttOfflineModelKey(language)] as? String)
                if (choice != SttRouteResolver.OFFLINE_AUTO) return@mapNotNull null
                AsrModelSpec.runnableForLanguage(language, isReady)?.takeIf(isReady)?.id
            }
            return selectedSttSpecIdsFrom(all) + autoBaselines
        }

        private fun selectedSttSpecIdsFrom(all: Map<String, *>): Set<String> =
            all.entries.mapNotNull { (key, value) ->
                if (!key.startsWith(KEY_STT_OFFLINE_PREFIX)) return@mapNotNull null
                AsrModelSpec.byId((value as? String)?.trim())?.id
            }.toSet()

        /** Maps a legacy `close_after_command` value (true → 0 s, false → 8 s); null when absent or unknown. */
        private fun legacyFollowUpSeconds(legacy: Any?): Int? = when (legacy) {
            is Boolean -> if (legacy) 0 else DEFAULT_FOLLOW_UP_SEC
            is String -> if (legacy.trim().equals("true", ignoreCase = true)) 0 else DEFAULT_FOLLOW_UP_SEC
            else -> null
        }

        /** Seconds to idle minutes for the old resume-window migration: rounded up, at least 2, at most 60. */
        fun secondsToIdleMinutes(seconds: Int): Int = ((seconds + 59) / 60).coerceIn(MIN_IDLE_MINUTES, MAX_IDLE_MINUTES)

        private fun normalizeFollowUpSeconds(seconds: Int): Int =
            if (seconds in FOLLOW_UP_SECONDS) seconds else DEFAULT_FOLLOW_UP_SEC

        private fun normalizeCardSeconds(seconds: Int): Int =
            if (seconds in CARD_SECONDS) seconds else DEFAULT_CARD_SECONDS
    }
}
