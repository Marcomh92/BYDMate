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
import kotlin.math.abs
import org.json.JSONObject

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

/** Detail level of one calendar's events in model views (`assistant_calendar_detail_levels`). */
enum class CalendarDetailLevel(val wire: String) {
    FULL("full"),
    TIME_PLACE("time_place"),
    BUSY("busy");

    companion object {
        /** Maps a stored wire value to a level; blank or unknown values fall back to [FULL]. */
        fun fromWire(value: String?): CalendarDetailLevel =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: FULL
    }
}

/** What message text reaches the model (`assistant_messages_ai_text`, AV-18). */
enum class MessagesAiText(val wire: String) {
    ON_REQUEST("on_request"),
    ALWAYS("always"),
    NEVER("never");

    companion object {
        /** Maps a stored wire value to a policy; blank or unknown values fall back to [ON_REQUEST]. */
        fun fromWire(value: String?): MessagesAiText =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: ON_REQUEST
    }
}

/** When the text of a received message is on screen (`assistant_messages_text_display`); not model-facing. */
enum class MessageTextDisplay(val wire: String) {
    ON_ARRIVAL("on_arrival"),
    WHEN_READ("when_read"),
    NEVER("never");

    companion object {
        /** Maps a stored wire value to a mode; blank or unknown values fall back to [WHEN_READ]. */
        fun fromWire(value: String?): MessageTextDisplay =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: WHEN_READ
    }
}

/** How group chats appear on the notification strip (`assistant_messages_groups`). */
enum class MessagesGroups(val wire: String) {
    SHOW("show"),
    SILENT("silent"),
    IGNORE("ignore");

    companion object {
        /** Maps a stored wire value to a mode; blank or unknown values fall back to [SHOW]. */
        fun fromWire(value: String?): MessagesGroups =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: SHOW
    }
}

/**
 * When the proactive drive-start briefing runs (`assistant_proactive_briefing`); every proactive
 * feature is off by default.
 */
enum class ProactiveBriefing(val wire: String) {
    OFF("off"),
    FIRST_DRIVE("first_drive"),
    EVERY_DRIVE("every_drive");

    companion object {
        /** Maps a stored wire value to a mode; blank or unknown values fall back to [OFF]. */
        fun fromWire(value: String?): ProactiveBriefing =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: OFF
    }
}

/** When the drive-start briefing plays (`assistant_proactive_briefing_when`). */
enum class BriefingWhen(val wire: String) {
    AT_START("at_start"),
    WHEN_MOVING("when_moving");

    companion object {
        /** Maps a stored wire value to a moment; blank or unknown values fall back to [AT_START]. */
        fun fromWire(value: String?): BriefingWhen =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: AT_START
    }
}

/** One item of the drive-start briefing (`assistant_proactive_briefing_items`); the time is always included. */
enum class BriefingItem(val wire: String) {
    WEATHER("weather"),
    AGENDA("agenda"),
    REMINDERS("reminders"),
    BATTERY("battery"),
    MESSAGES("messages"),
}

/**
 * Typed access to the assistant settings (Section 4.20 and Section 4.13).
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
 * name/character/gender, "Earlier today" and the v3 capability, text-policy and read-back
 * settings). [ConversationStore] compares it on every turn and starts a new conversation when
 * it changed, so those settings apply from the next conversation while every other setting
 * applies immediately.
 */
@Suppress("TooManyFunctions", "LargeClass") // one prefs-backed home for every Section 4.20 and 4.13 key: the size is the typed getter/setter surface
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
     * `assistant_question_long_wait`: wait twice as long for the answer to an assistant question
     * (default on; see [AssistantBudgets.answerWindowMs]). Read when a window opens, so a change
     * applies at once; not model-facing.
     */
    fun questionLongWait(): Boolean = readBoolean(KEY_QUESTION_LONG_WAIT, DEFAULT_QUESTION_LONG_WAIT)

    /** Stores the longer wait after questions toggle. */
    fun setQuestionLongWait(enabled: Boolean) {
        putBoolean(KEY_QUESTION_LONG_WAIT, enabled)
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

    /**
     * `assistant_speaker_seats`: tell the driver from the front passenger with the two cabin
     * microphones (default on). Read when a session starts, so a change applies from the next one.
     */
    fun speakerSeatsEnabled(): Boolean = speakerSeatsEnabledFromPrefs(prefs)

    /** Stores the driver and passenger recognition toggle. */
    fun setSpeakerSeatsEnabled(enabled: Boolean) {
        putBoolean(KEY_SPEAKER_SEATS, enabled)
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
        // Section 4.10 item 19: v3 settings that change the offered tools, System[0] or <context>.
        append(";linkcaps=").append(linkCapabilities())
        append(";linkperm=").append(linkPermissions())
        append(";usecal=").append(flag(linkUseCalendar()))
        append(";usemsg=").append(flag(linkUseMessages()))
        append(";usecall=").append(flag(linkUseCalls()))
        append(";next=").append(flag(calendarContextNext()))
        append(";msgen=").append(flag(messagesEnabled()))
        append(";aitext=").append(messagesAiText().wire)
        append(";readback=").append(flag(messagesReadBack()))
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

    // --- Assistant v3: phone link, calendar, reminders, messages, calls and proactive (Section 4.13) ---
    // `assistant_link_device_address` and `assistant_link_device_name` live in the separate
    // `phonelink_secure` preferences (never the `voice` file); P9-U3 owns their accessors.

    /**
     * `assistant_link_caps`: JSON snapshot of the phone's persisted capability facts from the
     * last `session.hello`, or blank when none was stored. Tolerant: non-string values read blank.
     */
    fun linkCapabilities(): String = readString(KEY_LINK_CAPS, "").trim()

    /** Stores the persisted capability snapshot (`assistant_link_caps`) that gates tool availability (AV-22). */
    fun setLinkCapabilities(json: String) {
        putString(KEY_LINK_CAPS, json.trim())
    }

    /** `assistant_link_permissions`: JSON snapshot of the phone's granted permissions from the last `session.hello`, or blank. */
    fun linkPermissions(): String = readString(KEY_LINK_PERMISSIONS, "").trim()

    /** Stores the persisted permission snapshot (`assistant_link_permissions`) that gates tool availability (AV-22). */
    fun setLinkPermissions(json: String) {
        putString(KEY_LINK_PERMISSIONS, json.trim())
    }

    /** `assistant_link_use_calendar`: the driver uses the phone for calendar (default on). */
    fun linkUseCalendar(): Boolean = readBoolean(KEY_LINK_USE_CALENDAR, DEFAULT_LINK_USE_CALENDAR)

    /** Stores the "use the phone for calendar" toggle (model-facing: applies from the next conversation). */
    fun setLinkUseCalendar(enabled: Boolean) {
        putBoolean(KEY_LINK_USE_CALENDAR, enabled)
    }

    /** `assistant_link_use_messages`: the driver uses the phone for messages (default on). */
    fun linkUseMessages(): Boolean = readBoolean(KEY_LINK_USE_MESSAGES, DEFAULT_LINK_USE_MESSAGES)

    /** Stores the "use the phone for messages" toggle (model-facing: applies from the next conversation). */
    fun setLinkUseMessages(enabled: Boolean) {
        putBoolean(KEY_LINK_USE_MESSAGES, enabled)
    }

    /** `assistant_link_use_calls`: the driver uses the phone for calls (default on). */
    fun linkUseCalls(): Boolean = readBoolean(KEY_LINK_USE_CALLS, DEFAULT_LINK_USE_CALLS)

    /** Stores the "use the phone for calls" toggle (model-facing: applies from the next conversation). */
    fun setLinkUseCalls(enabled: Boolean) {
        putBoolean(KEY_LINK_USE_CALLS, enabled)
    }

    /**
     * The D-1 phone content permissions as currently stored: calendar = [linkUseCalendar],
     * messages = [linkUseMessages] and [messagesEnabled], calls = [linkUseCalls].
     */
    fun phoneContentPermissions(): PhoneContentPermissions = PhoneContentPermissions(
        calendar = linkUseCalendar(),
        messages = linkUseMessages() && messagesEnabled(),
        calls = linkUseCalls(),
    )

    /**
     * Registers [listener] for changes to this settings file, so the D-1 policy object hears
     * an off switch as soon as it is stored. [PhoneContentAccess] keeps its listener alive.
     */
    fun registerPhoneContentListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    /** Unregisters [listener] registered with [registerPhoneContentListener]. */
    fun unregisterPhoneContentListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    /**
     * `assistant_calendar_visible_ids`: ids of the phone calendars offered; an empty set (the
     * default) means all calendars visible on the phone.
     */
    fun calendarVisibleIds(): Set<String> = readStringSet(KEY_CALENDAR_VISIBLE_IDS) ?: emptySet()

    /** Stores the visible calendar ids; an empty set means all visible on the phone. */
    fun setCalendarVisibleIds(ids: Set<String>) {
        putStringSet(KEY_CALENDAR_VISIBLE_IDS, ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet())
    }

    /**
     * `assistant_calendar_detail_levels`: per-calendar detail level as a JSON object of calendar
     * id to wire value. Calendars absent from the map use [CalendarDetailLevel.FULL].
     */
    fun calendarDetailLevels(): Map<String, CalendarDetailLevel> {
        val raw = readStringOrNull(KEY_CALENDAR_DETAIL_LEVELS)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val levels = LinkedHashMap<String, CalendarDetailLevel>()
        for (key in json.keys()) {
            val calendarId = key.trim()
            val wire = json.opt(key) as? String ?: continue
            if (calendarId.isNotEmpty()) levels[calendarId] = CalendarDetailLevel.fromWire(wire)
        }
        return levels
    }

    /** Stores the per-calendar detail levels as a JSON object of calendar id to wire value. */
    fun setCalendarDetailLevels(levels: Map<String, CalendarDetailLevel>) {
        val json = JSONObject()
        for ((calendarId, level) in levels) {
            val key = calendarId.trim()
            if (key.isNotEmpty()) json.put(key, level.wire)
        }
        putString(KEY_CALENDAR_DETAIL_LEVELS, json.toString())
    }

    /**
     * `assistant_calendar_restricted_accounts`: opaque account keys (see
     * `capabilities/calendar/CalendarWriteLabels.kt`) that have at least one calendar with a
     * restricted detail level (G6). An unknown calendar id on such an account starts as
     * [CalendarDetailLevel.BUSY] until the driver chooses a level for it.
     */
    fun calendarRestrictedAccounts(): Set<String> =
        readStringSet(KEY_CALENDAR_RESTRICTED_ACCOUNTS) ?: emptySet()

    /** Stores the account keys that have a restricted calendar detail level. */
    fun setCalendarRestrictedAccounts(accounts: Set<String>) {
        putStringSet(KEY_CALENDAR_RESTRICTED_ACCOUNTS, accounts.map { it.trim() }.filter { it.isNotEmpty() }.toSet())
    }

    /**
     * `assistant_calendar_write_outstanding`: true while a confirmed calendar write is on the
     * phone (CAL-20 part 2). Left true when the app stopped mid-write, so the next start says
     * "check your calendar" once and clears it.
     */
    fun calendarWriteOutstanding(): Boolean = readBoolean(KEY_CALENDAR_WRITE_OUTSTANDING, false)

    /** Stores whether a confirmed calendar write is currently on the phone. */
    fun setCalendarWriteOutstanding(outstanding: Boolean) {
        putBoolean(KEY_CALENDAR_WRITE_OUTSTANDING, outstanding)
    }

    /** `assistant_calendar_write_id`: the calendar for new events, or null until chosen in setup or at the first write. */
    fun calendarWriteId(): String? =
        readString(KEY_CALENDAR_WRITE_ID, "").trim().takeIf { it.isNotEmpty() }

    /** Stores the calendar for new events (`assistant_calendar_write_id`); null clears the choice. */
    fun setCalendarWriteId(calendarId: String?) {
        putString(KEY_CALENDAR_WRITE_ID, calendarId?.trim().orEmpty())
    }

    /**
     * `assistant_calendar_reminder_id`: the calendar for time reminders; falls back to
     * [calendarWriteId] while unset, or null when neither is chosen.
     */
    fun calendarReminderId(): String? =
        readString(KEY_CALENDAR_REMINDER_ID, "").trim().takeIf { it.isNotEmpty() } ?: calendarWriteId()

    /** Stores the calendar for time reminders (`assistant_calendar_reminder_id`); null falls back to [calendarWriteId]. */
    fun setCalendarReminderId(calendarId: String?) {
        putString(KEY_CALENDAR_REMINDER_ID, calendarId?.trim().orEmpty())
    }

    /** `assistant_calendar_context_next`: include the driver's next event in `<context next>` (default on; model-facing). */
    fun calendarContextNext(): Boolean = readBoolean(KEY_CALENDAR_CONTEXT_NEXT, DEFAULT_CALENDAR_CONTEXT_NEXT)

    /** Stores the `<context next>` toggle (model-facing: applies from the next conversation). */
    fun setCalendarContextNext(enabled: Boolean) {
        putBoolean(KEY_CALENDAR_CONTEXT_NEXT, enabled)
    }

    /** `assistant_calendar_event_minutes`: default length of a new event, clamped to 15..240 (default 60). */
    fun calendarEventMinutes(): Int = readInt(KEY_CALENDAR_EVENT_MINUTES, DEFAULT_CALENDAR_EVENT_MINUTES)
        .coerceIn(MIN_CALENDAR_EVENT_MINUTES, MAX_CALENDAR_EVENT_MINUTES)

    /** Stores the new-event length in minutes, clamped to 15..240; returns the stored value. */
    fun setCalendarEventMinutes(minutes: Int): Int =
        putClampedInt(KEY_CALENDAR_EVENT_MINUTES, minutes, MIN_CALENDAR_EVENT_MINUTES, MAX_CALENDAR_EVENT_MINUTES)

    /**
     * `assistant_calendar_event_alert_min`: alert before a new event, in minutes; one of
     * [CALENDAR_EVENT_ALERT_MINUTES] where [CALENDAR_EVENT_ALERT_NONE] means no alert (default 15).
     */
    fun calendarEventAlertMin(): Int =
        readChoiceInt(KEY_CALENDAR_EVENT_ALERT_MIN, DEFAULT_CALENDAR_EVENT_ALERT_MIN, CALENDAR_EVENT_ALERT_MINUTES)

    /** Stores the new-event alert; values outside [CALENDAR_EVENT_ALERT_MINUTES] store the default 15. */
    fun setCalendarEventAlertMin(minutes: Int): Int =
        putChoiceInt(KEY_CALENDAR_EVENT_ALERT_MIN, minutes, CALENDAR_EVENT_ALERT_MINUTES, DEFAULT_CALENDAR_EVENT_ALERT_MIN)

    /** `assistant_calendar_reminder_minutes`: length of a time reminder item in the phone calendar, one of [CALENDAR_REMINDER_MINUTES] (default 0 = point-in-time). */
    fun calendarReminderMinutes(): Int =
        readChoiceInt(KEY_CALENDAR_REMINDER_MINUTES, DEFAULT_CALENDAR_REMINDER_MINUTES, CALENDAR_REMINDER_MINUTES)

    /** Stores the time-reminder item length; values outside [CALENDAR_REMINDER_MINUTES] store the default 0. */
    fun setCalendarReminderMinutes(minutes: Int): Int =
        putChoiceInt(KEY_CALENDAR_REMINDER_MINUTES, minutes, CALENDAR_REMINDER_MINUTES, DEFAULT_CALENDAR_REMINDER_MINUTES)

    /** `assistant_calendar_leave_buffer_min`: leave-by safety buffer, clamped to 0..30 minutes (default 5). */
    fun calendarLeaveBufferMin(): Int = readInt(KEY_CALENDAR_LEAVE_BUFFER_MIN, DEFAULT_CALENDAR_LEAVE_BUFFER_MIN)
        .coerceIn(MIN_CALENDAR_LEAVE_BUFFER_MIN, MAX_CALENDAR_LEAVE_BUFFER_MIN)

    /** Stores the leave-by buffer in minutes, clamped to 0..30; returns the stored value. */
    fun setCalendarLeaveBufferMin(minutes: Int): Int =
        putClampedInt(KEY_CALENDAR_LEAVE_BUFFER_MIN, minutes, MIN_CALENDAR_LEAVE_BUFFER_MIN, MAX_CALENDAR_LEAVE_BUFFER_MIN)

    /** `assistant_reminders_confirm`: ask before saving a reminder (default on; AV-17). */
    fun remindersConfirm(): Boolean = readBoolean(KEY_REMINDERS_CONFIRM, DEFAULT_REMINDERS_CONFIRM)

    /** Stores the "ask before saving reminders" toggle. */
    fun setRemindersConfirm(enabled: Boolean) {
        putBoolean(KEY_REMINDERS_CONFIRM, enabled)
    }

    /** `assistant_reminders_arrive_m`: approach radius for arriving reminders, clamped to 100..2000 m (default 400). */
    fun remindersArriveM(): Int = readInt(KEY_REMINDERS_ARRIVE_M, DEFAULT_REMINDERS_ARRIVE_M)
        .coerceIn(MIN_REMINDERS_ARRIVE_M, MAX_REMINDERS_ARRIVE_M)

    /** Stores the arrival distance in metres, clamped to 100..2000; returns the stored value. */
    fun setRemindersArriveM(meters: Int): Int =
        putClampedInt(KEY_REMINDERS_ARRIVE_M, meters, MIN_REMINDERS_ARRIVE_M, MAX_REMINDERS_ARRIVE_M)

    /** `assistant_reminders_leave_m`: distance beyond which leaving a place fires the reminder, clamped to 100..1000 m (default 200). */
    fun remindersLeaveM(): Int = readInt(KEY_REMINDERS_LEAVE_M, DEFAULT_REMINDERS_LEAVE_M)
        .coerceIn(MIN_REMINDERS_LEAVE_M, MAX_REMINDERS_LEAVE_M)

    /** Stores the leaving distance in metres, clamped to 100..1000; returns the stored value. */
    fun setRemindersLeaveM(meters: Int): Int =
        putClampedInt(KEY_REMINDERS_LEAVE_M, meters, MIN_REMINDERS_LEAVE_M, MAX_REMINDERS_LEAVE_M)

    /** `assistant_reminders_announce_in_car`: announce phone-calendar reminder items in the car (default on). */
    fun remindersAnnounceInCar(): Boolean = readBoolean(KEY_REMINDERS_ANNOUNCE_IN_CAR, DEFAULT_REMINDERS_ANNOUNCE_IN_CAR)

    /** Stores the "announce phone-calendar reminders in the car" toggle. */
    fun setRemindersAnnounceInCar(enabled: Boolean) {
        putBoolean(KEY_REMINDERS_ANNOUNCE_IN_CAR, enabled)
    }

    /** `assistant_reminders_speak_when_quiet`: speak reminders while the driver asked for quiet (default on). */
    fun remindersSpeakWhenQuiet(): Boolean = readBoolean(KEY_REMINDERS_SPEAK_WHEN_QUIET, DEFAULT_REMINDERS_SPEAK_WHEN_QUIET)

    /** Stores the "speak reminders while quiet" toggle. */
    fun setRemindersSpeakWhenQuiet(enabled: Boolean) {
        putBoolean(KEY_REMINDERS_SPEAK_WHEN_QUIET, enabled)
    }

    /** `assistant_messages_enabled`: the driver uses the phone for messages (default on when granted; model-facing). */
    fun messagesEnabled(): Boolean = readBoolean(KEY_MESSAGES_ENABLED, DEFAULT_MESSAGES_ENABLED)

    /** Stores the messages capability toggle (model-facing: applies from the next conversation). */
    fun setMessagesEnabled(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_ENABLED, enabled)
    }

    /**
     * `assistant_messages_apps`: package names of the apps whose notifications the phone
     * captures; defaults to [DEFAULT_MESSAGES_APPS] (the six apps of LP.10).
     */
    fun messagesApps(): Set<String> = readStringSet(KEY_MESSAGES_APPS) ?: DEFAULT_MESSAGES_APPS

    /** Stores the message-app allowlist package names, trimmed. */
    fun setMessagesApps(apps: Set<String>) {
        putStringSet(KEY_MESSAGES_APPS, apps.map { it.trim() }.filter { it.isNotEmpty() }.toSet())
    }

    /** `assistant_messages_strip_sec`: visible time of the message strip, one of [MESSAGES_STRIP_SECONDS] (default 20 s). */
    fun messagesStripSec(): Int = readChoiceInt(KEY_MESSAGES_STRIP_SEC, DEFAULT_MESSAGES_STRIP_SEC, MESSAGES_STRIP_SECONDS)

    /** Stores the strip time; values outside [MESSAGES_STRIP_SECONDS] store the default 20 s. */
    fun setMessagesStripSec(seconds: Int): Int =
        putChoiceInt(KEY_MESSAGES_STRIP_SEC, seconds, MESSAGES_STRIP_SECONDS, DEFAULT_MESSAGES_STRIP_SEC)

    /** `assistant_messages_sound`: short chime on a new message (default on). */
    fun messagesSound(): Boolean = readBoolean(KEY_MESSAGES_SOUND, DEFAULT_MESSAGES_SOUND)

    /** Stores the message chime toggle. */
    fun setMessagesSound(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_SOUND, enabled)
    }

    /** `assistant_messages_auto_read`: read new messages automatically (default off). */
    fun messagesAutoRead(): Boolean = readBoolean(KEY_MESSAGES_AUTO_READ, DEFAULT_MESSAGES_AUTO_READ)

    /** Stores the automatic read-out toggle. */
    fun setMessagesAutoRead(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_AUTO_READ, enabled)
    }

    /**
     * `assistant_messages_offer_aloud`: with automatic reading off, ask aloud whether to read a
     * new message (default on).
     */
    fun messagesOfferAloud(): Boolean = readBoolean(KEY_MESSAGES_OFFER_ALOUD, DEFAULT_MESSAGES_OFFER_ALOUD)

    /** Stores the spoken read-out offer toggle. */
    fun setMessagesOfferAloud(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_OFFER_ALOUD, enabled)
    }

    /** `assistant_messages_offline_voice`: read messages with the offline voice (default off: assistant voice). */
    fun messagesOfflineVoice(): Boolean = readBoolean(KEY_MESSAGES_OFFLINE_VOICE, DEFAULT_MESSAGES_OFFLINE_VOICE)

    /** Stores the offline read-out voice toggle. */
    fun setMessagesOfflineVoice(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_OFFLINE_VOICE, enabled)
    }

    /** `assistant_messages_mask_codes`: hide one-time codes in read-out and model text (default on). */
    fun messagesMaskCodes(): Boolean = readBoolean(KEY_MESSAGES_MASK_CODES, DEFAULT_MESSAGES_MASK_CODES)

    /** Stores the one-time-code masking toggle. */
    fun setMessagesMaskCodes(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_MASK_CODES, enabled)
    }

    /** `assistant_messages_ai_text`: what message text reaches the model (default [MessagesAiText.ON_REQUEST]; model-facing). */
    fun messagesAiText(): MessagesAiText = MessagesAiText.fromWire(readStringOrNull(KEY_MESSAGES_AI_TEXT))

    /** Stores the message-text policy (model-facing: applies from the next conversation). */
    fun setMessagesAiText(policy: MessagesAiText) {
        putString(KEY_MESSAGES_AI_TEXT, policy.wire)
    }

    /**
     * `assistant_messages_read_chars`: characters of a message read per part, one of
     * [MESSAGES_READ_CHARS] (default 600); [MESSAGES_READ_CHARS_FULL] (0) means no limit. The
     * earlier choices 200, 400 and 800 read as 300, 600 and 1200.
     */
    fun messagesReadChars(): Int {
        val stored = readInt(KEY_MESSAGES_READ_CHARS, DEFAULT_MESSAGES_READ_CHARS)
        val current = LEGACY_MESSAGES_READ_CHARS[stored] ?: stored
        return current.takeIf { it in MESSAGES_READ_CHARS } ?: DEFAULT_MESSAGES_READ_CHARS
    }

    /** Stores the read-out length cap; values outside [MESSAGES_READ_CHARS] store the default 600. */
    fun setMessagesReadChars(chars: Int): Int =
        putChoiceInt(KEY_MESSAGES_READ_CHARS, chars, MESSAGES_READ_CHARS, DEFAULT_MESSAGES_READ_CHARS)

    /** `assistant_messages_groups`: group chat handling on the strip (default [MessagesGroups.SHOW]). */
    fun messagesGroups(): MessagesGroups = MessagesGroups.fromWire(readStringOrNull(KEY_MESSAGES_GROUPS))

    /** Stores the group-chat mode. */
    fun setMessagesGroups(mode: MessagesGroups) {
        putString(KEY_MESSAGES_GROUPS, mode.wire)
    }

    /** `assistant_messages_text_display`: when message text is on screen (default [MessageTextDisplay.WHEN_READ]). */
    fun messagesTextDisplay(): MessageTextDisplay =
        MessageTextDisplay.fromWire(readStringOrNull(KEY_MESSAGES_TEXT_DISPLAY))

    /** Stores when message text is on screen. */
    fun setMessagesTextDisplay(mode: MessageTextDisplay) {
        putString(KEY_MESSAGES_TEXT_DISPLAY, mode.wire)
    }

    /** `assistant_messages_mute_catch_up`: present unread messages of a mute once it ends (default on). */
    fun messagesMuteCatchUp(): Boolean = readBoolean(KEY_MESSAGES_MUTE_CATCH_UP, DEFAULT_MESSAGES_MUTE_CATCH_UP)

    /** Stores the catch-up after a mute toggle. */
    fun setMessagesMuteCatchUp(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_MUTE_CATCH_UP, enabled)
    }

    /**
     * `assistant_messages_mutes`: the driver's mute list as JSON, or blank. It holds names and
     * numbers the driver chose to mute, never message text, and is excluded from backups.
     */
    fun messagesMutes(): String = readString(KEY_MESSAGES_MUTES, "")

    /** Stores the mute list JSON. */
    fun setMessagesMutes(json: String) {
        putString(KEY_MESSAGES_MUTES, json)
    }

    /** `assistant_messages_keep_min`: minutes a thread is kept, one of [MESSAGES_KEEP_MINUTES] (default 60). */
    fun messagesKeepMin(): Int = readChoiceInt(KEY_MESSAGES_KEEP_MIN, DEFAULT_MESSAGES_KEEP_MIN, MESSAGES_KEEP_MINUTES)

    /** Stores the thread keep time; values outside [MESSAGES_KEEP_MINUTES] store the default 60. */
    fun setMessagesKeepMin(minutes: Int): Int =
        putChoiceInt(KEY_MESSAGES_KEEP_MIN, minutes, MESSAGES_KEEP_MINUTES, DEFAULT_MESSAGES_KEEP_MIN)

    /** `assistant_messages_backlog_min`: age of earlier messages fetched at connect, one of [MESSAGES_BACKLOG_MINUTES] (default 15; 0 disables). */
    fun messagesBacklogMin(): Int = readChoiceInt(KEY_MESSAGES_BACKLOG_MIN, DEFAULT_MESSAGES_BACKLOG_MIN, MESSAGES_BACKLOG_MINUTES)

    /** Stores the backlog age; values outside [MESSAGES_BACKLOG_MINUTES] store the default 15. */
    fun setMessagesBacklogMin(minutes: Int): Int =
        putChoiceInt(KEY_MESSAGES_BACKLOG_MIN, minutes, MESSAGES_BACKLOG_MINUTES, DEFAULT_MESSAGES_BACKLOG_MIN)

    /** `assistant_messages_read_back`: the agent reads a reply back before asking (default off; model-facing). */
    fun messagesReadBack(): Boolean = readBoolean(KEY_MESSAGES_READ_BACK, DEFAULT_MESSAGES_READ_BACK)

    /** Stores the read-back toggle (model-facing: applies from the next conversation). */
    fun setMessagesReadBack(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_READ_BACK, enabled)
    }

    /** `assistant_messages_saved_links`: keep saved reply links on the phone (default on). */
    fun messagesSavedLinks(): Boolean = readBoolean(KEY_MESSAGES_SAVED_LINKS, DEFAULT_MESSAGES_SAVED_LINKS)

    /** Stores the saved-reply-links toggle. */
    fun setMessagesSavedLinks(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_SAVED_LINKS, enabled)
    }

    /** `assistant_messages_link_days`: how long a saved reply link is kept, clamped to 1..30 days (default 7). */
    fun messagesLinkDays(): Int = readInt(KEY_MESSAGES_LINK_DAYS, DEFAULT_MESSAGES_LINK_DAYS)
        .coerceIn(MIN_MESSAGES_LINK_DAYS, MAX_MESSAGES_LINK_DAYS)

    /** Stores the saved-link lifetime in days, clamped to 1..30; returns the stored value. */
    fun setMessagesLinkDays(days: Int): Int =
        putClampedInt(KEY_MESSAGES_LINK_DAYS, days, MIN_MESSAGES_LINK_DAYS, MAX_MESSAGES_LINK_DAYS)

    /** `assistant_messages_sms_fallback`: route a new message through SMS when no chat route exists (default on). */
    fun messagesSmsFallback(): Boolean = readBoolean(KEY_MESSAGES_SMS_FALLBACK, DEFAULT_MESSAGES_SMS_FALLBACK)

    /** Stores the SMS fallback toggle. */
    fun setMessagesSmsFallback(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_SMS_FALLBACK, enabled)
    }

    /** `assistant_messages_play_marks_read`: playing a message also marks it read on the phone (default off). */
    fun messagesPlayMarksRead(): Boolean = readBoolean(KEY_MESSAGES_PLAY_MARKS_READ, DEFAULT_MESSAGES_PLAY_MARKS_READ)

    /** Stores the "playing marks it read on the phone" toggle. */
    fun setMessagesPlayMarksRead(enabled: Boolean) {
        putBoolean(KEY_MESSAGES_PLAY_MARKS_READ, enabled)
    }

    /** `assistant_calls_missed_strip`: show the missed-call strip (default on). */
    fun callsMissedStrip(): Boolean = readBoolean(KEY_CALLS_MISSED_STRIP, DEFAULT_CALLS_MISSED_STRIP)

    /** Stores the missed-call strip toggle. */
    fun setCallsMissedStrip(enabled: Boolean) {
        putBoolean(KEY_CALLS_MISSED_STRIP, enabled)
    }

    /** `assistant_calls_announce_incoming`: announce incoming calls when the `calls` capability is granted (default on). */
    fun callsAnnounceIncoming(): Boolean = readBoolean(KEY_CALLS_ANNOUNCE_INCOMING, DEFAULT_CALLS_ANNOUNCE_INCOMING)

    /** Stores the incoming-call announcement toggle. */
    fun setCallsAnnounceIncoming(enabled: Boolean) {
        putBoolean(KEY_CALLS_ANNOUNCE_INCOMING, enabled)
    }

    /**
     * `assistant_calls_voice_answer`: answer and decline calls by voice when call control is ready.
     * Default off until gate G5 shows speech is audible over the car's ringtone (plan O-1); a
     * stored choice is always respected.
     */
    fun callsVoiceAnswer(): Boolean = readBoolean(KEY_CALLS_VOICE_ANSWER, DEFAULT_CALLS_VOICE_ANSWER)

    /** Stores the voice-answer toggle. */
    fun setCallsVoiceAnswer(enabled: Boolean) {
        putBoolean(KEY_CALLS_VOICE_ANSWER, enabled)
    }

    /** `assistant_calls_announce_unknown`: announce unknown caller numbers (default on). */
    fun callsAnnounceUnknown(): Boolean = readBoolean(KEY_CALLS_ANNOUNCE_UNKNOWN, DEFAULT_CALLS_ANNOUNCE_UNKNOWN)

    /** Stores the unknown-caller announcement toggle. */
    fun setCallsAnnounceUnknown(enabled: Boolean) {
        putBoolean(KEY_CALLS_ANNOUNCE_UNKNOWN, enabled)
    }

    /** `assistant_proactive_max_per_drive`: at most this many spoken proactive items per drive, clamped to 1..10 (default 3). */
    fun proactiveMaxPerDrive(): Int = readInt(KEY_PROACTIVE_MAX_PER_DRIVE, DEFAULT_PROACTIVE_MAX_PER_DRIVE)
        .coerceIn(MIN_PROACTIVE_MAX_PER_DRIVE, MAX_PROACTIVE_MAX_PER_DRIVE)

    /** Stores the per-drive limit, clamped to 1..10; returns the stored value. */
    fun setProactiveMaxPerDrive(count: Int): Int =
        putClampedInt(KEY_PROACTIVE_MAX_PER_DRIVE, count, MIN_PROACTIVE_MAX_PER_DRIVE, MAX_PROACTIVE_MAX_PER_DRIVE)

    /** `assistant_proactive_gap_min`: minimum gap between spoken proactive items, one of [PROACTIVE_GAP_MINUTES] (default 10 min). */
    fun proactiveGapMin(): Int = readChoiceInt(KEY_PROACTIVE_GAP_MIN, DEFAULT_PROACTIVE_GAP_MIN, PROACTIVE_GAP_MINUTES)

    /** Stores the minimum gap; values outside [PROACTIVE_GAP_MINUTES] store the default 10 min. */
    fun setProactiveGapMin(minutes: Int): Int =
        putChoiceInt(KEY_PROACTIVE_GAP_MIN, minutes, PROACTIVE_GAP_MINUTES, DEFAULT_PROACTIVE_GAP_MIN)

    /** `assistant_proactive_chime`: play a chime before a spoken proactive item (default on). */
    fun proactiveChime(): Boolean = readBoolean(KEY_PROACTIVE_CHIME, DEFAULT_PROACTIVE_CHIME)

    /** Stores the proactive chime toggle. */
    fun setProactiveChime(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_CHIME, enabled)
    }

    /** `assistant_proactive_briefing`: drive-start briefing mode (default [ProactiveBriefing.OFF]). */
    fun proactiveBriefing(): ProactiveBriefing = ProactiveBriefing.fromWire(readStringOrNull(KEY_PROACTIVE_BRIEFING))

    /** Stores the drive-start briefing mode. */
    fun setProactiveBriefing(mode: ProactiveBriefing) {
        putString(KEY_PROACTIVE_BRIEFING, mode.wire)
    }

    /** `assistant_proactive_briefing_when`: whether the briefing plays at start or when the car first moves (default [BriefingWhen.AT_START]). */
    fun proactiveBriefingWhen(): BriefingWhen = BriefingWhen.fromWire(readStringOrNull(KEY_PROACTIVE_BRIEFING_WHEN))

    /** Stores when the briefing plays. */
    fun setProactiveBriefingWhen(whenMode: BriefingWhen) {
        putString(KEY_PROACTIVE_BRIEFING_WHEN, whenMode.wire)
    }

    /** `assistant_proactive_briefing_items`: briefing items included; defaults to every [BriefingItem]. */
    fun proactiveBriefingItems(): Set<BriefingItem> {
        val stored = readStringSet(KEY_PROACTIVE_BRIEFING_ITEMS) ?: return DEFAULT_BRIEFING_ITEMS
        val items = BriefingItem.entries.filter { it.wire in stored }.toSet()
        return if (items.isEmpty() && stored.isNotEmpty()) DEFAULT_BRIEFING_ITEMS else items
    }

    /** Stores the briefing items as their wire names. */
    fun setProactiveBriefingItems(items: Set<BriefingItem>) {
        putStringSet(KEY_PROACTIVE_BRIEFING_ITEMS, items.map { it.wire }.toSet())
    }

    /** `assistant_proactive_leave`: leave-time alerts (default off). */
    fun proactiveLeave(): Boolean = readBoolean(KEY_PROACTIVE_LEAVE, false)

    /** Stores the leave-time alerts toggle. */
    fun setProactiveLeave(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_LEAVE, enabled)
    }

    /** `assistant_proactive_leave_lead_min`: minutes before leave-by that the alert fires, one of [PROACTIVE_LEAVE_LEAD_MINUTES] (default 10). */
    fun proactiveLeaveLeadMin(): Int =
        readChoiceInt(KEY_PROACTIVE_LEAVE_LEAD_MIN, DEFAULT_PROACTIVE_LEAVE_LEAD_MIN, PROACTIVE_LEAVE_LEAD_MINUTES)

    /** Stores the leave-time lead; values outside [PROACTIVE_LEAVE_LEAD_MINUTES] store the default 10 min. */
    fun setProactiveLeaveLeadMin(minutes: Int): Int =
        putChoiceInt(KEY_PROACTIVE_LEAVE_LEAD_MIN, minutes, PROACTIVE_LEAVE_LEAD_MINUTES, DEFAULT_PROACTIVE_LEAVE_LEAD_MIN)

    /** `assistant_proactive_late`: running-late offers while navigating to an event (default off). */
    fun proactiveLate(): Boolean = readBoolean(KEY_PROACTIVE_LATE, false)

    /** Stores the running-late offers toggle. */
    fun setProactiveLate(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_LATE, enabled)
    }

    /** `assistant_proactive_late_min`: minutes past the start before the running-late alert fires, one of [PROACTIVE_LATE_MINUTES] (default 5). */
    fun proactiveLateMin(): Int = readChoiceInt(KEY_PROACTIVE_LATE_MIN, DEFAULT_PROACTIVE_LATE_MIN, PROACTIVE_LATE_MINUTES)

    /** Stores the running-late threshold; values outside [PROACTIVE_LATE_MINUTES] store the default 5 min. */
    fun setProactiveLateMin(minutes: Int): Int =
        putChoiceInt(KEY_PROACTIVE_LATE_MIN, minutes, PROACTIVE_LATE_MINUTES, DEFAULT_PROACTIVE_LATE_MIN)

    /** `assistant_proactive_break`: break reminder after a long drive (default off). */
    fun proactiveBreak(): Boolean = readBoolean(KEY_PROACTIVE_BREAK, false)

    /** Stores the break reminder toggle. */
    fun setProactiveBreak(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_BREAK, enabled)
    }

    /** `assistant_proactive_break_hours`: drive hours before the break reminder, one of [PROACTIVE_BREAK_HOURS] (default 2 h). */
    fun proactiveBreakHours(): Float = readChoiceFloat(KEY_PROACTIVE_BREAK_HOURS, DEFAULT_PROACTIVE_BREAK_HOURS, PROACTIVE_BREAK_HOURS)

    /** Stores the break threshold; values outside [PROACTIVE_BREAK_HOURS] store the default 2 h. */
    fun setProactiveBreakHours(hours: Float): Float =
        putChoiceFloat(KEY_PROACTIVE_BREAK_HOURS, hours, PROACTIVE_BREAK_HOURS, DEFAULT_PROACTIVE_BREAK_HOURS)

    /** `assistant_proactive_closing`: closing-time warning for an assistant-started route (default off). */
    fun proactiveClosing(): Boolean = readBoolean(KEY_PROACTIVE_CLOSING, false)

    /** Stores the closing-time warning toggle. */
    fun setProactiveClosing(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_CLOSING, enabled)
    }

    /** `assistant_proactive_weather`: destination weather warning for an assistant-started route (default off). */
    fun proactiveWeather(): Boolean = readBoolean(KEY_PROACTIVE_WEATHER, false)

    /** Stores the destination weather warning toggle. */
    fun setProactiveWeather(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_WEATHER, enabled)
    }

    /** `assistant_proactive_arrival_summary`: arrival summary at park after a drive of at least 10 minutes (default off). */
    fun proactiveArrivalSummary(): Boolean = readBoolean(KEY_PROACTIVE_ARRIVAL_SUMMARY, false)

    /** Stores the arrival summary toggle. */
    fun setProactiveArrivalSummary(enabled: Boolean) {
        putBoolean(KEY_PROACTIVE_ARRIVAL_SUMMARY, enabled)
    }

    /**
     * `assistant_last_off_at_ms`: epoch milliseconds when the head unit last saw the car power
     * off (`powered` fell), or null when none is recorded. Device-bound content-free timestamp.
     */
    fun lastOffAtMs(): Long? = when (val raw = prefs.all[KEY_LAST_OFF_AT_MS]) {
        is Long -> raw.takeIf { it > 0L }
        is Int -> raw.toLong().takeIf { it > 0L }
        is String -> raw.trim().toLongOrNull()?.takeIf { it > 0L }
        else -> null
    }

    /** Stores the last car-off time in epoch milliseconds (`assistant_last_off_at_ms`). */
    fun setLastOffAtMs(atMs: Long) {
        prefs.edit().putLong(KEY_LAST_OFF_AT_MS, atMs).apply()
    }

    /**
     * `assistant_last_off_phone_ms`: the last car-off time on the phone-aligned clock, for comparing
     * with phone timestamps. Null when no off is recorded or the phone clock was unknown then.
     * Device-bound, content-free.
     */
    fun lastOffPhoneMs(): Long? = (prefs.all[KEY_LAST_OFF_PHONE_MS] as? Long)?.takeIf { it > 0L }

    /** Stores the last car-off time on the phone-aligned clock; null forgets the previous one. */
    fun setLastOffPhoneMs(atMs: Long?) {
        val editor = prefs.edit()
        if (atMs == null) editor.remove(KEY_LAST_OFF_PHONE_MS) else editor.putLong(KEY_LAST_OFF_PHONE_MS, atMs)
        editor.apply()
    }

    /**
     * `assistant_last_on_at_ms`: epoch milliseconds when the car was last on (`driveReady` or
     * `powered`, refreshed while on), or null when none is recorded. Device-bound, content-free;
     * the cold-start rule compares it with the persisted last-off and boot time (Section 4.8.6).
     */
    fun lastOnAtMs(): Long? = when (val raw = prefs.all[KEY_LAST_ON_AT_MS]) {
        is Long -> raw.takeIf { it > 0L }
        is Int -> raw.toLong().takeIf { it > 0L }
        is String -> raw.trim().toLongOrNull()?.takeIf { it > 0L }
        else -> null
    }

    /** Stores the last-on time in epoch milliseconds (`assistant_last_on_at_ms`). */
    fun setLastOnAtMs(atMs: Long) {
        prefs.edit().putLong(KEY_LAST_ON_AT_MS, atMs).apply()
    }

    /**
     * `assistant_first_drive_date`: ISO local service day (`YYYY-MM-DD`) of the first drive
     * already reported by `CarSignalsTracker`, or null before the first start; device-bound and
     * content-free so a process restart does not repeat the first-drive briefing (Section 4.8.6).
     */
    fun firstDriveDate(): String? = readStringOrNull(KEY_FIRST_DRIVE_DATE)?.takeIf { it.isNotBlank() }

    /** Stores the first-drive service day (`assistant_first_drive_date`). */
    fun setFirstDriveDate(date: String) {
        prefs.edit().putString(KEY_FIRST_DRIVE_DATE, date).apply()
    }

    // --- Migrations ---

    /**
     * Runs the one-time migrations into the new Section 4.20 keys; idempotent and safe to call on
     * every start. A marker in the `voice` prefs makes each migration run once.
     *
     * - `session_resume_window_sec` (Room, seconds) becomes `assistant_idle_minutes`: seconds to
     *   minutes rounded up, at least 2, at most 60. Only written when `assistant_idle_minutes` is
     *   not set yet; skipped without a marker when no [SettingsRepository] was supplied or the
     *   Room read fails, so a later instance retries it. Once migrated, the legacy Room value is
     *   blanked so the retired window is not carried forward (BUG-023 item 7); the key itself is
     *   excluded from every backup (`BackupParts.RUNTIME_SETTINGS_KEYS`).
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
        if (readBoolean(KEY_IDLE_MINUTES_MIGRATED, false)) {
            // A backup from a pre-purge build can carry the marker with the legacy Room value
            // still present; blank it so the retired window is not carried forward.
            purgeLegacyIdleWindow(repository)
            return
        }
        val hasNewValue = prefs.all.containsKey(KEY_IDLE_MINUTES)
        val legacy = runCatching {
            repository.getString(SettingsRepository.KEY_SESSION_RESUME_WINDOW_SEC, "")
        }.getOrNull() ?: return
        val migratedMinutes = legacy.trim().toIntOrNull()?.let { secondsToIdleMinutes(it) }
        prefs.edit().apply {
            if (!hasNewValue && migratedMinutes != null) putInt(KEY_IDLE_MINUTES, migratedMinutes)
            putBoolean(KEY_IDLE_MINUTES_MIGRATED, true)
        }.apply()
        purgeLegacyIdleWindow(repository)
    }

    /**
     * Blanks the retired `session_resume_window_sec` Room value once the idle window has been
     * migrated (BUG-023 item 7). Best effort: a failed read or write leaves the value for the
     * next start, where the already-migrated path calls this again.
     */
    private suspend fun purgeLegacyIdleWindow(repository: SettingsRepository) {
        val legacy = runCatching {
            repository.getString(SettingsRepository.KEY_SESSION_RESUME_WINDOW_SEC, "")
        }.getOrNull() ?: return
        if (legacy.isEmpty()) return
        runCatching { repository.setString(SettingsRepository.KEY_SESSION_RESUME_WINDOW_SEC, "") }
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

    private fun readStringSet(key: String): Set<String>? = when (val raw = prefs.all[key]) {
        is Set<*> -> raw.mapNotNull { (it as? String)?.trim() }.filter { it.isNotEmpty() }.toSet()
        is String -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        else -> null
    }

    private fun putStringSet(key: String, value: Set<String>) {
        prefs.edit().putStringSet(key, LinkedHashSet(value)).apply()
    }

    private fun readChoiceInt(key: String, fallback: Int, allowed: List<Int>): Int =
        readInt(key, fallback).takeIf { it in allowed } ?: fallback

    private fun putChoiceInt(key: String, value: Int, allowed: List<Int>, fallback: Int): Int {
        val normalized = if (value in allowed) value else fallback
        putInt(key, normalized)
        return normalized
    }

    private fun putClampedInt(key: String, value: Int, min: Int, max: Int): Int {
        val clamped = value.coerceIn(min, max)
        putInt(key, clamped)
        return clamped
    }

    private fun readChoiceFloat(key: String, fallback: Float, allowed: List<Float>): Float {
        val stored = readFloat(key, fallback)
        return allowed.firstOrNull { abs(it - stored) < FLOAT_EPSILON } ?: fallback
    }

    private fun putChoiceFloat(key: String, value: Float, allowed: List<Float>, fallback: Float): Float {
        val normalized = allowed.firstOrNull { abs(it - value) < FLOAT_EPSILON } ?: fallback
        prefs.edit().putFloat(key, normalized).apply()
        return normalized
    }

    private fun flag(value: Boolean): String = if (value) "on" else "off"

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
        const val KEY_QUESTION_LONG_WAIT = "assistant_question_long_wait"
        const val KEY_LIVE_TRANSCRIPTION = "assistant_live_transcription"
        const val KEY_SPEAKER_SEATS = "assistant_speaker_seats"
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

        // Assistant v3 keys (Section 4.13); all carry the `assistant_` prefix in the `voice` prefs.

        /** `link_device_address` (stored in `phonelink_secure`; device-bound, never restored). */
        const val KEY_LINK_DEVICE_ADDRESS = "assistant_link_device_address"

        /** `link_device_name` (stored in `phonelink_secure`; device-bound, never restored). */
        const val KEY_LINK_DEVICE_NAME = "assistant_link_device_name"

        /** Persisted capability snapshot from the last `session.hello` (AV-22). */
        const val KEY_LINK_CAPS = "assistant_link_caps"

        /** Persisted permission snapshot from the last `session.hello` (AV-22). */
        const val KEY_LINK_PERMISSIONS = "assistant_link_permissions"

        /** `link_use_calendar`: use the phone for calendar. */
        const val KEY_LINK_USE_CALENDAR = "assistant_link_use_calendar"

        /** `link_use_messages`: use the phone for messages. */
        const val KEY_LINK_USE_MESSAGES = "assistant_link_use_messages"

        /** `link_use_calls`: use the phone for calls. */
        const val KEY_LINK_USE_CALLS = "assistant_link_use_calls"

        /** `calendar_visible_ids`: phone calendar ids offered; empty means all visible. */
        const val KEY_CALENDAR_VISIBLE_IDS = "assistant_calendar_visible_ids"

        /** `calendar_detail_levels`: JSON object of calendar id to detail level. */
        const val KEY_CALENDAR_DETAIL_LEVELS = "assistant_calendar_detail_levels"

        /** `calendar_write_id`: calendar for new events. */
        const val KEY_CALENDAR_WRITE_ID = "assistant_calendar_write_id"

        /** `calendar_write_outstanding`: a confirmed calendar write was in flight when the app stopped. */
        const val KEY_CALENDAR_WRITE_OUTSTANDING = "assistant_calendar_write_outstanding"

        /** `calendar_restricted_accounts`: opaque account keys that had a restricted detail level (G6). */
        const val KEY_CALENDAR_RESTRICTED_ACCOUNTS = "assistant_calendar_restricted_accounts"

        /** `calendar_reminder_id`: calendar for time reminders. */
        const val KEY_CALENDAR_REMINDER_ID = "assistant_calendar_reminder_id"

        /** `calendar_context_next`: include the next event in `<context>`. */
        const val KEY_CALENDAR_CONTEXT_NEXT = "assistant_calendar_context_next"

        /** `calendar_event_minutes`: new-event length. */
        const val KEY_CALENDAR_EVENT_MINUTES = "assistant_calendar_event_minutes"

        /** `calendar_event_alert_min`: new-event alert lead; -1 means no alert. */
        const val KEY_CALENDAR_EVENT_ALERT_MIN = "assistant_calendar_event_alert_min"

        /** `calendar_reminder_minutes`: length of a time reminder item in the phone calendar (0 = point-in-time). */
        const val KEY_CALENDAR_REMINDER_MINUTES = "assistant_calendar_reminder_minutes"

        /** `calendar_leave_buffer_min`: leave-by buffer. */
        const val KEY_CALENDAR_LEAVE_BUFFER_MIN = "assistant_calendar_leave_buffer_min"

        /** `reminders_confirm`: ask before saving a reminder. */
        const val KEY_REMINDERS_CONFIRM = "assistant_reminders_confirm"

        /** `reminders_arrive_m`: arrival distance in metres. */
        const val KEY_REMINDERS_ARRIVE_M = "assistant_reminders_arrive_m"

        /** `reminders_leave_m`: leaving distance in metres. */
        const val KEY_REMINDERS_LEAVE_M = "assistant_reminders_leave_m"

        /** `reminders_announce_in_car`: announce phone-calendar reminders in the car. */
        const val KEY_REMINDERS_ANNOUNCE_IN_CAR = "assistant_reminders_announce_in_car"

        /** `reminders_speak_when_quiet`: speak reminders while the driver asked for quiet. */
        const val KEY_REMINDERS_SPEAK_WHEN_QUIET = "assistant_reminders_speak_when_quiet"

        /** `messages_enabled`: use the phone for messages. */
        const val KEY_MESSAGES_ENABLED = "assistant_messages_enabled"

        /** `messages_apps`: message-app allowlist package names. */
        const val KEY_MESSAGES_APPS = "assistant_messages_apps"

        /** `messages_strip_sec`: message strip visible time in seconds. */
        const val KEY_MESSAGES_STRIP_SEC = "assistant_messages_strip_sec"

        /** `messages_sound`: chime on a new message. */
        const val KEY_MESSAGES_SOUND = "assistant_messages_sound"

        /** `messages_auto_read`: read new messages automatically. */
        const val KEY_MESSAGES_AUTO_READ = "assistant_messages_auto_read"

        /** `messages_offer_aloud`: ask aloud whether to read a new message. */
        const val KEY_MESSAGES_OFFER_ALOUD = "assistant_messages_offer_aloud"

        /** `messages_offline_voice`: read messages with the offline voice. */
        const val KEY_MESSAGES_OFFLINE_VOICE = "assistant_messages_offline_voice"

        /** `messages_mask_codes`: hide one-time codes. */
        const val KEY_MESSAGES_MASK_CODES = "assistant_messages_mask_codes"

        /** `messages_ai_text`: what message text reaches the model. */
        const val KEY_MESSAGES_AI_TEXT = "assistant_messages_ai_text"

        /** `messages_read_chars`: read-out length cap. */
        const val KEY_MESSAGES_READ_CHARS = "assistant_messages_read_chars"

        /** `messages_groups`: group-chat handling on the strip. */
        const val KEY_MESSAGES_GROUPS = "assistant_messages_groups"

        /** `messages_text_display`: when message text is on screen. */
        const val KEY_MESSAGES_TEXT_DISPLAY = "assistant_messages_text_display"

        /** `messages_mute_catch_up`: present unread messages of a mute once it ends. */
        const val KEY_MESSAGES_MUTE_CATCH_UP = "assistant_messages_mute_catch_up"

        /** `messages_mutes`: JSON list of muted contacts and groups; never backed up. */
        const val KEY_MESSAGES_MUTES = "assistant_messages_mutes"

        /** `messages_keep_min`: thread keep time in minutes. */
        const val KEY_MESSAGES_KEEP_MIN = "assistant_messages_keep_min"

        /** `messages_backlog_min`: earlier messages fetched at connect, in minutes. */
        const val KEY_MESSAGES_BACKLOG_MIN = "assistant_messages_backlog_min"

        /** `messages_read_back`: read a reply back before asking. */
        const val KEY_MESSAGES_READ_BACK = "assistant_messages_read_back"

        /** `messages_saved_links`: keep saved reply links on the phone. */
        const val KEY_MESSAGES_SAVED_LINKS = "assistant_messages_saved_links"

        /** `messages_link_days`: saved reply link lifetime in days. */
        const val KEY_MESSAGES_LINK_DAYS = "assistant_messages_link_days"

        /** `messages_sms_fallback`: route a new message through SMS when no chat route exists. */
        const val KEY_MESSAGES_SMS_FALLBACK = "assistant_messages_sms_fallback"

        /** `messages_play_marks_read`: playing a message marks it read on the phone. */
        const val KEY_MESSAGES_PLAY_MARKS_READ = "assistant_messages_play_marks_read"

        /** `calls_missed_strip`: show the missed-call strip. */
        const val KEY_CALLS_MISSED_STRIP = "assistant_calls_missed_strip"

        /** `calls_announce_incoming`: announce incoming calls. */
        const val KEY_CALLS_ANNOUNCE_INCOMING = "assistant_calls_announce_incoming"

        /** `calls_voice_answer`: answer and decline calls by voice. */
        const val KEY_CALLS_VOICE_ANSWER = "assistant_calls_voice_answer"

        /** `calls_announce_unknown`: announce unknown caller numbers. */
        const val KEY_CALLS_ANNOUNCE_UNKNOWN = "assistant_calls_announce_unknown"

        /** `proactive_max_per_drive`: spoken proactive items per drive. */
        const val KEY_PROACTIVE_MAX_PER_DRIVE = "assistant_proactive_max_per_drive"

        /** `proactive_gap_min`: minimum gap between spoken proactive items, in minutes. */
        const val KEY_PROACTIVE_GAP_MIN = "assistant_proactive_gap_min"

        /** `proactive_chime`: chime before a spoken proactive item. */
        const val KEY_PROACTIVE_CHIME = "assistant_proactive_chime"

        /** `proactive_briefing`: drive-start briefing mode. */
        const val KEY_PROACTIVE_BRIEFING = "assistant_proactive_briefing"

        /** `proactive_briefing_when`: when the briefing plays. */
        const val KEY_PROACTIVE_BRIEFING_WHEN = "assistant_proactive_briefing_when"

        /** `proactive_briefing_items`: briefing items included. */
        const val KEY_PROACTIVE_BRIEFING_ITEMS = "assistant_proactive_briefing_items"

        /** `proactive_leave`: leave-time alerts. */
        const val KEY_PROACTIVE_LEAVE = "assistant_proactive_leave"

        /** `proactive_leave_lead_min`: minutes before leave-by that the alert fires. */
        const val KEY_PROACTIVE_LEAVE_LEAD_MIN = "assistant_proactive_leave_lead_min"

        /** `proactive_late`: running-late offers. */
        const val KEY_PROACTIVE_LATE = "assistant_proactive_late"

        /** `proactive_late_min`: minutes past the start before the running-late alert fires. */
        const val KEY_PROACTIVE_LATE_MIN = "assistant_proactive_late_min"

        /** `proactive_break`: break reminder. */
        const val KEY_PROACTIVE_BREAK = "assistant_proactive_break"

        /** `proactive_break_hours`: drive hours before the break reminder. */
        const val KEY_PROACTIVE_BREAK_HOURS = "assistant_proactive_break_hours"

        /** `proactive_closing`: closing-time warning. */
        const val KEY_PROACTIVE_CLOSING = "assistant_proactive_closing"

        /** `proactive_weather`: destination weather warning. */
        const val KEY_PROACTIVE_WEATHER = "assistant_proactive_weather"

        /** `proactive_arrival_summary`: arrival summary at park. */
        const val KEY_PROACTIVE_ARRIVAL_SUMMARY = "assistant_proactive_arrival_summary"

        /** Last car-off time (epoch ms) kept by `IgnitionSource`; content-free, device-bound. */
        const val KEY_LAST_OFF_AT_MS = "assistant_last_off_at_ms"

        /** Last car-off time on the phone-aligned clock, kept by `IgnitionSource`; device-bound. */
        const val KEY_LAST_OFF_PHONE_MS = "assistant_last_off_phone_ms"

        /** Last car-on time (epoch ms) kept by `IgnitionSource`; content-free, device-bound. */
        const val KEY_LAST_ON_AT_MS = "assistant_last_on_at_ms"

        /** First-drive service day (`YYYY-MM-DD`) kept by `CarSignalsTracker`; content-free, device-bound. */
        const val KEY_FIRST_DRIVE_DATE = "assistant_first_drive_date"

        // Assistant v3 defaults and allowed values (Section 4.13)
        const val DEFAULT_LINK_USE_CALENDAR = true
        const val DEFAULT_LINK_USE_MESSAGES = true
        const val DEFAULT_LINK_USE_CALLS = true
        const val DEFAULT_CALENDAR_CONTEXT_NEXT = true
        const val DEFAULT_CALENDAR_EVENT_MINUTES = 60
        const val MIN_CALENDAR_EVENT_MINUTES = 15
        const val MAX_CALENDAR_EVENT_MINUTES = 240

        /** `calendar_event_alert_min` value meaning "no alert". */
        const val CALENDAR_EVENT_ALERT_NONE = -1
        const val DEFAULT_CALENDAR_EVENT_ALERT_MIN = 15

        /** Allowed `assistant_calendar_event_alert_min` values; [CALENDAR_EVENT_ALERT_NONE] means no alert. */
        val CALENDAR_EVENT_ALERT_MINUTES: List<Int> = listOf(CALENDAR_EVENT_ALERT_NONE, 0, 5, 10, 15, 30, 60)
        const val DEFAULT_CALENDAR_REMINDER_MINUTES = 0

        /** Allowed `assistant_calendar_reminder_minutes` values. */
        val CALENDAR_REMINDER_MINUTES: List<Int> = listOf(0, 5, 15)
        const val DEFAULT_CALENDAR_LEAVE_BUFFER_MIN = 5
        const val MIN_CALENDAR_LEAVE_BUFFER_MIN = 0
        const val MAX_CALENDAR_LEAVE_BUFFER_MIN = 30
        const val DEFAULT_REMINDERS_CONFIRM = true
        const val DEFAULT_REMINDERS_ARRIVE_M = 400
        const val MIN_REMINDERS_ARRIVE_M = 100
        const val MAX_REMINDERS_ARRIVE_M = 2_000
        const val DEFAULT_REMINDERS_LEAVE_M = 200
        const val MIN_REMINDERS_LEAVE_M = 100
        const val MAX_REMINDERS_LEAVE_M = 1_000
        const val DEFAULT_REMINDERS_ANNOUNCE_IN_CAR = true
        const val DEFAULT_REMINDERS_SPEAK_WHEN_QUIET = true
        const val DEFAULT_MESSAGES_ENABLED = true

        /** Default message-app allowlist: the six packages of LP.10. */
        val DEFAULT_MESSAGES_APPS: Set<String> = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "org.thoughtcrime.securesms",
            "org.telegram.messenger",
        )

        const val DEFAULT_MESSAGES_STRIP_SEC = 20

        /** Allowed `assistant_messages_strip_sec` values. */
        val MESSAGES_STRIP_SECONDS: List<Int> = listOf(10, 20, 30, 60)
        const val DEFAULT_MESSAGES_SOUND = true
        const val DEFAULT_MESSAGES_AUTO_READ = false
        const val DEFAULT_MESSAGES_OFFER_ALOUD = true
        const val DEFAULT_MESSAGES_OFFLINE_VOICE = false
        const val DEFAULT_MESSAGES_MASK_CODES = true
        const val DEFAULT_MESSAGES_READ_CHARS = 600

        /** `assistant_messages_read_chars` value meaning "the full message". */
        const val MESSAGES_READ_CHARS_FULL = 0

        /** Allowed `assistant_messages_read_chars` values. */
        val MESSAGES_READ_CHARS: List<Int> = listOf(300, 600, 1200, MESSAGES_READ_CHARS_FULL)

        /** Stored values of the earlier choices and the choice each one became. */
        private val LEGACY_MESSAGES_READ_CHARS: Map<Int, Int> = mapOf(200 to 300, 400 to 600, 800 to 1200)
        const val DEFAULT_MESSAGES_MUTE_CATCH_UP = true
        const val DEFAULT_MESSAGES_KEEP_MIN = 60

        /** Allowed `assistant_messages_keep_min` values. */
        val MESSAGES_KEEP_MINUTES: List<Int> = listOf(15, 30, 60, 120)
        const val DEFAULT_MESSAGES_BACKLOG_MIN = 15

        /** Allowed `assistant_messages_backlog_min` values; 0 turns the backlog call off. */
        val MESSAGES_BACKLOG_MINUTES: List<Int> = listOf(0, 5, 15, 30)
        const val DEFAULT_MESSAGES_READ_BACK = false
        const val DEFAULT_MESSAGES_SAVED_LINKS = true
        const val DEFAULT_MESSAGES_LINK_DAYS = 7
        const val MIN_MESSAGES_LINK_DAYS = 1
        const val MAX_MESSAGES_LINK_DAYS = 30
        const val DEFAULT_MESSAGES_SMS_FALLBACK = true
        const val DEFAULT_MESSAGES_PLAY_MARKS_READ = false
        const val DEFAULT_CALLS_MISSED_STRIP = true
        const val DEFAULT_CALLS_ANNOUNCE_INCOMING = true

        /** Off until G5 passes; announcing the caller stays on (plan O-1). */
        const val DEFAULT_CALLS_VOICE_ANSWER = false
        const val DEFAULT_CALLS_ANNOUNCE_UNKNOWN = true
        const val DEFAULT_PROACTIVE_MAX_PER_DRIVE = 3
        const val MIN_PROACTIVE_MAX_PER_DRIVE = 1
        const val MAX_PROACTIVE_MAX_PER_DRIVE = 10
        const val DEFAULT_PROACTIVE_GAP_MIN = 10

        /** Allowed `assistant_proactive_gap_min` values. */
        val PROACTIVE_GAP_MINUTES: List<Int> = listOf(5, 10, 20, 30)
        const val DEFAULT_PROACTIVE_CHIME = true

        /** Default briefing items: every [BriefingItem] (the time is always included). */
        val DEFAULT_BRIEFING_ITEMS: Set<BriefingItem> = BriefingItem.entries.toSet()
        const val DEFAULT_PROACTIVE_LEAVE_LEAD_MIN = 10

        /** Allowed `assistant_proactive_leave_lead_min` values. */
        val PROACTIVE_LEAVE_LEAD_MINUTES: List<Int> = listOf(5, 10, 15, 20)
        const val DEFAULT_PROACTIVE_LATE_MIN = 5

        /** Allowed `assistant_proactive_late_min` values. */
        val PROACTIVE_LATE_MINUTES: List<Int> = listOf(3, 5, 10)
        const val DEFAULT_PROACTIVE_BREAK_HOURS = 2f

        /** Allowed `assistant_proactive_break_hours` values. */
        val PROACTIVE_BREAK_HOURS: List<Float> = listOf(1.5f, 2f, 2.5f, 3f)
        private const val FLOAT_EPSILON = 1e-4f

        /**
         * Device-bound v3 keys excluded from every backup (Section 4.13): another head unit or
         * phone asks for pairing, capability facts and calendar choices again. Added to
         * `BackupManager.EXCLUDED_PREFS_KEYS["voice"]`.
         */
        val BACKUP_EXCLUDED_KEYS: Set<String> = setOf(
            KEY_LINK_DEVICE_ADDRESS,
            KEY_LINK_DEVICE_NAME,
            KEY_LINK_CAPS,
            KEY_LINK_PERMISSIONS,
            KEY_CALENDAR_VISIBLE_IDS,
            KEY_CALENDAR_DETAIL_LEVELS,
            KEY_CALENDAR_WRITE_ID,
            KEY_CALENDAR_REMINDER_ID,
            KEY_CALENDAR_WRITE_OUTSTANDING,
            KEY_CALENDAR_RESTRICTED_ACCOUNTS,
            KEY_MESSAGES_MUTES,
            KEY_LAST_OFF_AT_MS,
            KEY_LAST_OFF_PHONE_MS,
            KEY_LAST_ON_AT_MS,
            KEY_FIRST_DRIVE_DATE,
        )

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

        /** Default follow-up listening window in seconds; see [AssistantSettingsChoices]. */
        const val DEFAULT_FOLLOW_UP_SEC = AssistantSettingsChoices.DEFAULT_FOLLOW_UP_SEC
        const val DEFAULT_SILENCE_THRESHOLD_MS = 800
        const val DEFAULT_QUESTION_LONG_WAIT = true
        const val MIN_SILENCE_THRESHOLD_MS = 300
        const val MAX_SILENCE_THRESHOLD_MS = 10_000
        const val DEFAULT_LIVE_TRANSCRIPTION = true
        const val DEFAULT_SPEAKER_SEATS = true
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

        /** Allowed `assistant_follow_up_sec` values (seconds); shared from [AssistantSettingsChoices]. */
        val FOLLOW_UP_SECONDS: List<Int> = AssistantSettingsChoices.FOLLOW_UP_SECONDS

        /** Allowed `assistant_card_seconds` values (seconds). */
        val CARD_SECONDS: List<Int> = listOf(10, 15, 20, 30)

        /**
         * Settings whose change starts a new conversation at the next turn (AV-15). The v3
         * additions (Section 4.10 item 19) are the ones that change the offered tools, System[0]
         * or `<context>`: the link capability facts and toggles, `<context next>`, the messages
         * capability, the message-text policy and the read-back prompt variant. Speech, strip,
         * timing and per-calendar view settings apply immediately and are not listed.
         */
        val MODEL_FACING_KEYS: Set<String> = setOf(
            KEY_REPLY_STYLE,
            KEY_PROACTIVE_MEMORY,
            KEY_CARDS,
            VoiceLanguage.PREF_KEY,
            KEY_AGENT_NAME,
            KEY_AGENT_PERSONA,
            KEY_AGENT_GENDER,
            KEY_EARLIER_TODAY,
            KEY_LINK_CAPS,
            KEY_LINK_PERMISSIONS,
            KEY_LINK_USE_CALENDAR,
            KEY_LINK_USE_MESSAGES,
            KEY_LINK_USE_CALLS,
            KEY_CALENDAR_CONTEXT_NEXT,
            KEY_MESSAGES_ENABLED,
            KEY_MESSAGES_AI_TEXT,
            KEY_MESSAGES_READ_BACK,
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
            toggleFrom(snapshot(prefs)[KEY_LIVE_TRANSCRIPTION], DEFAULT_LIVE_TRANSCRIPTION)

        /** Reads the driver and passenger recognition toggle from [prefs], like [speakerSeatsEnabled]. */
        fun speakerSeatsEnabledFromPrefs(prefs: SharedPreferences): Boolean =
            toggleFrom(snapshot(prefs)[KEY_SPEAKER_SEATS], DEFAULT_SPEAKER_SEATS)

        private fun toggleFrom(raw: Any?, default: Boolean): Boolean = when (raw) {
            is Boolean -> raw
            is String -> raw.trim().lowercase(Locale.ROOT).toBooleanStrictOrNull() ?: default
            else -> default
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
            liveTranscription = toggleFrom(all[KEY_LIVE_TRANSCRIPTION], DEFAULT_LIVE_TRANSCRIPTION),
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

/**
 * Allowed settings values and defaults shared by [AssistantSettings] and pure-Kotlin consumers
 * such as the setup preset codec, which must not load Android types. A top-level object so
 * reading it does not initialise [AssistantSettings].
 */
object AssistantSettingsChoices {
    /** Default follow-up listening window in seconds. */
    const val DEFAULT_FOLLOW_UP_SEC: Int = 8

    /** Allowed `assistant_follow_up_sec` values (seconds). */
    val FOLLOW_UP_SECONDS: List<Int> = listOf(0, 5, 8, 15)
}
