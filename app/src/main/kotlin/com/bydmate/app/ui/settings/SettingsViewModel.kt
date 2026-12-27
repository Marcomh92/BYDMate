package com.bydmate.app.ui.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import android.os.Environment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Intent
import android.util.Log
import android.os.SystemClock
import com.bydmate.app.agent.CheckStatus
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmWireProtocol
import com.bydmate.app.agent.OpenCodeGoModel
import com.bydmate.app.agent.OpenCodeGoModels
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.calendar.effectiveCalendarDetailLevel
import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.BriefingWhen
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.ReasoningEffort
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.NameHint
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.ports.keepsSlotCoordinates
import com.bydmate.app.assistant.ports.normalizeCoordPrecision
import com.bydmate.app.assistant.services.MemoryService
import com.bydmate.app.assistant.services.SavedPlacesService
import com.bydmate.app.phonelink.LinkFirstExchange
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.cluster.ClusterEntryPoint
import com.bydmate.app.navdata.NavigatorTextCapture
import com.bydmate.app.data.backup.AutoBackupPeriod
import com.bydmate.app.data.backup.AutoBackupRunner
import com.bydmate.app.data.backup.AutoBackupScheduler
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TelegramChat
import com.bydmate.app.data.backup.TelegramError
import com.bydmate.app.data.backup.TelegramSinkException
import com.bydmate.app.data.setup.AndroidSetupPresetRuntime
import com.bydmate.app.data.setup.SetupPresetApplier
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPresetFiles
import com.bydmate.app.data.setup.SetupPresetParseResult
import com.bydmate.app.data.setup.SetupPreview
import com.bydmate.app.data.telegram.ReportField
import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.BuildConfig
import com.bydmate.app.data.push.fidRecorderEnabled
import com.bydmate.app.helper.push.FID_REC_NO_ERROR
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.remote.OpenRouterModel
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.cost.MeasuredLosses
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.ui.setup.AssistantSettingsPort
import com.bydmate.app.util.applyAppLanguage
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.R
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.bydmate.app.data.vehicle.DumpFidsResult
import com.bydmate.app.data.vehicle.NativeAssistant
import com.bydmate.app.data.vehicle.SeatChannel
import com.bydmate.app.data.vehicle.SeatChannelStore
import com.bydmate.app.service.BootReceiver
import com.bydmate.app.service.TrackingService
import com.bydmate.app.cluster.DEFAULT_VOICE_KEYCODE
import com.bydmate.app.cluster.voiceCompanionsToCsv
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.MediaAction
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceAudioPrefs
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceModelDownloads
import com.bydmate.app.voice.VoiceOverlayText
import com.bydmate.app.voice.VoiceSamples
import com.bydmate.app.voice.SttRouteResolver
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.SttProviderCatalog
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.visibleTtsSource
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * UI state for the Settings screen.
 * Contains current setting values and export operation status.
 */
/** Numbers behind a refused model download, in MB, ready for the error string. */
/** A finished manual save (#238): the file in Download and the Telegram line; null = no bot connected. */
data class SavedBackup(val file: File, val telegramStatus: String?)

/** A backup picked for restore and the parts its manifest lists (#238). */
data class RestoreChoice(val file: File, val parts: Set<BackupPart>)

/** The bot backups go to and the chat it sends them into. */
data class TgBackupBinding(val botName: String, val chatName: String)

data class SpaceShortfall(val requiredMb: Long, val availableMb: Long) {
    companion object {
        private const val BYTES_PER_MB = 1024L * 1024L

        /** Maps the manager's storage failure onto UI numbers; any other failure (network,
         *  corrupt archive) is not a shortfall and yields null, so the generic error shows. */
        fun from(error: Throwable?): SpaceShortfall? =
            (error as? GigaAmModelManager.InsufficientStorageException)?.let {
                SpaceShortfall(it.requiredBytes / BYTES_PER_MB, it.availableBytes / BYTES_PER_MB)
            }
    }
}

/** Progress of the place dialog's save through [SettingsViewModel.saveMemoryPlace]. */
enum class MemoryPlaceSaveState {
    /** No save in flight and no outcome to show. */
    IDLE,

    /** A save of the session in [MemoryUiState.placeSaveSession] is in flight; the dialog disables Save. */
    SAVING,

    /** The save of the session in [MemoryUiState.placeSaveSession] succeeded; that dialog closes. */
    SAVED,

    /** The save was refused because the memory block is full; the dialog says so and allows a retry. */
    MEMORY_FULL,

    /** The save of the session in [MemoryUiState.placeSaveSession] failed; the dialog shows the error and allows a retry. */
    FAILED,
}

/** Contact lookup of the name dialog (Settings → Assistant → Memory). */
sealed interface NameContactsState {
    data object Idle : NameContactsState

    data object Searching : NameContactsState

    /** Distinct contact names that matched; empty when nothing did. */
    data class Found(val names: List<String>) : NameContactsState

    /** The contacts could not be read or were still loading. */
    data object Unavailable : NameContactsState
}

/**
 * State of the Settings → Assistant → Memory page (MemoryStore v3, Section 4.12).
 *
 * The stored fields mirror [MemoryStore] and [AssistantSettings]; the address-lookup and
 * place-save fields hold transient progress while the place dialog is open.
 */
data class MemoryUiState(
    /** `assistant_proactive_memory`: the agent saves lasting things without being asked. */
    val proactive: Boolean = true,
    /** Place slots in canonical order: `home`, `work`, then labelled extras by label. */
    val places: List<PlaceSlot> = emptyList(),
    /** Comfort preference text by preference; an absent key means never set. */
    val comfort: Map<ComfortPreference, String> = emptyMap(),
    /** Stored facts, oldest first. */
    val facts: List<MemoryFact> = emptyList(),
    /** `agent_memory_max_facts`: fact limit, default 30, range 5–50. */
    val maxFacts: Int = AssistantSettings.DEFAULT_MEMORY_MAX_FACTS,
    /** The query whose address lookup is in flight or finished; null when no lookup was made. */
    val addressQuery: String? = null,
    /** True while the address lookup for [addressQuery] runs. */
    val addressSearching: Boolean = false,
    /** Candidates of the last address lookup; empty before a lookup or when nothing matched. */
    val addressCandidates: List<AddressCandidate> = emptyList(),
    /** True when the last address lookup failed. */
    val addressFailed: Boolean = false,
    /** Outcome of the place save of [placeSaveSession], observed only by the dialog that owns that session. */
    val placeSaveState: MemoryPlaceSaveState = MemoryPlaceSaveState.IDLE,
    /**
     * Dialog session the current [placeSaveState] belongs to, as returned by
     * [SettingsViewModel.beginMemoryPlaceSession]; 0 when no dialog session was started. A dialog
     * ignores a save outcome whose session differs from its own, so a save from a closed dialog
     * can never close or mark the next one.
     */
    val placeSaveSession: Long = 0L,
    /** Names speech recognition gets wrong, oldest first. */
    val names: List<NameHint> = emptyList(),
    /** Progress and result of the name dialog's contact lookup. */
    val nameContacts: NameContactsState = NameContactsState.Idle,
) {
    /** True when at least one place slot, comfort preference, fact or name is stored. */
    val hasContent: Boolean
        get() = places.isNotEmpty() || comfort.isNotEmpty() || facts.isNotEmpty() || names.isNotEmpty()

    /** The slot stored under the normalized [label], or null when not set. */
    fun placeSlot(label: String): PlaceSlot? = places.firstOrNull { it.label == label }
}

data class SettingsUiState(
    val batteryCapacity: String = SettingsRepository.DEFAULT_BATTERY_CAPACITY,
    val homeTariff: String = SettingsRepository.DEFAULT_HOME_TARIFF,
    val dcTariff: String = SettingsRepository.DEFAULT_DC_TARIFF,
    val units: String = SettingsRepository.DEFAULT_UNITS,
    val pressureUnit: String = SettingsRepository.DEFAULT_PRESSURE_UNIT,
    val currency: String = SettingsRepository.DEFAULT_CURRENCY,
    val currencySymbol: String = "BYN",
    val chargeConnector: ChargeConnector = ChargeConnector.GBT,
    val appVersion: String = "0.0.0",
    val updateDialogState: UpdateState = UpdateState.Idle,
    val showUpdateDialog: Boolean = false,
    val logSaveStatus: String? = null,
    val isRecordingLogs: Boolean = false,
    /** File of the last finished log recording; null = none since the app started. */
    val lastLogPath: String? = null,
    /** True when the current [lastLogPath] has already been uploaded to Telegram (#417). */
    val lastLogSent: Boolean = false,
    /** The send-to-Telegram upload of the saved log ([R.string.settings_log_tg_send]) is running (#324). */
    val logSending: Boolean = false,
    /** The fid recorder row is a diagnostic tool: shown on -test and local debug builds only. */
    val fidRecorderVisible: Boolean = fidRecorderEnabled(BuildConfig.VERSION_NAME, BuildConfig.DEBUG),
    val fidRecorderRunning: Boolean = false,
    /** Path of the file the current or last run wrote, with its size; null before the first run. */
    val fidRecorderFile: String? = null,
    /** Why the last start registered nothing (no file, daemon unreachable); null when it ran. */
    val fidRecorderError: String? = null,
    val consumptionGood: String = SettingsRepository.DEFAULT_CONSUMPTION_GOOD,
    val consumptionBad: String = SettingsRepository.DEFAULT_CONSUMPTION_BAD,
    val rangeCalcMethod: String = SettingsRepository.DEFAULT_RANGE_CALC_METHOD,
    val manualRangeTable: List<SettingsRepository.ManualRangePoint> = SettingsRepository.defaultManualRangeTable(),
    val showManualRangeTableDialog: Boolean = false,
    val lastBootInfo: String? = null,
    val openRouterApiKey: String = "",
    val openRouterModel: String = "",
    /** Exa (api.exa.ai) BYOK for the web_search tool. Empty = openrouter:web_search fallback. */
    val exaApiKey: String = "",
    /** Brave Search API BYOK: web_search llm_context and the Brave tool pack. Empty = disabled. */
    val braveApiKey: String = "",
    val openRouterModelName: String = "",
    val showModelPicker: Boolean = false,
    val availableModels: List<OpenRouterModel> = emptyList(),
    val modelsLoading: Boolean = false,
    /** Newest period first — the order the tariff periods dialog ([R.string.settings_tariff_periods_title]) lists them in. */
    val tariffPeriods: List<TariffPeriodEntity> = emptyList(),
    val tariffRecalcStatus: String? = null,
    /** Why the last period could not be saved; shown in the dialog, cleared on the next try. */
    val tariffPeriodError: String? = null,
    /** Losses derived from the meter readings the driver typed in; null until one exists. */
    val measuredLosses: MeasuredLosses? = null,
    // Hidden Smart Home settings (unlocked by tapping version 7 times)
    val devModeUnlocked: Boolean = false,
    val aliceEndpoint: String = "",
    val aliceApiKey: String = "",
    val aliceEnabled: Boolean = false,
    val aliceSaveStatus: String? = null,
    val autoCheckUpdates: Boolean = true,
    val abrpTelemetryEnabled: Boolean = false,
    val abrpUserToken: String = "",
    val abrpSendLocation: Boolean = false,
    val abrpSaveStatus: String? = null,
    val webhookEnabled: Boolean = false,
    val webhookUrl: String = "",
    val webhookSecret: String = "",
    val webhookSendLocation: Boolean = false,
    val webhookSaveStatus: String? = null,
    /** Status of the last config backup/restore operation. Red if starts with error prefix. */
    val configStatus: String? = null,
    /** Backups offered by the restore picker, newest first. Null = picker closed. */
    val restoreCandidates: List<File>? = null,
    /** Non-null = the restore-choice dialog ([R.string.settings_config_restore_dialog_title]) is open. */
    val restoreChoice: RestoreChoice? = null,
    /** A restore runs: save and restore stay disabled until it ends (the app restarts on success). */
    val restoreInProgress: Boolean = false,
    /** Result of the last manual save; non-null = the share dialog ([R.string.settings_backup_share]) is open. */
    val savedBackup: SavedBackup? = null,
    /** Parts the manual save offers checked: the last choice (#238). */
    val manualBackupParts: Set<BackupPart> = BackupPart.DEFAULT,
    // Setup presets (bydmate_setup_*.json)
    val presetStatus: String? = null,
    val presetInProgress: Boolean = false,
    val savedPresetFile: File? = null,
    val presetCandidates: List<File>? = null,
    val presetPickError: String? = null,
    val presetPreview: SetupPreview? = null,
    val presetApplyEpoch: Int = 0,
    // Automatic backup (#237)
    val autoBackupPeriod: AutoBackupPeriod = AutoBackupPeriod.OFF,
    val autoBackupParts: Set<BackupPart> = BackupPart.DEFAULT,
    /** 0 = never ran. */
    val autoBackupLastTs: Long = 0L,
    val autoBackupLastResult: String = "",
    val tgBackupToken: String = "",
    /** Progress or error of the last Telegram backup check ([R.string.settings_tg_backup_check]); null = nothing to say. */
    val tgBackupStatus: String? = null,
    val tgBackupChecking: Boolean = false,
    /**
     * One-time code the user sends to the bot to bind their chat; lives until a successful binding.
     * Non-null = the stepper is on the code step.
     */
    val tgBackupCode: String? = null,
    /** Bot found by the last Telegram backup check ([R.string.settings_tg_backup_check]); the code step names it. */
    val tgBackupBotName: String = "",
    /** Non-null = a bot is connected, the stepper is on the done step. */
    val tgBackupBinding: TgBackupBinding? = null,
    /** Power-off Telegram report (3.19): the switch and its items. */
    val tgReportOffEnabled: Boolean = false,
    val tgReportOffFields: Set<ReportField> = ReportField.DEFAULT,
    /** Automatic Telegram upload of the recorded log ([R.string.settings_tg_log_auto_title], #324). */
    val tgLogAutoSendEnabled: Boolean = false,
    /** Status of the last fid-catalog dump. Null = idle. Red if starts with error prefix. */
    val fidDumpStatus: String? = null,
    val mapTileSource: String = SettingsRepository.DEFAULT_MAP_TILE_SOURCE,
    // Voice settings
    val voiceEnabled: Boolean = false,
    val voiceKeycode: Int = 0,
    // TTS settings (offline synthesis of agent replies)
    val ttsEnabled: Boolean = false,
    val ttsVoice: String = TtsModelManager.DEFAULT_VOICE_ID,
    /** Voice ids whose model is on disk. Voices sharing a modelDirId (artem/alena) are
     *  always both present or both absent, since they share the download. */
    val ttsReadyVoices: Set<String> = emptySet(),
    /** voiceId -> 0..100 while downloading; absent = idle. Independent per voice. */
    val ttsDownloadProgress: Map<String, Int> = emptyMap(),
    val ttsDownloadFailed: Set<String> = emptySet(),
    val ttsRate: Float = 1.0f,
    val ttsLiveliness: Int = 33,
    /** Assistant output gain in percent (0..100) relative to the chosen system channel volume. */
    val assistantVolume: Int = VoiceAudioPrefs.DEFAULT_ASSISTANT_VOLUME,
    /** Assistant output channel; AUTO keeps the capability-detected BYD stream route. */
    val assistantOutputRoute: AssistantOutputRoute = VoiceAudioPrefs.DEFAULT_OUTPUT_ROUTE,
    /** What happens to playing media while the assistant is listening. */
    val mediaOnListen: MediaAction = VoiceAudioPrefs.DEFAULT_MEDIA_ACTION,
    /** What happens to playing media while the assistant is speaking. */
    val mediaOnSpeak: MediaAction = VoiceAudioPrefs.DEFAULT_MEDIA_ACTION,
    // Wave N: online TTS source ("offline" or an online backend id from OnlineProviderCatalog)
    val ttsSource: String = TtsRouter.OFFLINE,
    /** Selected voice id keyed by [OnlineVoiceCatalog.prefKey] for every selectable online source x male/female. */
    val onlineVoiceSelection: Map<String, String> = emptyMap(),
    val minimaxProvider: String = "official",
    /** Never expose the raw MiniMax key in state -- only whether one is saved. */
    val minimaxKeySet: Boolean = false,
    /** Never expose the raw ElevenLabs key in state -- only whether one is saved. */
    val elevenLabsKeySet: Boolean = false,
    /** Selected online TTS model per provider id, resolved through [OnlineProviderCatalog]. */
    val onlineTtsModels: Map<String, String> = emptyMap(),
    // GigaAM ASR and shared silero VAD download state
    val vadReady: Boolean = false,
    val vadDownloadProgress: Int = -1,
    val vadDownloadFailed: Boolean = false,
    val asrReady: Set<String> = emptySet(),
    val asrDownloadProgress: Map<String, Int> = emptyMap(),
    val asrDownloadPhase: Map<String, GigaAmModelManager.Phase> = emptyMap(),
    val asrDownloadFailed: Set<String> = emptySet(),
    val asrSpaceShortfall: Map<String, SpaceShortfall> = emptyMap(),
    /** When true, the native BYD voice assistant is disabled (pm disable-user). */
    val disableNativeAssistant: Boolean = false,
    /** The warning shown before [disableNativeAssistant] is switched on. */
    val showDisableNativeAssistantDialog: Boolean = false,
    // Voice agent (Phase 1, hidden)
    val agentEnabled: Boolean = false,
    val modelTestResult: String? = null,
    val modelTestRunning: Boolean = false,
    // Agent identity: display/wake name + persona (spoken-reply style) + gender ("m"/"f") + voice language
    val agentName: String = "",
    val agentPersona: String = AgentPersona.NAVIGATOR.id,
    val seasonalPersonasUnlocked: Boolean = false,
    val agentGender: String = "m",
    val voiceLanguage: String = VoiceLanguage.RU.code,
    /** D-NAV-1: which map app the navigate action opens — Google Maps is the default, the other
     *  installed navigators stay selectable. `normalize()` in RouteNavigatorUris maps unknown
     *  values to Google, so this default and the resolver agree. */
    val routeNavigator: String = com.bydmate.app.data.automation.RouteNavigatorUris.GOOGLE,
    /** Google Maps multi-stop strategy (D2.0): `legs` guides one stop at a time, `native` starts
     *  the multi-stop preview and presses Start; blank or unknown stored values mean `legs`. */
    val googleMultistopMode: GoogleMultistopMode = GoogleMultistopMode.LEGS,
    /** True while the opt-in in-memory navigator text capture is running (auto-off after 15 min). */
    val captureNavigatorText: Boolean = false,
    // Assistant behaviour (Section 4.20), stored in the "voice" prefs through AssistantSettings
    /** Reasoning effort for the LLM transport: minimal, low or medium. */
    val assistantReasoningEffort: ReasoningEffort = ReasoningEffort.MINIMAL,
    /** Minutes an idle conversation stays alive (2..60); checked when the driver speaks or presses again. */
    val assistantIdleMinutes: Int = AssistantSettings.DEFAULT_IDLE_MINUTES,
    /** Seconds the mic stays open after a statement (0/5/8/15); 0 closes right away. */
    val assistantFollowUpSec: Int = AssistantSettings.DEFAULT_FOLLOW_UP_SEC,
    /** Milliseconds of trailing silence that ends the phrase (300..10000); applies from the next listening session. */
    val assistantSilenceThresholdMs: Int = AssistantSettings.DEFAULT_SILENCE_THRESHOLD_MS,
    /** Show interim recognized text while the driver speaks (local GigaAM models only). */
    val assistantLiveTranscription: Boolean = AssistantSettings.DEFAULT_LIVE_TRANSCRIPTION,
    /** Offline STT choice for the active assistant language: `auto`, `cloud` or a model id. */
    val sttOfflineChoice: String = SttRouteResolver.OFFLINE_AUTO,
    /** Online STT provider choice: `auto` or a visible provider id. */
    val sttSource: String = SttProviderCatalog.SOURCE_AUTO,
    /** Selected online STT model per provider id, resolved through [SttProviderCatalog]. */
    val sttOnlineModels: Map<String, String> = emptyMap(),
    /** Fall back to the ready local model when cloud transcription fails. */
    val sttLocalFallback: Boolean = AssistantSettings.DEFAULT_STT_LOCAL_FALLBACK,
    /** Offline model ids locked from deletion: explicit selections and ready Auto baselines. */
    val sttLockedSpecIds: Set<String> = emptySet(),
    val assistantWaitCue: Boolean = true,
    val assistantQuestionLongWait: Boolean = AssistantSettings.DEFAULT_QUESTION_LONG_WAIT,
    val assistantSpeakerSeats: Boolean = AssistantSettings.DEFAULT_SPEAKER_SEATS,
    /** Brief or normal replies; model-facing, applies from the next conversation. */
    val assistantReplyStyle: ReplyStyle = ReplyStyle.BRIEF,
    val assistantEarlierToday: Boolean = true,
    /** Cards on screen; model-facing, applies from the next conversation. */
    val assistantCards: Boolean = true,
    /** Base card time in seconds (10/15/20/30); lists and confirmations stay 10 s longer. */
    val assistantCardSeconds: Int = AssistantSettings.DEFAULT_CARD_SECONDS,
    val assistantCardTextSize: CardTextSize = CardTextSize.STANDARD,
    /** Preferred side of the chat where cards open; falls back to the best free side when there is no room. */
    val assistantCardPosition: AssistantCardPosition = AssistantCardPosition.BELOW,
    val assistantConfirmAllCalls: Boolean = false,
    val assistantAnnounceCalls: Boolean = true,
    /** Place backend for `place_details` (on-route searches included) and the place fallback of
     *  `call`: blank = auto (Google with a Maps key, else OSM), or `osm` / `google` / `brave`
     *  (explicit Brave requires a Brave Search key). */
    val poiSource: String = "",
    /** Maps Platform key — separate from the AI Studio key on purpose; enables Places/Routes detours. */
    val googleMapsApiKey: String = "",
    /** Settings → Assistant → Memory page state (MemoryStore v3). */
    val memory: MemoryUiState = MemoryUiState(),
    // Assistant v3 phone link, calendar, reminders, messages, calls and proactive settings (Section 4.13)
    /** `assistant_link_use_*`: capability gating toggles, on by default. */
    val linkUseCalendar: Boolean = AssistantSettings.DEFAULT_LINK_USE_CALENDAR,
    val linkUseMessages: Boolean = AssistantSettings.DEFAULT_LINK_USE_MESSAGES,
    val linkUseCalls: Boolean = AssistantSettings.DEFAULT_LINK_USE_CALLS,
    /** Visible phone calendar ids; empty means every phone calendar is visible. */
    val calendarVisibleIds: Set<String> = emptySet(),
    /** Per-calendar detail level; a missing calendar is [CalendarDetailLevel.FULL] unless G6 makes it BUSY. */
    val calendarDetailLevels: Map<String, CalendarDetailLevel> = emptyMap(),
    /** Opaque account keys that have at least one restricted calendar detail level (G6). */
    val calendarRestrictedAccounts: Set<String> = emptySet(),
    val calendarWriteId: String? = null,
    /** Effective reminder calendar: the stored choice, else [calendarWriteId]. */
    val calendarReminderId: String? = null,
    val calendarContextNext: Boolean = AssistantSettings.DEFAULT_CALENDAR_CONTEXT_NEXT,
    val calendarEventMinutes: Int = AssistantSettings.DEFAULT_CALENDAR_EVENT_MINUTES,
    val calendarEventAlertMin: Int = AssistantSettings.DEFAULT_CALENDAR_EVENT_ALERT_MIN,
    val calendarReminderMinutes: Int = AssistantSettings.DEFAULT_CALENDAR_REMINDER_MINUTES,
    val calendarLeaveBufferMin: Int = AssistantSettings.DEFAULT_CALENDAR_LEAVE_BUFFER_MIN,
    val remindersConfirm: Boolean = AssistantSettings.DEFAULT_REMINDERS_CONFIRM,
    val remindersArriveM: Int = AssistantSettings.DEFAULT_REMINDERS_ARRIVE_M,
    val remindersLeaveM: Int = AssistantSettings.DEFAULT_REMINDERS_LEAVE_M,
    val remindersAnnounceInCar: Boolean = AssistantSettings.DEFAULT_REMINDERS_ANNOUNCE_IN_CAR,
    val remindersSpeakWhenQuiet: Boolean = AssistantSettings.DEFAULT_REMINDERS_SPEAK_WHEN_QUIET,
    val messagesEnabled: Boolean = AssistantSettings.DEFAULT_MESSAGES_ENABLED,
    /** Package names captured by the phone; empty is stored explicitly. */
    val messagesApps: Set<String> = AssistantSettings.DEFAULT_MESSAGES_APPS,
    val messagesStripSec: Int = AssistantSettings.DEFAULT_MESSAGES_STRIP_SEC,
    val messagesSound: Boolean = AssistantSettings.DEFAULT_MESSAGES_SOUND,
    val messagesAutoRead: Boolean = AssistantSettings.DEFAULT_MESSAGES_AUTO_READ,
    val messagesOfflineVoice: Boolean = AssistantSettings.DEFAULT_MESSAGES_OFFLINE_VOICE,
    val messagesMaskCodes: Boolean = AssistantSettings.DEFAULT_MESSAGES_MASK_CODES,
    val messagesAiText: MessagesAiText = MessagesAiText.ON_REQUEST,
    val messagesReadChars: Int = AssistantSettings.DEFAULT_MESSAGES_READ_CHARS,
    val messagesOfferAloud: Boolean = AssistantSettings.DEFAULT_MESSAGES_OFFER_ALOUD,
    val messagesGroups: MessagesGroups = MessagesGroups.SHOW,
    val messagesKeepMin: Int = AssistantSettings.DEFAULT_MESSAGES_KEEP_MIN,
    val messagesBacklogMin: Int = AssistantSettings.DEFAULT_MESSAGES_BACKLOG_MIN,
    val messagesReadBack: Boolean = AssistantSettings.DEFAULT_MESSAGES_READ_BACK,
    val messagesSavedLinks: Boolean = AssistantSettings.DEFAULT_MESSAGES_SAVED_LINKS,
    val messagesLinkDays: Int = AssistantSettings.DEFAULT_MESSAGES_LINK_DAYS,
    val messagesSmsFallback: Boolean = AssistantSettings.DEFAULT_MESSAGES_SMS_FALLBACK,
    val messagesPlayMarksRead: Boolean = AssistantSettings.DEFAULT_MESSAGES_PLAY_MARKS_READ,
    val messagesTextDisplay: MessageTextDisplay = MessageTextDisplay.WHEN_READ,
    val callsMissedStrip: Boolean = AssistantSettings.DEFAULT_CALLS_MISSED_STRIP,
    val callsAnnounceIncoming: Boolean = AssistantSettings.DEFAULT_CALLS_ANNOUNCE_INCOMING,
    val callsVoiceAnswer: Boolean = AssistantSettings.DEFAULT_CALLS_VOICE_ANSWER,
    val callsAnnounceUnknown: Boolean = AssistantSettings.DEFAULT_CALLS_ANNOUNCE_UNKNOWN,
    val proactiveMaxPerDrive: Int = AssistantSettings.DEFAULT_PROACTIVE_MAX_PER_DRIVE,
    val proactiveGapMin: Int = AssistantSettings.DEFAULT_PROACTIVE_GAP_MIN,
    val proactiveChime: Boolean = AssistantSettings.DEFAULT_PROACTIVE_CHIME,
    val proactiveBriefing: ProactiveBriefing = ProactiveBriefing.OFF,
    val proactiveBriefingWhen: BriefingWhen = BriefingWhen.AT_START,
    val proactiveBriefingItems: Set<BriefingItem> = AssistantSettings.DEFAULT_BRIEFING_ITEMS,
    val proactiveLeave: Boolean = false,
    val proactiveLeaveLeadMin: Int = AssistantSettings.DEFAULT_PROACTIVE_LEAVE_LEAD_MIN,
    val proactiveLate: Boolean = false,
    val proactiveLateMin: Int = AssistantSettings.DEFAULT_PROACTIVE_LATE_MIN,
    val proactiveBreak: Boolean = false,
    val proactiveBreakHours: Float = AssistantSettings.DEFAULT_PROACTIVE_BREAK_HOURS,
    val proactiveClosing: Boolean = false,
    val proactiveWeather: Boolean = false,
    val proactiveArrivalSummary: Boolean = false,
    // Multi-provider LLM connections (OpenRouter / Google / custom)
    val googleApiKey: String = "",
    val googleModel: String = "",
    val openCodeGoApiKey: String = "",
    val openCodeGoModel: String = "",
    val openCodeGoModels: List<OpenCodeGoModel> = emptyList(),
    val openCodeGoModelsLoading: Boolean = false,
    val showOpenCodeGoModelPicker: Boolean = false,
    val customName: String = "",
    val customBaseUrl: String = "",
    val customApiKey: String = "",
    val customModel: String = "",
    /** Raw JSON merged into every request to the custom connection (#167); blank = nothing extra. */
    val customExtraJson: String = "",
    val primaryConn: String = "openrouter",
    val fallbackConn: String = "",
    val connTestRunning: String? = null,
    val connTestResults: Map<String, String> = emptyMap(),
    val connChecks: Map<String, CheckStatus> = emptyMap(),
    // Wave O T11: custom connection model list
    val customModelList: List<String> = emptyList(),
    val customModelsError: String? = null,
    val showCustomModelPicker: Boolean = false,
    val customModelsLoading: Boolean = false,
    /** True once [SettingsViewModel.loadSettings] has applied the initial snapshot from storage. */
    val loaded: Boolean = false,

) {
    val openRouterConfigured: Boolean get() = openRouterApiKey.isNotBlank() && openRouterModel.isNotBlank()
    val googleConfigured: Boolean get() = googleApiKey.isNotBlank()
    val openCodeGoConfigured: Boolean get() = openCodeGoApiKey.isNotBlank()
    val customConfigured: Boolean get() =
        customBaseUrl.isNotBlank() && customApiKey.isNotBlank() && customModel.isNotBlank()
    val agentConnConfigured: Boolean get() = when (primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }) {
        LlmConnectionResolver.ID_GOOGLE -> googleConfigured
        LlmConnectionResolver.ID_OPENCODE_GO -> openCodeGoConfigured
        LlmConnectionResolver.ID_CUSTOM -> customConfigured
        else -> openRouterConfigured
    }
    /** Online-only voice languages depend on cloud recognition and the agent, so the agent stays on. */
    val agentLocked: Boolean get() = !VoiceLanguage.fromCode(voiceLanguage).offline
    /** The saved log can go to the user's own bot: a finished recording, none running, a bot bound, not already sent (#324, #417). */
    val canSendLogToTelegram: Boolean get() = lastLogPath != null && !isRecordingLogs && tgBackupBinding != null && !lastLogSent
    /** No bot bound: the saved log goes through the system share sheet instead (#380). */
    val canShareLog: Boolean get() = lastLogPath != null && !isRecordingLogs &&
        com.bydmate.app.diagnostics.logSendRoute(botConfigured = tgBackupBinding != null) ==
        com.bydmate.app.diagnostics.LogSendRoute.SHARE_SHEET
}

@HiltViewModel
class SettingsViewModel @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    @ApplicationContext private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val updateChecker: UpdateChecker,
    private val historyImporter: HistoryImporter,
    private val insightsManager: InsightsManager,
    private val localePreferences: LocalePreferences,
    private val backupManager: BackupManager,
    private val voiceModelDownloads: VoiceModelDownloads,
    private val continuousAsr: ContinuousAsr,
    private val ttsEngine: TtsEngine,
    private val voiceSamples: VoiceSamples,
    private val seatChannelStore: SeatChannelStore,
    private val helperClient: com.bydmate.app.data.vehicle.HelperClient,
    private val helperBootstrap: com.bydmate.app.data.vehicle.HelperBootstrap,
    private val assistantEngine: AssistantEngine,
    private val llmConnectionResolver: LlmConnectionResolver,
    private val openRouterClient: OpenRouterClient,
    private val energyDataDeadDetector: com.bydmate.app.data.local.EnergyDataDeadDetector,
    private val logRecorder: LogRecorder,
    private val dumpWriter: DiagnosticDumpWriter,
    private val splitPreferences: com.bydmate.app.split.SplitPreferences,
    private val memoryStore: MemoryStore,
    private val memoryService: MemoryService,
    private val savedPlacesService: SavedPlacesService,
    private val assistantSettings: AssistantSettings,
    private val ruleDao: com.bydmate.app.data.local.dao.RuleDao,
    private val tariffPeriodDao: TariffPeriodDao,
    private val costCalculator: CostCalculator,
    private val adbVerdictMonitor: com.bydmate.app.data.autoservice.AdbVerdictMonitor,
    private val telegramBackupSink: TelegramBackupSink,
    private val autoBackupScheduler: AutoBackupScheduler,
    private val appStrings: AppStrings,
    private val logTelegramSender: com.bydmate.app.diagnostics.LogTelegramSender,
    private val vehicleKindMonitor: com.bydmate.app.data.nativestack.VehicleKindMonitor,
    private val llmConnectionCheck: LlmConnectionCheck,
    private val openCodeGoModels: OpenCodeGoModels,
    private val contacts: ContactsPort? = null,
) : ViewModel(), AssistantSettingsPort {

    /** Capture-settings push hook; resolved lazily because direct-construction tests do not build the Hilt graph. */
    private val linkFirstExchange: LinkFirstExchange? by lazy {
        runCatching {
            EntryPointAccessors.fromApplication(appContext, AssistantV3LinkPushEntryPoint::class.java)
                .linkFirstExchange()
        }.getOrNull()
    }

    /** ADB control-channel verdict for the line under the ADB-restore toggle. */
    val adbVerdict: StateFlow<com.bydmate.app.data.autoservice.AdbVerdict?> = adbVerdictMonitor.verdict
    val adbChecking: StateFlow<Boolean> = adbVerdictMonitor.checking

    /** Car type: the price-per-litre field shows only on a confirmed hybrid. */
    val vehicleKind: StateFlow<com.bydmate.app.data.nativestack.VehicleKind> = vehicleKindMonitor.kind

    fun recheckAdb() = adbVerdictMonitor.recheck("settings")

    fun enableAdbRestore() = adbVerdictMonitor.enableRestoreAndRecheck()

    fun isTimezoneLockOn(): Boolean = com.bydmate.app.data.settings.TimezoneLockPrefs(appContext).enabled

    /** Time zone lock (#379) switched in Settings; true when the helper confirmed the write. */
    suspend fun setTimezoneLock(on: Boolean): Boolean = withContext(Dispatchers.IO) {
        val helperUp = helperBootstrap.ensureRunning()
        Log.i(TAG, "timezone lock: switch on=$on helper=$helperUp")
        if (!helperUp) return@withContext false
        val lock = com.bydmate.app.data.settings.TimezoneLock.create(appContext, helperClient)
        if (on) lock.enable() else lock.disable()
    }

    private val _appLanguage = MutableStateFlow(localePreferences.getLanguage() ?: "ru")
    val appLanguage: StateFlow<String> = _appLanguage.asStateFlow()

    private val _fontScale = MutableStateFlow(localePreferences.getFontScale())
    val fontScale: StateFlow<Float> = _fontScale.asStateFlow()

    /** MainActivity listens to the same prefs file and re-provides the density on change. */
    fun setFontScale(scale: Float) {
        localePreferences.setFontScale(scale)
        _fontScale.value = scale
    }

    fun setAppLanguage(lang: String) {
        applyAppLanguage(appContext, localePreferences, lang)
        _appLanguage.value = lang
        // Auto-select CNY when switching to Chinese
        if (lang == "zh") {
            saveCurrency("CNY")
        }
    }

    /** Forget the remembered seat write-channel; next seat command re-probes primary→fallback. */
    fun resetSeatChannel() = seatChannelStore.setWinner(SeatChannel.UNKNOWN)

    /** Forget the dead-energydata verdict; the next drives re-detect the trip source (#63).
     *  The import watermark goes too, so the next sync re-reads energydata from the start (#348). */
    fun resetTripSourceDetection() {
        energyDataDeadDetector.reset()
        viewModelScope.launch { historyImporter.resetImportWatermark() }
    }

    private val _uiState = MutableStateFlow(SettingsUiState(
        appVersion = getVersion(),
        autoCheckUpdates = UpdateChecker.isAutoCheckEnabled(appContext)
    ))
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()
    override val settings: StateFlow<SettingsUiState> = uiState

    // Tracks the in-flight update download so "Close" can cancel it (issue #23).
    private var downloadJob: Job? = null

    private fun getVersion(): String = try {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    init {
        loadSettings()
        observeVoiceModelDownloads()
        observeTtsKeys()
        observeAutoBackup()
        loadTariffPeriods()
        observeLogRecorder()
        observeLogSender()
        refreshFidRecorder()
    }

    /**
     * Keeps the key-set state in step with the stored settings, so a key written outside this
     * ViewModel (QR/phone [com.bydmate.app.keypage.KeyIntake], another screen) enables the
     * matching tiles without re-creating it. Raw MiniMax/ElevenLabs values never enter the state.
     */
    private fun observeTtsKeys() {
        val keys = listOf(
            SettingsRepository.KEY_OPENROUTER_API_KEY,
            SettingsRepository.KEY_GOOGLE_API_KEY,
            SettingsRepository.KEY_MINIMAX_TTS_KEY,
            SettingsRepository.KEY_ELEVENLABS_API_KEY,
        )
        viewModelScope.launch {
            combine(keys.map { settingsRepository.observeString(it) }) { values -> values.toList() }
                .collect { values ->
                    _uiState.update {
                        it.copy(
                            openRouterApiKey = values[0].orEmpty(),
                            googleApiKey = values[1].orEmpty(),
                            minimaxKeySet = !values[2].isNullOrBlank(),
                            elevenLabsKeySet = !values[3].isNullOrBlank(),
                        )
                    }
                }
        }
    }

    /** Mirrors the app-wide model download state so progress survives closing Settings. */
    private fun observeVoiceModelDownloads() {
        viewModelScope.launch {
            voiceModelDownloads.state.collect { downloads ->
                _uiState.update {
                    it.copy(
                        ttsReadyVoices = downloads.ttsReady,
                        ttsDownloadProgress = downloads.ttsProgress,
                        ttsDownloadFailed = downloads.ttsFailed,
                        vadReady = downloads.vadReady,
                        vadDownloadProgress = downloads.vadProgress,
                        vadDownloadFailed = downloads.vadFailure != null,
                        asrReady = downloads.asrReady,
                        asrDownloadProgress = downloads.asrProgress,
                        asrDownloadPhase = downloads.asrPhase,
                        asrDownloadFailed = downloads.asrFailure.keys,
                        asrSpaceShortfall = downloads.asrFailure.mapNotNull { (id, err) ->
                            SpaceShortfall.from(err)?.let { s -> id to s }
                        }.toMap(),
                        sttLockedSpecIds = lockedSttSpecIds(downloads.asrReady),
                    )
                }
            }
        }
    }

    /**
     * Mirrors the daemon's recorder state into the switch. The recording lives in the daemon, not
     * in this ViewModel, so a screen reopened mid-run finds the switch on.
     */
    fun refreshFidRecorder() {
        if (!_uiState.value.fidRecorderVisible) return
        viewModelScope.launch {
            val status = helperClient.recStatus()
            _uiState.update {
                it.copy(
                    fidRecorderRunning = status?.running == true,
                    fidRecorderFile = status?.filePath?.takeIf { path -> path.isNotEmpty() }?.let { path ->
                        appStrings.get(
                            R.string.settings_fid_recorder_file_status,
                            path,
                            status.fileBytes / 1024,
                            status.totalEvents,
                        )
                    },
                )
            }
        }
    }

    /** Switch handler: on = record every device, off = stop. The state is re-read from the daemon. */
    fun setFidRecorder(on: Boolean) {
        viewModelScope.launch {
            // Optimistic flip so the switch does not sit still while ~45 devices are registered.
            _uiState.update { it.copy(fidRecorderRunning = on, fidRecorderError = null) }
            if (on) {
                val started = helperClient.recStart(IntArray(0))
                val error = when {
                    started == null -> appStrings.get(R.string.settings_fid_recorder_error_no_response)
                    started.error != FID_REC_NO_ERROR -> started.error
                    started.registered == 0 -> appStrings.get(R.string.settings_fid_recorder_error_no_sensors)
                    else -> null
                }
                _uiState.update { it.copy(fidRecorderError = error) }
            } else {
                helperClient.recStop()
            }
            refreshFidRecorder()
        }
    }

    /**
     * Resolved capture state for [loadSettings]: the stored opt-in AND the in-memory holder
     * being active. A true pref with an inactive holder (process restart or auto-off) is
     * healed back to false so the pref never lies.
     */
    private fun loadCaptureNavigatorText(): Boolean {
        val preferred = assistantSettings.captureNavigatorText()
        val active = preferred && NavigatorTextCapture.isActive()
        if (preferred && !active) assistantSettings.setCaptureNavigatorText(false)
        return active
    }

    private var loadSettingsJob: Job? = null

    /** Load all settings from the repository on init. */
    private fun loadSettings() {
        loadSettingsJob = viewModelScope.launch {
            try {
                // One-shot migrations of the legacy idle window and close-after-command flag, before reading.
                assistantSettings.migrateIfNeeded()
                val capacity = settingsRepository.getString(
                SettingsRepository.KEY_BATTERY_CAPACITY,
                SettingsRepository.DEFAULT_BATTERY_CAPACITY
            )
            val homeTariff = settingsRepository.getString(
                SettingsRepository.KEY_HOME_TARIFF,
                SettingsRepository.DEFAULT_HOME_TARIFF
            )
            val dcTariff = settingsRepository.getString(
                SettingsRepository.KEY_DC_TARIFF,
                SettingsRepository.DEFAULT_DC_TARIFF
            )
            val units = settingsRepository.getString(
                SettingsRepository.KEY_UNITS,
                SettingsRepository.DEFAULT_UNITS
            )
            val pressureUnit = settingsRepository.getString(
                SettingsRepository.KEY_PRESSURE_UNIT,
                SettingsRepository.DEFAULT_PRESSURE_UNIT
            )
            val currency = settingsRepository.getCurrency()
            val chargeConnector = settingsRepository.getChargeConnector()
            val consumptionGood = settingsRepository.getString(
                SettingsRepository.KEY_CONSUMPTION_GOOD,
                SettingsRepository.DEFAULT_CONSUMPTION_GOOD
            )
            val consumptionBad = settingsRepository.getString(
                SettingsRepository.KEY_CONSUMPTION_BAD,
                SettingsRepository.DEFAULT_CONSUMPTION_BAD
            )
            val rangeCalcMethod = settingsRepository.getRangeCalcMethod()
            val manualRangeTable = settingsRepository.getManualRangeTable()

            // Read boot log from SharedPreferences
            val bootInfo = readBootInfo()

            // Smart Home settings
            val aliceEndpoint = settingsRepository.getString(SettingsRepository.KEY_ALICE_ENDPOINT, "")
            val aliceApiKey = settingsRepository.getString(SettingsRepository.KEY_ALICE_API_KEY, "")
            val aliceEnabled = settingsRepository.getString(SettingsRepository.KEY_ALICE_ENABLED, "false") == "true"

            val abrpEnabled = settingsRepository.getString(SettingsRepository.KEY_ABRP_ENABLED, "false") == "true"
            val abrpUserToken = settingsRepository.getString(SettingsRepository.KEY_ABRP_USER_TOKEN, "")
            val abrpSendLocation = settingsRepository.getString(SettingsRepository.KEY_ABRP_SEND_LOCATION, "false") == "true"

            val webhookEnabled = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_ENABLED, "false") == "true"
            val webhookUrl = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_URL, "")
            val webhookSecret = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_SECRET, "")
            val webhookSendLocation = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "false") == "true"
            val mapTileSource = settingsRepository.getMapTileSource()
            // Never chosen here (a reinstall after an uninstall with the toggle on): show what the
            // system has, so switching the toggle off brings the assistant back. The service's
            // reconcile still leaves the packages alone until the driver chooses.
            val disableNativeAssistantPref =
                settingsRepository.getString(SettingsRepository.KEY_DISABLE_NATIVE_ASSISTANT, "")
            val disableNativeAssistant =
                if (disableNativeAssistantPref.isEmpty()) NativeAssistant.disabledInSystem(appContext.packageManager)
                else disableNativeAssistantPref == "true"

            // Voice settings
            val voiceEnabled = settingsRepository.isVoiceEnabled()
            val voiceKeycode = settingsRepository.getVoiceKeycode().let {
                if (it == 0) DEFAULT_VOICE_KEYCODE else it
            }

            val ttsEnabled = settingsRepository.isTtsEnabled()
            // Resolve through the catalog so a legacy id (retired "denis"/"dmitri") shows its
            // migrated voice selected in the UI, same as playback already resolves it.
            val ttsVoice = TtsVoiceCatalog.byId(
                appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                    .getString("tts_voice", TtsModelManager.DEFAULT_VOICE_ID) ?: TtsModelManager.DEFAULT_VOICE_ID,
            ).id
            // Re-read on-disk readiness: a model can be removed outside the holder (e.g. AsrGuardRecovery).
            voiceModelDownloads.refresh()
            val ttsRate = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getFloat("tts_rate", 1.0f)
            val ttsLiveliness = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getInt("tts_liveliness", 33)
            val voicePrefsForTts = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            val assistantVolume = VoiceAudioPrefs.volumePercent(voicePrefsForTts)
            val assistantOutputRoute = VoiceAudioPrefs.outputRoute(voicePrefsForTts)
            val mediaOnListen = VoiceAudioPrefs.mediaOnListen(voicePrefsForTts)
            val mediaOnSpeak = VoiceAudioPrefs.mediaOnSpeak(voicePrefsForTts)
            val rawTtsSource = voicePrefsForTts.getString("tts_source", TtsRouter.OFFLINE) ?: TtsRouter.OFFLINE
            // Wave O T3: "openai" backend was removed (model not available on OpenRouter) --
            // rewrite persisted "openai" to "offline" so no backend lookup ever silently fails.
            val ttsSource = if (rawTtsSource == "openai") {
                Log.i("SettingsViewModel", "tts_source was 'openai' (backend removed) -- migrating to offline")
                voicePrefsForTts.edit().putString("tts_source", TtsRouter.OFFLINE).apply()
                TtsRouter.OFFLINE
            } else visibleTtsSource(rawTtsSource)
            val onlineVoiceSelection = buildMap {
                for (source in OnlineVoiceCatalog.SELECTABLE_SOURCES) {
                    for (gender in TtsGender.entries) {
                        val key = OnlineVoiceCatalog.prefKey(source, gender)
                        val stored = voicePrefsForTts.getString(key, null)
                        put(key, OnlineVoiceCatalog.resolve(source, gender, stored).id)
                    }
                }
            }
            val minimaxProvider = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, "official")
            // Selected online model per provider, resolved through the catalog so a
            // retired id shows the default selected, same as playback resolves it.
            val onlineTtsModels = OnlineProviderCatalog.ALL.associate { provider ->
                provider.id to OnlineProviderCatalog.resolveModel(
                    provider.id,
                    voicePrefsForTts.getString(OnlineProviderCatalog.modelPref(provider.id), null),
                )
            }

            val agentEnabled = settingsRepository.isAgentEnabled()
            val agentName = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString("agent_name", "") ?: ""
            val agentPersona = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString("agent_persona", null) ?: AgentPersona.NAVIGATOR.id
            val seasonalPersonasUnlocked = com.bydmate.app.voice.SeasonalPersonaUnlock.isUnlocked(appContext)
            val agentGender = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString("agent_gender", "m") ?: "m"
            val voiceLanguage = VoiceLanguage.fromCode(
                voicePrefsForTts.getString(VoiceLanguage.PREF_KEY, null),
            ).code
            val routeNavigator = com.bydmate.app.data.automation.RouteNavigatorUris.normalize(
                appContext.getSharedPreferences(
                    com.bydmate.app.data.automation.RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE
                ).getString(com.bydmate.app.data.automation.RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null))
            val googleMultistopMode = assistantSettings.googleMultistopMode()
            val assistantReasoningEffort = assistantSettings.reasoningEffortSetting()
            val assistantIdleMinutes = assistantSettings.idleMinutes()
            val assistantFollowUpSec = assistantSettings.followUpSeconds()
            val assistantSilenceThresholdMs = assistantSettings.silenceThresholdMs()
            val assistantLiveTranscription = assistantSettings.liveTranscriptionEnabled()
            val sttLanguage = VoiceLanguage.fromCode(voiceLanguage)
            val sttOfflineChoice = assistantSettings.sttOfflineChoice(sttLanguage)
            val sttSource = assistantSettings.sttSource()
            val sttOnlineModels = SttProviderCatalog.ALL.associate { it.id to assistantSettings.sttModel(it.id) }
            val sttLocalFallback = assistantSettings.sttLocalFallbackEnabled()
            val sttLockedSpecIds = lockedSttSpecIds(voiceModelDownloads.state.value.asrReady)
            val assistantWaitCue = assistantSettings.waitCueEnabled()
            val assistantQuestionLongWait = assistantSettings.questionLongWait()
            val assistantSpeakerSeats = assistantSettings.speakerSeatsEnabled()
            val captureNavigatorText = loadCaptureNavigatorText()
            val assistantReplyStyle = assistantSettings.replyStyle()
            val assistantEarlierToday = assistantSettings.earlierTodayEnabled()
            val assistantCards = assistantSettings.cardsEnabled()
            val assistantCardSeconds = assistantSettings.cardSeconds()
            val assistantCardTextSize = assistantSettings.cardTextSize()
            val assistantCardPosition = assistantSettings.cardPosition()
            val assistantConfirmAllCalls = assistantSettings.confirmAllCalls()
            val assistantAnnounceCalls = assistantSettings.announceCalls()

            val connections = readConnectionSettings()
            settingsRepository.migrateLegacyPlaceDetailsToggle()
            val poiSource = normalizePoiSource(
                settingsRepository.getString(SettingsRepository.KEY_POI_SOURCE, ""),
            )
            val googleMapsApiKey = settingsRepository.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "")

            _uiState.update {
                it.copy(
                    batteryCapacity = capacity,
                    homeTariff = homeTariff,
                    dcTariff = dcTariff,
                    units = units,
                    pressureUnit = pressureUnit,
                    currency = currency.code,
                    currencySymbol = currency.symbol,
                    chargeConnector = chargeConnector,
                    consumptionGood = consumptionGood,
                    consumptionBad = consumptionBad,
                    rangeCalcMethod = rangeCalcMethod,
                    manualRangeTable = manualRangeTable,
                    lastBootInfo = bootInfo,
                    aliceEndpoint = aliceEndpoint,
                    aliceApiKey = aliceApiKey,
                    aliceEnabled = aliceEnabled,
                    abrpTelemetryEnabled = abrpEnabled,
                    abrpUserToken = abrpUserToken,
                    abrpSendLocation = abrpSendLocation,
                    webhookEnabled = webhookEnabled,
                    webhookUrl = webhookUrl,
                    webhookSecret = webhookSecret,
                    webhookSendLocation = webhookSendLocation,
                    mapTileSource = mapTileSource,
                    disableNativeAssistant = disableNativeAssistant,
                    voiceEnabled = voiceEnabled,
                    voiceKeycode = voiceKeycode,
                    ttsEnabled = ttsEnabled,
                    ttsVoice = ttsVoice,
                    ttsRate = ttsRate,
                    ttsLiveliness = ttsLiveliness,
                    assistantVolume = assistantVolume,
                    assistantOutputRoute = assistantOutputRoute,
                    mediaOnListen = mediaOnListen,
                    mediaOnSpeak = mediaOnSpeak,
                    ttsSource = ttsSource,
                    onlineVoiceSelection = onlineVoiceSelection,
                    minimaxProvider = minimaxProvider,
                    onlineTtsModels = onlineTtsModels,
                    agentEnabled = agentEnabled,
                    agentName = agentName,
                    agentPersona = agentPersona,
                    seasonalPersonasUnlocked = seasonalPersonasUnlocked,
                    agentGender = agentGender,
                    voiceLanguage = voiceLanguage,
                    routeNavigator = routeNavigator,
                    googleMultistopMode = googleMultistopMode,
                    assistantReasoningEffort = assistantReasoningEffort,
                    assistantIdleMinutes = assistantIdleMinutes,
                    assistantFollowUpSec = assistantFollowUpSec,
                    assistantSilenceThresholdMs = assistantSilenceThresholdMs,
                    assistantLiveTranscription = assistantLiveTranscription,
                    sttOfflineChoice = sttOfflineChoice,
                    sttSource = sttSource,
                    sttOnlineModels = sttOnlineModels,
                    sttLocalFallback = sttLocalFallback,
                    sttLockedSpecIds = sttLockedSpecIds,
                    assistantWaitCue = assistantWaitCue,
                    assistantQuestionLongWait = assistantQuestionLongWait,
                    assistantSpeakerSeats = assistantSpeakerSeats,
                    captureNavigatorText = captureNavigatorText,
                    assistantReplyStyle = assistantReplyStyle,
                    assistantEarlierToday = assistantEarlierToday,
                    assistantCards = assistantCards,
                    assistantCardSeconds = assistantCardSeconds,
                    assistantCardTextSize = assistantCardTextSize,
                    assistantCardPosition = assistantCardPosition,
                    assistantConfirmAllCalls = assistantConfirmAllCalls,
                    assistantAnnounceCalls = assistantAnnounceCalls,
                    poiSource = poiSource,
                    googleMapsApiKey = googleMapsApiKey,
                    memory = storedMemoryState(MemoryUiState()),
                    loaded = true,
                ).withConnections(connections)
            }
            refreshAssistantV3Settings()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SettingsViewModel", "loadSettings failed: ${e.message}")
            }
        }
    }

    /**
     * Re-reads the v3 phone-link, calendar, reminders, messages, calls and proactive settings from
     * [AssistantSettings], so unpairing or pairing shows its effect on the settings pages at once.
     */
    fun refreshAssistantV3Settings() {
        refreshAssistantV3CalendarSettings()
        refreshAssistantV3MessagesSettings()
        refreshAssistantV3CallsSettings()
        refreshAssistantV3ProactiveSettings()
    }

    private fun refreshAssistantV3CalendarSettings() {
        _uiState.update {
            it.copy(
                linkUseCalendar = assistantSettings.linkUseCalendar(),
                linkUseMessages = assistantSettings.linkUseMessages(),
                linkUseCalls = assistantSettings.linkUseCalls(),
                calendarVisibleIds = assistantSettings.calendarVisibleIds(),
                calendarDetailLevels = assistantSettings.calendarDetailLevels(),
                calendarRestrictedAccounts = assistantSettings.calendarRestrictedAccounts(),
                calendarWriteId = assistantSettings.calendarWriteId(),
                calendarReminderId = assistantSettings.calendarReminderId(),
                calendarContextNext = assistantSettings.calendarContextNext(),
                calendarEventMinutes = assistantSettings.calendarEventMinutes(),
                calendarEventAlertMin = assistantSettings.calendarEventAlertMin(),
                calendarReminderMinutes = assistantSettings.calendarReminderMinutes(),
                calendarLeaveBufferMin = assistantSettings.calendarLeaveBufferMin(),
                remindersConfirm = assistantSettings.remindersConfirm(),
                remindersArriveM = assistantSettings.remindersArriveM(),
                remindersLeaveM = assistantSettings.remindersLeaveM(),
                remindersAnnounceInCar = assistantSettings.remindersAnnounceInCar(),
                remindersSpeakWhenQuiet = assistantSettings.remindersSpeakWhenQuiet(),
            )
        }
    }

    private fun refreshAssistantV3MessagesSettings() {
        _uiState.update {
            it.copy(
                messagesEnabled = assistantSettings.messagesEnabled(),
                messagesApps = assistantSettings.messagesApps(),
                messagesStripSec = assistantSettings.messagesStripSec(),
                messagesSound = assistantSettings.messagesSound(),
                messagesAutoRead = assistantSettings.messagesAutoRead(),
                messagesOfflineVoice = assistantSettings.messagesOfflineVoice(),
                messagesMaskCodes = assistantSettings.messagesMaskCodes(),
                messagesAiText = assistantSettings.messagesAiText(),
                messagesReadChars = assistantSettings.messagesReadChars(),
                messagesOfferAloud = assistantSettings.messagesOfferAloud(),
                messagesGroups = assistantSettings.messagesGroups(),
                messagesKeepMin = assistantSettings.messagesKeepMin(),
                messagesBacklogMin = assistantSettings.messagesBacklogMin(),
                messagesReadBack = assistantSettings.messagesReadBack(),
                messagesSavedLinks = assistantSettings.messagesSavedLinks(),
                messagesLinkDays = assistantSettings.messagesLinkDays(),
                messagesSmsFallback = assistantSettings.messagesSmsFallback(),
                messagesPlayMarksRead = assistantSettings.messagesPlayMarksRead(),
                messagesTextDisplay = assistantSettings.messagesTextDisplay(),
            )
        }
    }

    private fun refreshAssistantV3CallsSettings() {
        _uiState.update {
            it.copy(
                callsMissedStrip = assistantSettings.callsMissedStrip(),
                callsAnnounceIncoming = assistantSettings.callsAnnounceIncoming(),
                callsVoiceAnswer = assistantSettings.callsVoiceAnswer(),
                callsAnnounceUnknown = assistantSettings.callsAnnounceUnknown(),
            )
        }
    }

    private fun refreshAssistantV3ProactiveSettings() {
        _uiState.update {
            it.copy(
                proactiveMaxPerDrive = assistantSettings.proactiveMaxPerDrive(),
                proactiveGapMin = assistantSettings.proactiveGapMin(),
                proactiveChime = assistantSettings.proactiveChime(),
                proactiveBriefing = assistantSettings.proactiveBriefing(),
                proactiveBriefingWhen = assistantSettings.proactiveBriefingWhen(),
                proactiveBriefingItems = assistantSettings.proactiveBriefingItems(),
                proactiveLeave = assistantSettings.proactiveLeave(),
                proactiveLeaveLeadMin = assistantSettings.proactiveLeaveLeadMin(),
                proactiveLate = assistantSettings.proactiveLate(),
                proactiveLateMin = assistantSettings.proactiveLateMin(),
                proactiveBreak = assistantSettings.proactiveBreak(),
                proactiveBreakHours = assistantSettings.proactiveBreakHours(),
                proactiveClosing = assistantSettings.proactiveClosing(),
                proactiveWeather = assistantSettings.proactiveWeather(),
                proactiveArrivalSummary = assistantSettings.proactiveArrivalSummary(),
            )
        }
    }

    private data class ConnectionSettingsSnapshot(
        val openRouterApiKey: String,
        val openRouterModel: String,
        val openRouterModelName: String,
        val exaApiKey: String,
        val braveApiKey: String,
        val minimaxKeySet: Boolean,
        val elevenLabsKeySet: Boolean,
        val googleApiKey: String,
        val googleModel: String,
        val openCodeGoApiKey: String,
        val openCodeGoModel: String,
        val customName: String,
        val customBaseUrl: String,
        val customApiKey: String,
        val customModel: String,
        val customExtraJson: String,
        val primaryConn: String,
        val fallbackConn: String,
        val connChecks: Map<String, CheckStatus>,
    )

    private suspend fun readConnectionChecks(): Map<String, CheckStatus> = mapOf(
        LlmConnectionResolver.ID_OPENROUTER to llmConnectionCheck.status(LlmConnectionResolver.ID_OPENROUTER),
        LlmConnectionResolver.ID_GOOGLE to llmConnectionCheck.status(LlmConnectionResolver.ID_GOOGLE),
        LlmConnectionResolver.ID_OPENCODE_GO to llmConnectionCheck.status(LlmConnectionResolver.ID_OPENCODE_GO),
        LlmConnectionResolver.ID_CUSTOM to llmConnectionCheck.status(LlmConnectionResolver.ID_CUSTOM),
    )

    private suspend fun readConnectionSettings(): ConnectionSettingsSnapshot {
        val openRouterApiKey = settingsRepository.getString(SettingsRepository.KEY_OPENROUTER_API_KEY, "")
        val openRouterModel = settingsRepository.getString(SettingsRepository.KEY_OPENROUTER_MODEL, "")
        val exaApiKey = settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "")
        val braveApiKey = settingsRepository.getString(SettingsRepository.KEY_BRAVE_API_KEY, "")
        val minimaxKeySet = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "").isNotBlank()
        val elevenLabsKeySet = settingsRepository.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "").isNotBlank()
        val googleApiKey = settingsRepository.getString(SettingsRepository.KEY_GOOGLE_API_KEY, "")
        val googleModel = settingsRepository.getString(SettingsRepository.KEY_GOOGLE_MODEL, "")
        val openCodeGoApiKey = settingsRepository.getString(SettingsRepository.KEY_OPENCODE_GO_API_KEY, "")
        val openCodeGoModel = settingsRepository.getString(SettingsRepository.KEY_OPENCODE_GO_MODEL, "")
        val customName = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_NAME, "")
        val customBaseUrl = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, "")
        val customApiKey = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_API_KEY, "")
        val customModel = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_MODEL, "")
        val customExtraJson = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, "")
        val primaryConn = settingsRepository.getString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, "openrouter")
        val fallbackConn = settingsRepository.getString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, "")
        val connChecks = readConnectionChecks()
        return ConnectionSettingsSnapshot(
            openRouterApiKey = openRouterApiKey,
            openRouterModel = openRouterModel,
            openRouterModelName = openRouterModel.substringAfterLast("/").substringBefore(":"),
            exaApiKey = exaApiKey,
            braveApiKey = braveApiKey,
            minimaxKeySet = minimaxKeySet,
            elevenLabsKeySet = elevenLabsKeySet,
            googleApiKey = googleApiKey,
            googleModel = googleModel,
            openCodeGoApiKey = openCodeGoApiKey,
            openCodeGoModel = openCodeGoModel,
            customName = customName,
            customBaseUrl = customBaseUrl,
            customApiKey = customApiKey,
            customModel = customModel,
            customExtraJson = customExtraJson,
            primaryConn = primaryConn,
            fallbackConn = fallbackConn,
            connChecks = connChecks,
        )
    }

    private fun SettingsUiState.withConnections(c: ConnectionSettingsSnapshot): SettingsUiState = copy(
        openRouterApiKey = c.openRouterApiKey,
        openRouterModel = c.openRouterModel,
        openRouterModelName = c.openRouterModelName,
        exaApiKey = c.exaApiKey,
        braveApiKey = c.braveApiKey,
        minimaxKeySet = c.minimaxKeySet,
        elevenLabsKeySet = c.elevenLabsKeySet,
        googleApiKey = c.googleApiKey,
        googleModel = c.googleModel,
        openCodeGoApiKey = c.openCodeGoApiKey,
        openCodeGoModel = c.openCodeGoModel,
        customName = c.customName,
        customBaseUrl = c.customBaseUrl,
        customApiKey = c.customApiKey,
        customModel = c.customModel,
        customExtraJson = c.customExtraJson,
        primaryConn = c.primaryConn,
        fallbackConn = c.fallbackConn,
        connChecks = c.connChecks,
    )

    /** Re-reads connection keys and models written outside this ViewModel (e.g. by [com.bydmate.app.keypage.KeyIntake]). */
    override fun reloadConnections() {
        viewModelScope.launch {
            val connections = readConnectionSettings()
            _uiState.update { it.withConnections(connections).copy(connTestResults = emptyMap()) }
        }
    }

    /** Re-reads Telegram/ABRP/Webhook values written outside this ViewModel (e.g. via QR [com.bydmate.app.keypage.KeyIntake]). */
    fun reloadIntegrationTokens() {
        viewModelScope.launch {
            val tgConfig = settingsRepository.getTgBackupConfig()
            val tgBinding = if (tgConfig.configured) TgBackupBinding(tgConfig.botName, tgConfig.chatName) else null
            val abrpToken = settingsRepository.getString(SettingsRepository.KEY_ABRP_USER_TOKEN, "")
            val webhookUrl = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_URL, "")
            _uiState.update {
                it.copy(
                    tgBackupToken = tgConfig.token,
                    tgBackupBinding = tgBinding,
                    abrpUserToken = abrpToken,
                    webhookUrl = webhookUrl,
                )
            }
        }
    }

    /** Re-reads stored connections and promotes [id] to primary in one ordered operation. */
    fun reloadConnectionsAndSelectPrimary(id: String) {
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, id)
            val connections = readConnectionSettings()
            _uiState.update { it.withConnections(connections).copy(connTestResults = emptyMap()) }
        }
    }

    /**
     * Toggle the native BYD voice assistant. Persists the choice and applies it immediately
     * through the helper daemon: true -> pm disable-user, false -> pm enable. Reversible.
     */
    fun setDisableNativeAssistant(disabled: Boolean) {
        _uiState.update { it.copy(disableNativeAssistant = disabled) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_DISABLE_NATIVE_ASSISTANT, disabled.toString())
            NativeAssistant.setDisabled(helperClient, appContext.packageManager, disabled)
        }
    }

    /**
     * The settings toggle. Switching on first shows a warning: the disable outlives BYDMate, so
     * the driver learns before it how to bring the assistant back. Switching off applies at once.
     */
    fun toggleDisableNativeAssistant(checked: Boolean) {
        if (checked) _uiState.update { it.copy(showDisableNativeAssistantDialog = true) }
        else setDisableNativeAssistant(false)
    }

    fun confirmDisableNativeAssistant() {
        _uiState.update { it.copy(showDisableNativeAssistantDialog = false) }
        setDisableNativeAssistant(true)
    }

    fun dismissDisableNativeAssistantDialog() {
        _uiState.update { it.copy(showDisableNativeAssistantDialog = false) }
    }

    /** Save battery capacity setting. */
    fun saveBatteryCapacity(value: String) {
        _uiState.update { it.copy(batteryCapacity = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_BATTERY_CAPACITY, value)
        }
    }

    /** Switch between the learned (auto) and user-edited (manual) range calculators. */
    fun saveRangeCalcMethod(value: String) {
        _uiState.update { it.copy(rangeCalcMethod = value) }
        viewModelScope.launch { settingsRepository.setRangeCalcMethod(value) }
    }

    fun showManualRangeTableDialog() {
        _uiState.update { it.copy(showManualRangeTableDialog = true) }
    }

    fun hideManualRangeTableDialog() {
        _uiState.update { it.copy(showManualRangeTableDialog = false) }
    }

    fun saveManualRangeTable(table: List<SettingsRepository.ManualRangePoint>) {
        _uiState.update { it.copy(manualRangeTable = table, showManualRangeTableDialog = false) }
        viewModelScope.launch { settingsRepository.setManualRangeTable(table) }
    }

    fun resetManualRangeTable() {
        val defaults = SettingsRepository.defaultManualRangeTable()
        _uiState.update { it.copy(manualRangeTable = defaults, showManualRangeTableDialog = false) }
        viewModelScope.launch { settingsRepository.resetManualRangeTable() }
    }

    /** Reloads the periods list and the measured-losses hint behind the tariff periods section. */
    private fun loadTariffPeriods() {
        viewModelScope.launch {
            val periods = costCalculator.schedule().periods
            _uiState.update {
                it.copy(
                    tariffPeriods = periods.sortedByDescending { p -> p.startTs },
                    measuredLosses = costCalculator.measuredLosses(),
                )
            }
        }
    }

    fun showTariffPeriods() {
        loadTariffPeriods()
    }

    fun hideTariffPeriods() {
        _uiState.update {
            it.copy(tariffRecalcStatus = null, tariffPeriodError = null)
        }
    }

    /**
     * Saves one period (new or edited) and re-prices everything from the earliest date it can
     * affect: a period added today with a September start makes September recount by itself.
     */
    fun saveTariffPeriod(period: TariffPeriodEntity) {
        viewModelScope.launch {
            // `start_ts` is unique: writing a date another period already holds would throw.
            val occupant = tariffPeriodDao.getByStartTs(period.startTs)
            if (occupant != null && occupant.id != period.id) {
                Log.w(CostCalculator.TAG, "period save rejected start=${period.startTs} taken by id=${occupant.id}")
                _uiState.update {
                    it.copy(tariffPeriodError = appStrings.get(R.string.settings_tariff_period_date_taken))
                }
                return@launch
            }
            val before = tariffPeriodDao.getAllAsc()
            val previousStart = before.find { it.id == period.id }?.startTs
            val wasEarliest = before.firstOrNull()?.id == period.id
            if (period.id == 0L) tariffPeriodDao.insert(period) else tariffPeriodDao.update(period)
            Log.i(CostCalculator.TAG, "period saved start=${period.startTs} home=${period.homeRate} " +
                "dc=${period.dcRate} loss=${period.acLossPct}/${period.dcLossPct} rule=${period.tripRule} " +
                "fuel=${period.fuelPricePerLiter}")
            // The earliest period also covers everything before its own date, so touching it
            // has to re-price the whole history, not just the span from its start_ts.
            val becameEarliest = tariffPeriodDao.getAllAsc().firstOrNull()?.startTs == period.startTs
            val from = if (wasEarliest || becameEarliest) 0L
            else minOf(period.startTs, previousStart ?: period.startTs)
            _uiState.update { it.copy(tariffPeriodError = null) }
            applyTariffChange(from)
        }
    }

    /** Deletes a period; the one before it takes over its span, so that span is re-priced. */
    fun deleteTariffPeriod(period: TariffPeriodEntity) {
        viewModelScope.launch {
            if (tariffPeriodDao.count() <= 1) return@launch
            val wasEarliest = tariffPeriodDao.getAllAsc().firstOrNull()?.id == period.id
            tariffPeriodDao.delete(period)
            Log.i(CostCalculator.TAG, "period deleted start=${period.startTs} wasEarliest=$wasEarliest")
            // Dropping the earliest period hands its span to the next one, which then covers
            // everything before itself as well.
            applyTariffChange(if (wasEarliest) 0L else period.startTs)
        }
    }

    /** Mirror the period in force into the flat settings keys, then recalculate from [fromTs]. */
    private suspend fun applyTariffChange(fromTs: Long) {
        val schedule = costCalculator.schedule()
        schedule.periodAt(System.currentTimeMillis())?.let { current ->
            settingsRepository.mirrorCurrentTariffPeriod(current.homeRate, current.dcRate, current.tripRule)
        }
        val result = costCalculator.recalculate(fromTs, Long.MAX_VALUE)
        _uiState.update {
            it.copy(
                tariffPeriods = schedule.periods.sortedByDescending { p -> p.startTs },
                measuredLosses = costCalculator.measuredLosses(),
                tariffRecalcStatus = appStrings.get(
                    R.string.settings_tariff_recalc_done, result.charges, result.trips
                ),
            )
        }
        delay(4000)
        _uiState.update { it.copy(tariffRecalcStatus = null) }
    }

    /** Save distance units preference (km or miles). */
    fun saveUnits(value: String) {
        _uiState.update { it.copy(units = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_UNITS, value)
        }
    }

    /** Save tyre pressure unit preference (bar or psi). */
    fun savePressureUnit(value: String) {
        _uiState.update { it.copy(pressureUnit = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_PRESSURE_UNIT, value)
        }
    }

    /** Save currency preference. */
    fun saveCurrency(code: String) {
        val currency = SettingsRepository.resolveCurrency(code)
        _uiState.update { it.copy(currency = currency.code, currencySymbol = currency.symbol) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_CURRENCY, code)
        }
    }

    /** Save a user-defined currency symbol (trimmed and capped by [SettingsRepository.setCustomCurrency]). */
    fun saveCustomCurrency(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            if (settingsRepository.setCustomCurrency(text)) {
                val currency = settingsRepository.getCurrency()
                _uiState.update { it.copy(currency = currency.code, currencySymbol = currency.symbol) }
            }
        }
    }

    /** Save the car's charging connector, the voice agent's station filter. */
    fun saveChargeConnector(connector: ChargeConnector) {
        _uiState.update { it.copy(chargeConnector = connector) }
        viewModelScope.launch {
            settingsRepository.setChargeConnector(connector)
        }
    }

    private fun readBootInfo(): String? {
        return try {
            val prefs = appContext.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            val ts = prefs.getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L)
            if (ts == 0L) return null
            val method = prefs.getString(BootReceiver.KEY_LAST_BOOT_METHOD, "?") ?: "?"
            val sdf = SimpleDateFormat("dd.MM.yy HH:mm:ss", Locale.US)
            "${sdf.format(Date(ts))} ($method)"
        } catch (_: Exception) { null }
    }

    fun saveOpenRouterApiKey(value: String) {
        _uiState.update { it.copy(openRouterApiKey = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, value.trim())
            // When a key is entered but no model has been chosen yet, fill in the default.
            // Decision is made against the CURRENT state inside the CAS loop so a concurrent
            // selectModel() call cannot be overwritten by a stale snapshot.
            if (value.isNotBlank()) {
                var filled = false
                _uiState.update {
                    if (it.openRouterModel.isBlank()) {
                        filled = true
                        it.copy(
                            openRouterModel = DEFAULT_OPENROUTER_MODEL,
                            openRouterModelName = DEFAULT_OPENROUTER_MODEL.substringAfterLast("/").substringBefore(":"),
                        )
                    } else {
                        filled = false // reset on CAS retry
                        it
                    }
                }
                if (filled) {
                    settingsRepository.setString(SettingsRepository.KEY_OPENROUTER_MODEL, DEFAULT_OPENROUTER_MODEL)
                }
            }
        }
    }

    fun saveExaApiKey(value: String) {
        _uiState.update { it.copy(exaApiKey = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_EXA_API_KEY, value)
        }
    }

    fun saveBraveApiKey(value: String) {
        _uiState.update { it.copy(braveApiKey = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_BRAVE_API_KEY, value)
        }
    }

    // Multi-provider LLM connections (OpenRouter / Google / custom)

    fun saveCustomName(value: String) = saveConnField(value, SettingsRepository.KEY_CUSTOM_NAME) { s, v -> s.copy(customName = v) }
    fun saveCustomBaseUrl(value: String) = saveConnField(value, SettingsRepository.KEY_CUSTOM_BASE_URL, LlmConnectionResolver.ID_CUSTOM) { s, v -> s.copy(customBaseUrl = v, customModelList = emptyList(), customModelsError = null) }
    fun saveCustomApiKey(value: String) = saveConnField(value, SettingsRepository.KEY_CUSTOM_API_KEY, LlmConnectionResolver.ID_CUSTOM) { s, v -> s.copy(customApiKey = v) }
    fun saveCustomModel(value: String) = saveConnField(value, SettingsRepository.KEY_CUSTOM_MODEL, LlmConnectionResolver.ID_CUSTOM) { s, v -> s.copy(customModel = v) }
    fun saveCustomExtraJson(value: String) = saveConnField(value, SettingsRepository.KEY_CUSTOM_EXTRA_JSON) { s, v -> s.copy(customExtraJson = v) }

    private var googleModelSaveJob: Job? = null
    private var pendingGoogleModel: String? = null

    /**
     * Google direct model id; blank is persisted as "" so the resolver falls back to its default.
     *
     * The field follows every keystroke at once, while the trimmed value is written after a short
     * pause ([GOOGLE_MODEL_SAVE_DEBOUNCE_MS]) that each new edit restarts, so a half-typed model
     * id never replaces the stored one; the write then invalidates the connection check. A value
     * still waiting for its pause is written when the screen clears ([onCleared]) and before a
     * connection test reads the stored model, so leaving Settings never drops the edit.
     */
    fun saveGoogleModel(value: String) {
        _uiState.update { state ->
            state.copy(
                googleModel = value,
                connTestResults = state.connTestResults - LlmConnectionResolver.ID_GOOGLE,
            )
        }
        pendingGoogleModel = value
        googleModelSaveJob?.cancel()
        googleModelSaveJob = viewModelScope.launch {
            delay(GOOGLE_MODEL_SAVE_DEBOUNCE_MS)
            persistGoogleModel(value)
        }
    }

    /**
     * Writes the pending Google model [expected] and refreshes its connection check.
     *
     * Persists are serialized by [googleModelPersistMutex], so an older write that was already
     * in flight can never land after a newer one; a persist whose value a newer edit has already
     * replaced is skipped. The store write is [NonCancellable] and [pendingGoogleModel] is
     * cleared only after it lands, so cancelling the debounce job cannot lose a value.
     */
    private suspend fun persistGoogleModel(expected: String) {
        googleModelPersistMutex.withLock {
            if (pendingGoogleModel != null && pendingGoogleModel != expected) return
            withContext(NonCancellable) {
                settingsRepository.setString(SettingsRepository.KEY_GOOGLE_MODEL, expected.trim())
                if (pendingGoogleModel == expected) pendingGoogleModel = null
            }
        }
        val status = llmConnectionCheck.status(LlmConnectionResolver.ID_GOOGLE)
        _uiState.update { it.copy(connChecks = it.connChecks + (LlmConnectionResolver.ID_GOOGLE to status)) }
    }

    /** Cancels the debounce and writes a pending Google model now; a no-op when nothing is pending. */
    private suspend fun flushPendingGoogleModel() {
        val value = pendingGoogleModel ?: return
        googleModelSaveJob?.cancel()
        googleModelSaveJob = null
        persistGoogleModel(value)
    }

    /** Fetches the OpenCode Go model list and opens the picker dialog over it. */
    fun showOpenCodeGoModelPicker() {
        val apiKey = _uiState.value.openCodeGoApiKey
        if (apiKey.isBlank()) return
        _uiState.update {
            it.copy(showOpenCodeGoModelPicker = true, openCodeGoModelsLoading = true)
        }
        viewModelScope.launch {
            val models = openCodeGoModels.fetch(apiKey)
            _uiState.update { it.copy(openCodeGoModels = models, openCodeGoModelsLoading = false) }
        }
    }

    fun hideOpenCodeGoModelPicker() {
        _uiState.update { it.copy(showOpenCodeGoModelPicker = false) }
    }

    /** Persists the picked OpenCode Go model and its wire protocol; the connection check is invalidated until the next test. */
    fun selectOpenCodeGoModel(model: String) {
        val connId = LlmConnectionResolver.ID_OPENCODE_GO
        val protocol = (
            _uiState.value.openCodeGoModels.firstOrNull { it.id == model }
                ?: OpenCodeGoModels.PINNED_MODELS.firstOrNull { it.id == model }
            )?.protocol ?: LlmWireProtocol.CHAT_COMPLETIONS
        _uiState.update {
            it.copy(
                openCodeGoModel = model,
                showOpenCodeGoModelPicker = false,
                connTestResults = it.connTestResults - connId,
            )
        }
        viewModelScope.launch {
            settingsRepository.setStrings(
                mapOf(
                    SettingsRepository.KEY_OPENCODE_GO_MODEL to model,
                    SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL to protocol.wireName,
                ),
            )
            val status = llmConnectionCheck.status(connId)
            _uiState.update { it.copy(connChecks = it.connChecks + (connId to status)) }
        }
    }

    override fun onCleared() {
        // viewModelScope is already cancelled here, so hand a waiting Google model write to a
        // detached IO coroutine that outlives the ViewModel; leaving Settings within the debounce
        // window must not lose the edit, and the main thread never blocks on the Room write.
        val value = pendingGoogleModel
        if (value != null) {
            pendingGoogleModel = null
            CoroutineScope(SupervisorJob() + ioDispatcher).launch { persistGoogleModel(value) }
        }
        super.onCleared()
    }

    private fun saveConnField(
        value: String,
        key: String,
        invalidateConnId: String? = null,
        update: (SettingsUiState, String) -> SettingsUiState,
    ) {
        _uiState.update { state ->
            val next = update(state, value)
            if (invalidateConnId != null) next.copy(connTestResults = next.connTestResults - invalidateConnId)
            else next
        }
        viewModelScope.launch {
            settingsRepository.setString(key, value.trim())
            if (invalidateConnId != null) {
                val status = llmConnectionCheck.status(invalidateConnId)
                _uiState.update { it.copy(connChecks = it.connChecks + (invalidateConnId to status)) }
            }
        }
    }

    /**
     * Clears the stored API key for OpenRouter, Google or OpenCode Go while preserving its chosen
     * model. Clearing the Google key while Chirp 3: HD is the active TTS source falls back to offline.
     */
    fun deleteConnKey(id: String) {
        when (id) {
            LlmConnectionResolver.ID_OPENROUTER -> {
                _uiState.update {
                    it.copy(openRouterApiKey = "", connTestResults = it.connTestResults - id)
                }
                viewModelScope.launch {
                    settingsRepository.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "")
                    val status = llmConnectionCheck.status(id)
                    _uiState.update { it.copy(connChecks = it.connChecks + (id to status)) }
                }
            }
            LlmConnectionResolver.ID_GOOGLE -> {
                _uiState.update {
                    it.copy(googleApiKey = "", connTestResults = it.connTestResults - id)
                }
                if (_uiState.value.ttsSource == OnlineVoiceCatalog.CHIRP) setTtsSource(TtsRouter.OFFLINE)
                viewModelScope.launch {
                    settingsRepository.setString(SettingsRepository.KEY_GOOGLE_API_KEY, "")
                    val status = llmConnectionCheck.status(id)
                    _uiState.update { it.copy(connChecks = it.connChecks + (id to status)) }
                }
            }
            LlmConnectionResolver.ID_OPENCODE_GO -> {
                _uiState.update {
                    it.copy(openCodeGoApiKey = "", connTestResults = it.connTestResults - id)
                }
                viewModelScope.launch {
                    settingsRepository.setString(SettingsRepository.KEY_OPENCODE_GO_API_KEY, "")
                    val status = llmConnectionCheck.status(id)
                    _uiState.update { it.copy(connChecks = it.connChecks + (id to status)) }
                }
            }
        }
    }

    fun applyCustomPreset(name: String, baseUrl: String, model: String) {
        saveCustomName(name)
        saveCustomBaseUrl(baseUrl)
        saveCustomModel(model)
    }

    override fun selectPrimaryConn(id: String) {
        _uiState.update { it.copy(primaryConn = id) }
        viewModelScope.launch { settingsRepository.setString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, id) }
    }

    fun selectFallbackConn(id: String) {
        _uiState.update { it.copy(fallbackConn = id) }
        viewModelScope.launch { settingsRepository.setString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, id) }
    }

    /**
     * Round-trips a canned prompt through the given connection to verify it actually works
     * (not just that the fields are filled in). One in-flight guard per screen: a tap while
     * another check is running is ignored. A Google check first flushes a debounced Google
     * model edit, so it tests the model on screen.
     */
    fun testConnection(connId: String) {
        if (_uiState.value.connTestRunning != null) return
        _uiState.update { it.copy(connTestRunning = connId) }
        viewModelScope.launch {
            if (connId == LlmConnectionResolver.ID_GOOGLE) flushPendingGoogleModel()
            val start = SystemClock.elapsedRealtime()
            val result = llmConnectionCheck.check(connId)
            val status = llmConnectionCheck.status(connId)
            val elapsedSec = (SystemClock.elapsedRealtime() - start) / 1000.0
            val text = result.fold(
                onSuccess = { appStrings.get(R.string.settings_conn_check_ok, elapsedSec) },
                onFailure = { err ->
                    if (err is LlmConnectionCheck.NotConfiguredException) {
                        appStrings.get(R.string.settings_conn_not_configured)
                    } else {
                        networkErrorMessage(err)
                    }
                },
            )
            _uiState.update {
                it.copy(
                    connTestRunning = null,
                    connTestResults = it.connTestResults + (connId to text),
                    connChecks = it.connChecks + (connId to status),
                )
            }
        }
    }

    /** Maps network exceptions to Russian user-readable messages. Used by testConnection and loadCustomModels.
     * Walks the cause chain (up to 5 hops) so wrapped exceptions (e.g. IOException("…", UnknownHostException))
     * are matched correctly. */
    private fun networkErrorMessage(t: Throwable): String {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            when (cur) {
                is java.net.UnknownHostException -> return appStrings.get(R.string.settings_error_dns)
                is java.net.SocketTimeoutException -> return appStrings.get(R.string.settings_error_timeout)
                is LlmHttpException -> return appStrings.get(R.string.settings_error_with_message, "HTTP ${cur.code}")
            }
            cur = cur.cause
            depth++
        }
        return appStrings.get(R.string.settings_error_with_message, t.message ?: "?")
    }

    /** Fetches model list from the custom connection's base URL and shows the picker dialog. */
    fun loadCustomModels() {
        val baseUrl = _uiState.value.customBaseUrl
        val apiKey = _uiState.value.customApiKey
        if (baseUrl.isBlank() || apiKey.isBlank()) return
        _uiState.update { it.copy(customModelsLoading = true, customModelsError = null, customModelList = emptyList(), showCustomModelPicker = true) }
        viewModelScope.launch {
            val result = openRouterClient.fetchModelsFromUrl(baseUrl, apiKey)
            result.fold(
                onSuccess = { models ->
                    _uiState.update { it.copy(customModelList = models, customModelsLoading = false) }
                },
                onFailure = { t ->
                    _uiState.update {
                        it.copy(customModelsError = networkErrorMessage(t), customModelsLoading = false)
                    }
                },
            )
        }
    }

    fun hideCustomModelPickerDialog() {
        _uiState.update { it.copy(showCustomModelPicker = false) }
    }

    fun selectModel(model: OpenRouterModel) {
        val connId = LlmConnectionResolver.ID_OPENROUTER
        _uiState.update {
            it.copy(
                openRouterModel = model.id,
                openRouterModelName = model.name,
                showModelPicker = false,
                connTestResults = it.connTestResults - connId,
            )
        }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_OPENROUTER_MODEL, model.id)
            val status = llmConnectionCheck.status(connId)
            _uiState.update { it.copy(connChecks = it.connChecks + (connId to status)) }
        }
    }

    fun showModelPicker() {
        val apiKey = _uiState.value.openRouterApiKey
        if (apiKey.isBlank()) return
        _uiState.update { it.copy(showModelPicker = true) }
        loadModels(apiKey)
    }

    fun hideModelPicker() {
        _uiState.update { it.copy(showModelPicker = false) }
    }

    /**
     * Fetches the OpenRouter model list into [SettingsUiState.availableModels], shared by both the
     * AI-insights model picker (IntegrationsSection) and the agent model picker (Voice-agent section) so the
     * list is fetched once regardless of which picker triggers it. Uses the same OpenRouter API key
     * from Integrations for both.
     */
    private fun loadModels(apiKey: String = _uiState.value.openRouterApiKey) {
        if (apiKey.isBlank()) return
        _uiState.update { it.copy(modelsLoading = true) }
        viewModelScope.launch {
            val models = insightsManager.getModels(apiKey)
            _uiState.update { it.copy(availableModels = models, modelsLoading = false) }
        }
    }

    // --- Smart Home (hidden) ---

    private var versionTapCount = 0
    private var lastVersionTapTime = 0L

    fun onVersionTap() {
        val now = System.currentTimeMillis()
        if (now - lastVersionTapTime > 2000) versionTapCount = 0
        lastVersionTapTime = now
        versionTapCount++
        if (versionTapCount >= 7) {
            _uiState.update { it.copy(devModeUnlocked = true) }
            versionTapCount = 0
        }
    }

    fun updateAliceEndpoint(value: String) {
        _uiState.update { it.copy(aliceEndpoint = value) }
    }

    fun updateAliceApiKey(value: String) {
        _uiState.update { it.copy(aliceApiKey = value) }
    }

    fun saveAliceSettings() {
        val state = _uiState.value
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_ALICE_ENDPOINT, state.aliceEndpoint)
            settingsRepository.setString(SettingsRepository.KEY_ALICE_API_KEY, state.aliceApiKey)
            val enabled = state.aliceEndpoint.isNotBlank() && state.aliceApiKey.isNotBlank()
            settingsRepository.setString(SettingsRepository.KEY_ALICE_ENABLED, enabled.toString())
            _uiState.update { it.copy(aliceEnabled = enabled, aliceSaveStatus = appStrings.get(R.string.settings_saved)) }
            delay(2000)
            _uiState.update { it.copy(aliceSaveStatus = null) }
        }
    }

    fun toggleAlice(enabled: Boolean) {
        _uiState.update { it.copy(aliceEnabled = enabled) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_ALICE_ENABLED, enabled.toString())
        }
    }

    fun toggleAbrpTelemetry(enabled: Boolean) {
        // Switching ON without a user token is meaningless — Iternio rejects the
        // call and we'd just spam failed requests. UI also gates on this flag,
        // but enforce here so programmatic callers can't bypass it.
        val effective = enabled && _uiState.value.abrpUserToken.isNotBlank()
        _uiState.update { it.copy(abrpTelemetryEnabled = effective) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_ABRP_ENABLED, effective.toString())
        }
    }

    fun updateAbrpUserToken(value: String) {
        _uiState.update { it.copy(abrpUserToken = value) }
    }

    fun saveAbrpSettings() {
        val state = _uiState.value
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_ABRP_USER_TOKEN, state.abrpUserToken.trim())
            val enabled = state.abrpTelemetryEnabled && state.abrpUserToken.isNotBlank()
            settingsRepository.setString(SettingsRepository.KEY_ABRP_ENABLED, enabled.toString())
            _uiState.update {
                it.copy(
                    abrpTelemetryEnabled = enabled,
                    abrpSaveStatus = appStrings.get(R.string.settings_saved),
                )
            }
            delay(2000)
            _uiState.update { it.copy(abrpSaveStatus = null) }
        }
    }

    fun toggleWebhook(enabled: Boolean) {
        // Same reasoning as ABRP: without a URL there is nowhere to send, and
        // an "on" toggle with no target only confuses the user.
        val effective = enabled && _uiState.value.webhookUrl.isNotBlank()
        _uiState.update { it.copy(webhookEnabled = effective) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_WEBHOOK_ENABLED, effective.toString())
        }
    }

    fun toggleAbrpSendLocation(enabled: Boolean) {
        _uiState.update { it.copy(abrpSendLocation = enabled) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_ABRP_SEND_LOCATION, enabled.toString())
        }
    }

    fun toggleWebhookSendLocation(enabled: Boolean) {
        _uiState.update { it.copy(webhookSendLocation = enabled) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, enabled.toString())
        }
    }

    fun updateWebhookUrl(value: String) {
        _uiState.update { it.copy(webhookUrl = value) }
    }

    fun updateWebhookSecret(value: String) {
        _uiState.update { it.copy(webhookSecret = value) }
    }

    fun saveWebhookSettings() {
        val state = _uiState.value
        val url = state.webhookUrl.trim()
        viewModelScope.launch {
            // Reject garbage early: the send path silently drops an unparsable
            // URL, so without this the user would see a working toggle and no data.
            val valid = url.isEmpty() || url.toHttpUrlOrNull()
                ?.let { com.bydmate.app.data.remote.WebhookTelemetryClient.isAllowedWebhookUrl(it) } == true
            if (!valid) {
                _uiState.update {
                    it.copy(webhookSaveStatus = appStrings.get(R.string.settings_webhook_invalid_url))
                }
                delay(2000)
                _uiState.update { it.copy(webhookSaveStatus = null) }
                return@launch
            }
            settingsRepository.setString(SettingsRepository.KEY_WEBHOOK_URL, url)
            settingsRepository.setString(SettingsRepository.KEY_WEBHOOK_SECRET, state.webhookSecret.trim())
            val enabled = state.webhookEnabled && url.isNotEmpty()
            settingsRepository.setString(SettingsRepository.KEY_WEBHOOK_ENABLED, enabled.toString())
            _uiState.update {
                it.copy(
                    webhookUrl = url,
                    webhookEnabled = enabled,
                    webhookSaveStatus = appStrings.get(R.string.settings_webhook_saved),
                )
            }
            delay(2000)
            _uiState.update { it.copy(webhookSaveStatus = null) }
        }
    }

    fun saveMapTileSource(source: String) {
        _uiState.update { it.copy(mapTileSource = source) }
        viewModelScope.launch {
            settingsRepository.setMapTileSource(source)
        }
    }

    fun saveConsumptionGood(value: String) {
        _uiState.update { it.copy(consumptionGood = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_CONSUMPTION_GOOD, value)
        }
    }

    fun saveConsumptionBad(value: String) {
        _uiState.update { it.copy(consumptionBad = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_CONSUMPTION_BAD, value)
        }
    }

    // -------------------------------------------------------------------------
    // Voice settings actions
    // -------------------------------------------------------------------------

    /**
     * Writes [enabled] to Room AND to SharedPreferences("voice") so the
     * AccessibilityService (SteeringWheelKeyService) picks it up synchronously.
     * Room (SettingsRepository) is the primary store; the prefs file is a mirror
     * required because AccessibilityServices cannot query Room on a background thread.
     */
    override fun setVoiceEnabled(enabled: Boolean) {
        _uiState.update { it.copy(voiceEnabled = enabled) }
        viewModelScope.launch {
            settingsRepository.setVoiceEnabled(enabled)
            // Mirror into "voice" SharedPreferences for SteeringWheelKeyService
            appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .edit().putBoolean(SettingsRepository.KEY_VOICE_ENABLED, enabled).apply()
            // Best-effort re-bind of the a11y key service (PTT is dead without it), same
            // pattern as ClusterProjectionManager.enableStarControl: bootstrap the daemon
            // FIRST — HelperClient only resolves an existing binder, so without ensureRunning()
            // the call silently no-ops when the daemon is not up. Only needed on enable.
            if (enabled) {
                if (helperBootstrap.ensureRunning()) {
                    helperClient.enableAccessibilityService()
                } else {
                    Log.e(TAG, "helper daemon not running; cannot self-enable a11y for voice PTT")
                }
                // Pre-warm the recognizer so the first PTT after enabling voice doesn't pay the
                // cold model-load cost (Task 5). No-op if the model isn't downloaded yet.
                viewModelScope.launch(Dispatchers.IO) { runCatching { continuousAsr.warmUp() } }
            }
        }
    }

    /**
     * Persists the keycode learned from [LearnButtonDialog] into Room and into
     * SharedPreferences("voice") so SteeringWheelKeyService reads the new value immediately.
     * [companions] (other codes of the same press) always replace the stored ones.
     */
    fun saveVoiceKeycode(keycode: Int, companions: Set<Int>) {
        _uiState.update { it.copy(voiceKeycode = keycode) }
        val companionsCsv = voiceCompanionsToCsv(companions)
        viewModelScope.launch {
            settingsRepository.setVoiceKeycode(keycode)
            settingsRepository.setString(SettingsRepository.KEY_VOICE_COMPANIONS, companionsCsv)
            // Mirror for SteeringWheelKeyService
            appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .edit().putInt(SettingsRepository.KEY_VOICE_KEYCODE, keycode)
                .putString(SettingsRepository.KEY_VOICE_COMPANIONS, companionsCsv).apply()
        }
    }

    // --- Assistant behaviour (Section 4.20) ---

    /** Stores `assistant_reasoning_effort`, read by the LLM transport for OpenRouter and Google. */
    fun setAssistantReasoningEffort(effort: ReasoningEffort) {
        assistantSettings.setReasoningEffort(effort)
        _uiState.update { it.copy(assistantReasoningEffort = effort) }
    }

    /** Stores `assistant_idle_minutes`; the stored value is clamped to 2–60 and shown back. */
    fun setAssistantIdleMinutes(minutes: Int) {
        val stored = assistantSettings.setIdleMinutes(minutes)
        _uiState.update { it.copy(assistantIdleMinutes = stored) }
    }

    /** Stores `assistant_follow_up_sec`; values outside 0/5/8/15 fall back to the default 8 s. */
    fun setAssistantFollowUpSec(seconds: Int) {
        val stored = assistantSettings.setFollowUpSeconds(seconds)
        _uiState.update { it.copy(assistantFollowUpSec = stored) }
    }

    /** Stores `assistant_silence_threshold_ms`; the stored value is clamped to 300–10000 and shown back. */
    fun setAssistantSilenceThresholdMs(milliseconds: Int) {
        val stored = assistantSettings.setSilenceThresholdMs(milliseconds)
        _uiState.update { it.copy(assistantSilenceThresholdMs = stored) }
    }

    /** Stores `assistant_live_transcription`. */
    fun setAssistantLiveTranscription(enabled: Boolean) {
        assistantSettings.setLiveTranscriptionEnabled(enabled)
        _uiState.update { it.copy(assistantLiveTranscription = enabled) }
    }

    // --- Speech recognition (STT) model selection ---

    /** Stores the active language's offline STT choice; unknown choices store `auto`. */
    fun setSttOfflineChoice(choice: String) {
        val language = VoiceLanguage.fromCode(_uiState.value.voiceLanguage)
        val stored = assistantSettings.setSttOfflineChoice(language, choice)
        _uiState.update {
            it.copy(sttOfflineChoice = stored, sttLockedSpecIds = lockedSttSpecIds(it.asrReady))
        }
    }

    /** Stores `stt_source`: `auto` or a visible provider id; unknown ids store `auto`. */
    fun setSttSource(source: String) {
        val stored = assistantSettings.setSttSource(source)
        _uiState.update { it.copy(sttSource = stored) }
    }

    /** Stores `stt_model_<providerId>`; unknown models store the provider default. */
    fun setSttOnlineModel(providerId: String, modelId: String) {
        val stored = assistantSettings.setSttModel(providerId, modelId)
        if (stored.isNotEmpty()) {
            _uiState.update { it.copy(sttOnlineModels = it.sttOnlineModels + (providerId to stored)) }
        }
    }

    /** Stores `stt_local_fallback`. */
    fun setSttLocalFallbackEnabled(enabled: Boolean) {
        assistantSettings.setSttLocalFallbackEnabled(enabled)
        _uiState.update { it.copy(sttLocalFallback = enabled) }
    }

    /** Offline model ids locked from deletion, read from the voice prefs and ready models. */
    private fun lockedSttSpecIds(asrReady: Set<String>): Set<String> =
        AssistantSettings.lockedSttSpecIds(
            appContext.getSharedPreferences(AssistantSettings.PREFS_NAME, Context.MODE_PRIVATE),
        ) { spec -> spec.id in asrReady }

    /** Stores `assistant_wait_cue`. */
    fun setAssistantWaitCue(enabled: Boolean) {
        assistantSettings.setWaitCueEnabled(enabled)
        _uiState.update { it.copy(assistantWaitCue = enabled) }
    }

    /** Stores `assistant_question_long_wait`. */
    fun setAssistantQuestionLongWait(enabled: Boolean) {
        assistantSettings.setQuestionLongWait(enabled)
        _uiState.update { it.copy(assistantQuestionLongWait = enabled) }
    }

    /** Stores `assistant_speaker_seats`. */
    fun setAssistantSpeakerSeats(enabled: Boolean) {
        assistantSettings.setSpeakerSeatsEnabled(enabled)
        _uiState.update { it.copy(assistantSpeakerSeats = enabled) }
    }

    /**
     * Stores `capture_navigator_text` and starts or stops the in-memory capture ring; the
     * holder owns the 15-minute auto-off, so no timer is scheduled here.
     */
    fun setCaptureNavigatorText(enabled: Boolean) {
        assistantSettings.setCaptureNavigatorText(enabled)
        if (enabled) NavigatorTextCapture.start() else NavigatorTextCapture.stop()
        _uiState.update { it.copy(captureNavigatorText = enabled && NavigatorTextCapture.isActive()) }
    }

    /** Stores `assistant_reply_style` (model-facing: applies from the next conversation). */
    fun setAssistantReplyStyle(style: ReplyStyle) {
        assistantSettings.setReplyStyle(style)
        _uiState.update { it.copy(assistantReplyStyle = style) }
    }

    /** Stores `assistant_earlier_today`. */
    fun setAssistantEarlierToday(enabled: Boolean) {
        assistantSettings.setEarlierTodayEnabled(enabled)
        _uiState.update { it.copy(assistantEarlierToday = enabled) }
    }

    /** Stores `assistant_cards` (model-facing: applies from the next conversation). */
    fun setAssistantCards(enabled: Boolean) {
        assistantSettings.setCardsEnabled(enabled)
        _uiState.update { it.copy(assistantCards = enabled) }
    }

    /** Stores `assistant_card_seconds`; only 10/15/20/30 s are accepted, anything else becomes 15 s. */
    fun setAssistantCardSeconds(seconds: Int) {
        val stored = assistantSettings.setCardSeconds(seconds)
        _uiState.update { it.copy(assistantCardSeconds = stored) }
    }

    /** Stores `assistant_card_text_size`. */
    fun setAssistantCardTextSize(size: CardTextSize) {
        assistantSettings.setCardTextSize(size)
        _uiState.update { it.copy(assistantCardTextSize = size) }
    }

    /** Stores `assistant_card_position`; applies to the next card shown and is not model-facing. */
    fun setAssistantCardPosition(position: AssistantCardPosition) {
        assistantSettings.setCardPosition(position)
        _uiState.update { it.copy(assistantCardPosition = position) }
    }

    /** Stores `assistant_confirm_all_calls`. */
    fun setAssistantConfirmAllCalls(enabled: Boolean) {
        assistantSettings.setConfirmAllCalls(enabled)
        _uiState.update { it.copy(assistantConfirmAllCalls = enabled) }
    }

    /** Stores `assistant_announce_calls`. */
    fun setAssistantAnnounceCalls(enabled: Boolean) {
        assistantSettings.setAnnounceCalls(enabled)
        _uiState.update { it.copy(assistantAnnounceCalls = enabled) }
    }

    // --- Assistant v3: phone link, calendar, reminders, messages, calls and proactive (Section 4.13) ---

    /** Stores `assistant_link_use_calendar` (model-facing: applies from the next conversation). */
    fun setLinkUseCalendar(enabled: Boolean) {
        assistantSettings.setLinkUseCalendar(enabled)
        _uiState.update { it.copy(linkUseCalendar = enabled) }
    }

    /** Stores `assistant_link_use_messages` (model-facing: applies from the next conversation). */
    fun setLinkUseMessages(enabled: Boolean) {
        assistantSettings.setLinkUseMessages(enabled)
        _uiState.update { it.copy(linkUseMessages = enabled) }
    }

    /** Stores `assistant_link_use_calls` (model-facing: applies from the next conversation). */
    fun setLinkUseCalls(enabled: Boolean) {
        assistantSettings.setLinkUseCalls(enabled)
        _uiState.update { it.copy(linkUseCalls = enabled) }
    }

    /** Stores `assistant_calendar_visible_ids`; an empty set means every phone calendar is visible. */
    fun setCalendarVisibleIds(ids: Set<String>) {
        assistantSettings.setCalendarVisibleIds(ids)
        _uiState.update { it.copy(calendarVisibleIds = assistantSettings.calendarVisibleIds()) }
    }

    /**
     * Stores [level] for [calendarId] in `assistant_calendar_detail_levels`, [CalendarDetailLevel.FULL]
     * included. Every other calendar of [calendars] that shows as full is stored as full too, so
     * restricting one does not restrict the rest of its account: the G6 rule then applies only to
     * calendar ids that appear later.
     */
    fun setCalendarDetailLevel(calendarId: String, level: CalendarDetailLevel, calendars: List<PhoneCalendar>) {
        val stored = assistantSettings.calendarDetailLevels()
        val restrictedAccounts = assistantSettings.calendarRestrictedAccounts()
        val next = stored.toMutableMap()
        for (calendar in calendars) {
            val shown = effectiveCalendarDetailLevel(stored, restrictedAccounts, calendars, calendar.calendarId)
            if (shown == CalendarDetailLevel.FULL) next[calendar.calendarId] = shown
        }
        next[calendarId] = level
        assistantSettings.setCalendarDetailLevels(next)
        _uiState.update { it.copy(calendarDetailLevels = assistantSettings.calendarDetailLevels()) }
    }

    /** Records whether [accountKey] still has a restricted detail level (G6). */
    fun setCalendarAccountRestricted(accountKey: String, restricted: Boolean) {
        val next = assistantSettings.calendarRestrictedAccounts().toMutableSet()
        if (restricted) next += accountKey else next -= accountKey
        assistantSettings.setCalendarRestrictedAccounts(next)
        _uiState.update { it.copy(calendarRestrictedAccounts = assistantSettings.calendarRestrictedAccounts()) }
    }

    /** Stores `assistant_calendar_write_id` (null clears it) and re-reads the reminder-calendar fallback. */
    fun setCalendarWriteId(calendarId: String?) {
        assistantSettings.setCalendarWriteId(calendarId)
        _uiState.update {
            it.copy(
                calendarWriteId = assistantSettings.calendarWriteId(),
                calendarReminderId = assistantSettings.calendarReminderId(),
            )
        }
    }

    /** Stores `assistant_calendar_reminder_id` (null falls back to the write calendar). */
    fun setCalendarReminderId(calendarId: String?) {
        assistantSettings.setCalendarReminderId(calendarId)
        _uiState.update { it.copy(calendarReminderId = assistantSettings.calendarReminderId()) }
    }

    /** Stores `assistant_calendar_context_next` (model-facing: applies from the next conversation). */
    fun setCalendarContextNext(enabled: Boolean) {
        assistantSettings.setCalendarContextNext(enabled)
        _uiState.update { it.copy(calendarContextNext = enabled) }
    }

    /** Stores `assistant_calendar_event_minutes`, clamped to 15..240. */
    fun setCalendarEventMinutes(minutes: Int) {
        val stored = assistantSettings.setCalendarEventMinutes(minutes)
        _uiState.update { it.copy(calendarEventMinutes = stored) }
    }

    /** Stores `assistant_calendar_event_alert_min`; values outside its choices store the default 15. */
    fun setCalendarEventAlertMin(minutes: Int) {
        val stored = assistantSettings.setCalendarEventAlertMin(minutes)
        _uiState.update { it.copy(calendarEventAlertMin = stored) }
    }

    /** Stores `assistant_calendar_reminder_minutes`; values outside its choices store the default 0. */
    fun setCalendarReminderMinutes(minutes: Int) {
        val stored = assistantSettings.setCalendarReminderMinutes(minutes)
        _uiState.update { it.copy(calendarReminderMinutes = stored) }
    }

    /** Stores `assistant_calendar_leave_buffer_min`, clamped to 0..30. */
    fun setCalendarLeaveBufferMin(minutes: Int) {
        val stored = assistantSettings.setCalendarLeaveBufferMin(minutes)
        _uiState.update { it.copy(calendarLeaveBufferMin = stored) }
    }

    /** Stores `assistant_reminders_confirm`. */
    fun setRemindersConfirm(enabled: Boolean) {
        assistantSettings.setRemindersConfirm(enabled)
        _uiState.update { it.copy(remindersConfirm = enabled) }
    }

    /** Stores `assistant_reminders_arrive_m`, clamped to 100..2000 m. */
    fun setRemindersArriveM(meters: Int) {
        val stored = assistantSettings.setRemindersArriveM(meters)
        _uiState.update { it.copy(remindersArriveM = stored) }
    }

    /** Stores `assistant_reminders_leave_m`, clamped to 100..1000 m. */
    fun setRemindersLeaveM(meters: Int) {
        val stored = assistantSettings.setRemindersLeaveM(meters)
        _uiState.update { it.copy(remindersLeaveM = stored) }
    }

    /** Stores `assistant_reminders_announce_in_car`. */
    fun setRemindersAnnounceInCar(enabled: Boolean) {
        assistantSettings.setRemindersAnnounceInCar(enabled)
        _uiState.update { it.copy(remindersAnnounceInCar = enabled) }
    }

    /** Stores `assistant_reminders_speak_when_quiet`. */
    fun setRemindersSpeakWhenQuiet(enabled: Boolean) {
        assistantSettings.setRemindersSpeakWhenQuiet(enabled)
        _uiState.update { it.copy(remindersSpeakWhenQuiet = enabled) }
    }

    /** Stores `assistant_messages_enabled` (model-facing: applies from the next conversation). */
    fun setMessagesEnabled(enabled: Boolean) {
        assistantSettings.setMessagesEnabled(enabled)
        _uiState.update { it.copy(messagesEnabled = enabled) }
    }

    /**
     * Stores `assistant_link_use_messages` and `assistant_messages_enabled` together for the
     * Messages page's single main switch (SET-17); both are model-facing and apply from the
     * next conversation.
     */
    fun setMessagesMainSwitch(enabled: Boolean) {
        assistantSettings.setLinkUseMessages(enabled)
        assistantSettings.setMessagesEnabled(enabled)
        _uiState.update { it.copy(linkUseMessages = enabled, messagesEnabled = enabled) }
    }

    /**
     * Stores the package allowlist `assistant_messages_apps` and pushes it as `messages.apps`
     * when the phone is connected.
     */
    fun setMessagesApps(apps: Set<String>) {
        assistantSettings.setMessagesApps(apps)
        _uiState.update { it.copy(messagesApps = assistantSettings.messagesApps()) }
        linkFirstExchange?.requestCaptureSettingsPush()
    }

    /** Stores `assistant_messages_strip_sec`; values outside its choices store the default 20 s. */
    fun setMessagesStripSec(seconds: Int) {
        val stored = assistantSettings.setMessagesStripSec(seconds)
        _uiState.update { it.copy(messagesStripSec = stored) }
    }

    /** Stores `assistant_messages_sound`. */
    fun setMessagesSound(enabled: Boolean) {
        assistantSettings.setMessagesSound(enabled)
        _uiState.update { it.copy(messagesSound = enabled) }
    }

    /** Stores `assistant_messages_auto_read`. */
    fun setMessagesAutoRead(enabled: Boolean) {
        assistantSettings.setMessagesAutoRead(enabled)
        _uiState.update { it.copy(messagesAutoRead = enabled) }
    }

    /** Stores `assistant_messages_offline_voice`. */
    fun setMessagesOfflineVoice(enabled: Boolean) {
        assistantSettings.setMessagesOfflineVoice(enabled)
        _uiState.update { it.copy(messagesOfflineVoice = enabled) }
    }

    /** Stores `assistant_messages_mask_codes`. */
    fun setMessagesMaskCodes(enabled: Boolean) {
        assistantSettings.setMessagesMaskCodes(enabled)
        _uiState.update { it.copy(messagesMaskCodes = enabled) }
    }

    /** Stores `assistant_messages_ai_text` (model-facing: applies from the next conversation). */
    fun setMessagesAiText(policy: MessagesAiText) {
        assistantSettings.setMessagesAiText(policy)
        _uiState.update { it.copy(messagesAiText = assistantSettings.messagesAiText()) }
    }

    /** Stores `assistant_messages_read_chars`; values outside its choices store the default 600. */
    fun setMessagesReadChars(chars: Int) {
        val stored = assistantSettings.setMessagesReadChars(chars)
        _uiState.update { it.copy(messagesReadChars = stored) }
    }

    /** Stores `assistant_messages_offer_aloud`. */
    fun setMessagesOfferAloud(enabled: Boolean) {
        assistantSettings.setMessagesOfferAloud(enabled)
        _uiState.update { it.copy(messagesOfferAloud = enabled) }
    }

    /** Stores `assistant_messages_groups`. */
    fun setMessagesGroups(mode: MessagesGroups) {
        assistantSettings.setMessagesGroups(mode)
        _uiState.update { it.copy(messagesGroups = assistantSettings.messagesGroups()) }
    }

    /** Stores `assistant_messages_keep_min`; values outside its choices store the default 60. */
    fun setMessagesKeepMin(minutes: Int) {
        val stored = assistantSettings.setMessagesKeepMin(minutes)
        _uiState.update { it.copy(messagesKeepMin = stored) }
    }

    /** Stores `assistant_messages_backlog_min`; values outside its choices store the default 15 (0 is off). */
    fun setMessagesBacklogMin(minutes: Int) {
        val stored = assistantSettings.setMessagesBacklogMin(minutes)
        _uiState.update { it.copy(messagesBacklogMin = stored) }
    }

    /** Stores `assistant_messages_read_back` (model-facing: applies from the next conversation). */
    fun setMessagesReadBack(enabled: Boolean) {
        assistantSettings.setMessagesReadBack(enabled)
        _uiState.update { it.copy(messagesReadBack = enabled) }
    }

    /**
     * Stores `assistant_messages_saved_links` and pushes it as `messages.saved_links` when the
     * phone is connected.
     */
    fun setMessagesSavedLinks(enabled: Boolean) {
        assistantSettings.setMessagesSavedLinks(enabled)
        _uiState.update { it.copy(messagesSavedLinks = enabled) }
        linkFirstExchange?.requestCaptureSettingsPush()
    }

    /**
     * Stores `assistant_messages_link_days` (clamped to 1..30) and pushes it as
     * `messages.saved_link_days` when the phone is connected.
     */
    fun setMessagesLinkDays(days: Int) {
        val stored = assistantSettings.setMessagesLinkDays(days)
        _uiState.update { it.copy(messagesLinkDays = stored) }
        linkFirstExchange?.requestCaptureSettingsPush()
    }

    /** Stores `assistant_messages_sms_fallback`. */
    fun setMessagesSmsFallback(enabled: Boolean) {
        assistantSettings.setMessagesSmsFallback(enabled)
        _uiState.update { it.copy(messagesSmsFallback = enabled) }
    }

    /** Stores `assistant_messages_text_display`. */
    fun setMessagesTextDisplay(mode: MessageTextDisplay) {
        assistantSettings.setMessagesTextDisplay(mode)
        _uiState.update { it.copy(messagesTextDisplay = mode) }
    }

    /** Stores `assistant_messages_play_marks_read`. */
    fun setMessagesPlayMarksRead(enabled: Boolean) {
        assistantSettings.setMessagesPlayMarksRead(enabled)
        _uiState.update { it.copy(messagesPlayMarksRead = enabled) }
    }

    /** Stores `assistant_calls_missed_strip`. */
    fun setCallsMissedStrip(enabled: Boolean) {
        assistantSettings.setCallsMissedStrip(enabled)
        _uiState.update { it.copy(callsMissedStrip = enabled) }
    }

    /** Stores `assistant_calls_announce_incoming`. */
    fun setCallsAnnounceIncoming(enabled: Boolean) {
        assistantSettings.setCallsAnnounceIncoming(enabled)
        _uiState.update { it.copy(callsAnnounceIncoming = enabled) }
    }

    /** Stores `assistant_calls_voice_answer`. */
    fun setCallsVoiceAnswer(enabled: Boolean) {
        assistantSettings.setCallsVoiceAnswer(enabled)
        _uiState.update { it.copy(callsVoiceAnswer = enabled) }
    }

    /** Stores `assistant_calls_announce_unknown`. */
    fun setCallsAnnounceUnknown(enabled: Boolean) {
        assistantSettings.setCallsAnnounceUnknown(enabled)
        _uiState.update { it.copy(callsAnnounceUnknown = enabled) }
    }

    /** Stores `assistant_proactive_max_per_drive`, clamped to 1..10. */
    fun setProactiveMaxPerDrive(count: Int) {
        val stored = assistantSettings.setProactiveMaxPerDrive(count)
        _uiState.update { it.copy(proactiveMaxPerDrive = stored) }
    }

    /** Stores `assistant_proactive_gap_min`; values outside its choices store the default 10 min. */
    fun setProactiveGapMin(minutes: Int) {
        val stored = assistantSettings.setProactiveGapMin(minutes)
        _uiState.update { it.copy(proactiveGapMin = stored) }
    }

    /** Stores `assistant_proactive_chime`. */
    fun setProactiveChime(enabled: Boolean) {
        assistantSettings.setProactiveChime(enabled)
        _uiState.update { it.copy(proactiveChime = enabled) }
    }

    /** Stores `assistant_proactive_briefing`. */
    fun setProactiveBriefing(mode: ProactiveBriefing) {
        assistantSettings.setProactiveBriefing(mode)
        _uiState.update { it.copy(proactiveBriefing = assistantSettings.proactiveBriefing()) }
    }

    /** Stores `assistant_proactive_briefing_when`. */
    fun setProactiveBriefingWhen(mode: BriefingWhen) {
        assistantSettings.setProactiveBriefingWhen(mode)
        _uiState.update { it.copy(proactiveBriefingWhen = assistantSettings.proactiveBriefingWhen()) }
    }

    /** Adds or removes [item] in `assistant_proactive_briefing_items`. */
    fun toggleProactiveBriefingItem(item: BriefingItem) {
        val current = assistantSettings.proactiveBriefingItems()
        val next = if (item in current) current - item else current + item
        assistantSettings.setProactiveBriefingItems(next)
        _uiState.update { it.copy(proactiveBriefingItems = assistantSettings.proactiveBriefingItems()) }
    }

    /** Stores `assistant_proactive_leave`. */
    fun setProactiveLeave(enabled: Boolean) {
        assistantSettings.setProactiveLeave(enabled)
        _uiState.update { it.copy(proactiveLeave = enabled) }
    }

    /** Stores `assistant_proactive_leave_lead_min`; values outside its choices store the default 10 min. */
    fun setProactiveLeaveLeadMin(minutes: Int) {
        val stored = assistantSettings.setProactiveLeaveLeadMin(minutes)
        _uiState.update { it.copy(proactiveLeaveLeadMin = stored) }
    }

    /** Stores `assistant_proactive_late`. */
    fun setProactiveLate(enabled: Boolean) {
        assistantSettings.setProactiveLate(enabled)
        _uiState.update { it.copy(proactiveLate = enabled) }
    }

    /** Stores `assistant_proactive_late_min`; values outside its choices store the default 5 min. */
    fun setProactiveLateMin(minutes: Int) {
        val stored = assistantSettings.setProactiveLateMin(minutes)
        _uiState.update { it.copy(proactiveLateMin = stored) }
    }

    /** Stores `assistant_proactive_break`. */
    fun setProactiveBreak(enabled: Boolean) {
        assistantSettings.setProactiveBreak(enabled)
        _uiState.update { it.copy(proactiveBreak = enabled) }
    }

    /** Stores `assistant_proactive_break_hours`; values outside its choices store the default 2 h. */
    fun setProactiveBreakHours(hours: Float) {
        val stored = assistantSettings.setProactiveBreakHours(hours)
        _uiState.update { it.copy(proactiveBreakHours = stored) }
    }

    /** Stores `assistant_proactive_closing`. */
    fun setProactiveClosing(enabled: Boolean) {
        assistantSettings.setProactiveClosing(enabled)
        _uiState.update { it.copy(proactiveClosing = enabled) }
    }

    /** Stores `assistant_proactive_weather`. */
    fun setProactiveWeather(enabled: Boolean) {
        assistantSettings.setProactiveWeather(enabled)
        _uiState.update { it.copy(proactiveWeather = enabled) }
    }

    /** Stores `assistant_proactive_arrival_summary`. */
    fun setProactiveArrivalSummary(enabled: Boolean) {
        assistantSettings.setProactiveArrivalSummary(enabled)
        _uiState.update { it.copy(proactiveArrivalSummary = enabled) }
    }

    // --- Split screen: steering key ---

    /** Rules for the split key's occupancy and conflict checks, read when its learn dialog opens. */
    suspend fun automationRulesSnapshot(): List<RuleEntity> = ruleDao.getAllList()

    /**
     * Saves the split key with [companions] (other codes of the same press, always replacing the
     * stored ones); [disableRuleIds] are the split rules on it the user chose to turn off.
     */
    fun saveSplitKey(keyCode: Int, companions: Set<Int>, disableRuleIds: List<Long>) {
        splitPreferences.setSteeringKeyCode(keyCode)
        splitPreferences.setSteeringKeyCompanions(companions)
        Log.i(TAG, "split key=$keyCode companions=${voiceCompanionsToCsv(companions).ifEmpty { "-" }} " +
            "rules_off=$disableRuleIds")
        if (disableRuleIds.isNotEmpty()) {
            viewModelScope.launch { disableRuleIds.forEach { ruleDao.setEnabled(it, false) } }
        }
    }

    fun clearSplitKey() {
        splitPreferences.setSteeringKeyCode(0)
        splitPreferences.setSteeringKeyCompanions(emptySet())
        Log.i(TAG, "split key cleared")
    }

    // --- TTS (offline synthesis of agent replies) ---

    /**
     * Toggle offline TTS for agent replies. Persists via SettingsRepository (Room)
     * and mirrors into SharedPreferences("voice") under the same key, same pattern
     * as setVoiceEnabled, so VoiceGate.ttsEnabled() can read it without querying Room.
     */
    override fun setTtsEnabled(enabled: Boolean) {
        _uiState.update { it.copy(ttsEnabled = enabled) }
        viewModelScope.launch {
            settingsRepository.setTtsEnabled(enabled)
            appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .edit().putBoolean(SettingsRepository.KEY_TTS_ENABLED, enabled).apply()
        }
    }

    /**
     * Switches the voice used for offline TTS. Persists into SharedPreferences("voice")
     * under "tts_voice", same access pattern as setTtsEnabled/KEY_TTS_ENABLED, so
     * SherpaTtsEngine's selectedVoice() can read it without querying Room. Download state
     * is tracked per voice (see downloadTtsVoice/deleteTtsVoice), so switching voices no
     * longer needs to cancel or reset anything here.
     */
    fun setTtsVoice(voiceId: String) {
        _uiState.update { it.copy(ttsVoice = voiceId) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString("tts_voice", voiceId).apply()
        ttsEngine.reload()
    }

    /**
     * Settings voice picker action: selects [voiceId] and switches to offline TTS if already
     * downloaded; otherwise starts downloading it while keeping the current active voice.
     */
    fun chooseOfflineVoice(voiceId: String) {
        if (voiceId in _uiState.value.ttsReadyVoices) {
            setTtsVoice(voiceId)
            setTtsSource(TtsRouter.OFFLINE)
        } else {
            downloadTtsVoice(voiceId)
        }
    }

    /** Downloads the model for [voiceId]. Voices sharing a modelDirId (artem/alena) become
     *  ready together, since they share the same on-disk download. */
    fun downloadTtsVoice(voiceId: String) = voiceModelDownloads.downloadTts(voiceId)

    /** Deletes the on-disk model for [voiceId]. Clears readiness for every voice sharing
     *  its modelDirId (artem/alena), since the delete removes their shared download. */
    fun deleteTtsVoice(voiceId: String) = voiceModelDownloads.deleteTts(voiceId)

    /** Speed slider (0.7-1.4). Reloads the engine so the new rate takes effect immediately. */
    fun setTtsRate(rate: Float) {
        _uiState.update { it.copy(ttsRate = rate) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putFloat("tts_rate", rate).apply()
        ttsEngine.reload()
    }

    /** Intonation liveliness slider (0-100%). Baked into the engine config at creation,
     *  so it requires a reload to take effect. */
    fun setTtsLiveliness(value: Int) {
        _uiState.update { it.copy(ttsLiveliness = value) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putInt("tts_liveliness", value).apply()
        ttsEngine.reload()
    }

    /** Assistant volume slider (0..100%). Reloads so the next created track gets the new gain. */
    fun setAssistantVolume(percent: Int) {
        val clamped = VoiceAudioPrefs.clampVolumePercent(percent)
        _uiState.update { it.copy(assistantVolume = clamped) }
        appContext.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, clamped).apply()
        ttsEngine.reload()
    }

    /** Output channel selector; takes effect on the next track after the engine reload. */
    fun setAssistantOutputRoute(route: AssistantOutputRoute) {
        _uiState.update { it.copy(assistantOutputRoute = route) }
        appContext.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE, route.prefValue).apply()
        ttsEngine.reload()
    }

    /** Media action applied while the assistant is listening; the coordinator observes prefs. */
    fun setMediaOnListen(action: MediaAction) {
        _uiState.update { it.copy(mediaOnListen = action) }
        appContext.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN, action.prefValue).apply()
    }

    /** Media action applied while the assistant is speaking; the coordinator observes prefs. */
    fun setMediaOnSpeak(action: MediaAction) {
        _uiState.update { it.copy(mediaOnSpeak = action) }
        appContext.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(VoiceAudioPrefs.KEY_MEDIA_ON_SPEAK, action.prefValue).apply()
    }

    /** Reloads the engine against the current voice/rate/liveliness and speaks a sample
     *  line through the LOCAL offline engine, so the preview always demonstrates the local
     *  voice regardless of which online source is currently selected. */
    fun previewVoice() {
        val language = VoiceLanguage.fromCode(_uiState.value.voiceLanguage)
        ttsEngine.reload()
        ttsEngine.speakOffline(VoiceOverlayText.voicePreviewSample(language))
    }

    /**
     * Plays the recorded sample for the offline voice [voiceId]. When the voice is already
     * downloaded, selects it and switches TTS to offline; otherwise plays the sample only without
     * changing preferences or starting a download. A downloaded voice with no packaged sample
     * (the Dutch voices) still previews through the engine, so the listen button is not silent
     * once that voice is installed.
     */
    fun listenOfflineVoice(voiceId: String) {
        val downloaded = voiceId in _uiState.value.ttsReadyVoices
        if (downloaded) {
            setTtsVoice(voiceId)
            setTtsSource(TtsRouter.OFFLINE)
        }
        val language = VoiceLanguage.fromCode(_uiState.value.voiceLanguage)
        val played = voiceSamples.play(TtsRouter.OFFLINE, voiceId, language)
        if (!played && downloaded && _uiState.value.ttsVoice == voiceId) {
            ttsEngine.reload()
            ttsEngine.speakOffline(language.previewPhrase)
        }
    }

    /**
     * Selects a specific online voice ([voiceId]) for [source] (Gemini, Seed, Chirp 3: HD or
     * ElevenLabs), persists it under the voice's own gender key in SharedPreferences("voice"), and
     * activates [source] as tts_source.
     */
    fun selectOnlineVoice(source: String, voiceId: String) {
        val voice = OnlineVoiceCatalog.findById(source, voiceId)
        if (voice == null) {
            Log.w("SettingsViewModel", "selectOnlineVoice: unknown voice id=$voiceId for source=$source")
            return
        }
        val key = OnlineVoiceCatalog.prefKey(source, voice.gender)
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString(key, voice.id).apply()
        _uiState.update { it.copy(onlineVoiceSelection = it.onlineVoiceSelection + (key to voice.id)) }
        setTtsSource(source)
        Log.d("SettingsViewModel", "selectOnlineVoice: source=$source gender=${voice.gender} id=${voice.id}")
    }

    /**
     * Selects an online TTS source (and optional [voiceId]) and plays its preview if accepted:
     * for Russian, Gemini and Seed play packaged samples while MiniMax, Chirp 3: HD and ElevenLabs
     * synthesize live; for other languages, supported sources synthesize
     * [VoiceLanguage.previewPhrase] live when their key is configured.
     */
    fun listenOnlineVoice(source: String, voiceId: String? = null) {
        val state = _uiState.value
        val language = VoiceLanguage.fromCode(state.voiceLanguage)
        if (language == VoiceLanguage.RU) {
            listenOnlineVoiceRu(source, voiceId)
            return
        }
        if (!OnlineVoiceCatalog.supports(source, language)) return
        if (source in OnlineVoiceCatalog.SELECTABLE_SOURCES && !previewCloudKeySet(source, state)) return
        if (voiceId != null) {
            val voice = OnlineVoiceCatalog.findById(source, voiceId)
            if (voice == null || !voice.speaks(language)) {
                Log.w(TAG, "listenOnlineVoice: unsupported voice id=$voiceId for source=$source lang=${language.code}")
                return
            }
            selectOnlineVoice(source, voiceId)
        } else {
            val gender = if (state.agentGender == "f") TtsGender.FEMALE else TtsGender.MALE
            if (OnlineVoiceCatalog.voices(source, gender, language).isEmpty()) return
            setTtsSource(source)
        }
        if (_uiState.value.ttsSource != source) return
        // Streaming-capable backends play the preview clause by clause, like agent replies.
        ttsEngine.speakPreview(language.previewPhrase)
    }

    // Gemini speaks through either cloud key (OpenRouter, or Google AI Studio direct);
    // Seed rides OpenRouter only; Chirp 3: HD needs the Google key; ElevenLabs needs its own key.
    private fun previewCloudKeySet(source: String, state: SettingsUiState): Boolean = when (source) {
        OnlineVoiceCatalog.ELEVENLABS -> state.elevenLabsKeySet
        OnlineVoiceCatalog.GEMINI -> state.openRouterApiKey.isNotBlank() || state.googleApiKey.isNotBlank()
        OnlineVoiceCatalog.CHIRP -> state.googleApiKey.isNotBlank()
        else -> state.openRouterApiKey.isNotBlank()
    }

    private fun listenOnlineVoiceRu(source: String, voiceId: String?) {
        if (!onlineVoiceKeyReady(source)) return
        if (voiceId != null) {
            if (OnlineVoiceCatalog.findById(source, voiceId) == null) {
                Log.w(TAG, "listenOnlineVoice: unknown voice id=$voiceId for source=$source")
                return
            }
            selectOnlineVoice(source, voiceId)
        } else {
            setTtsSource(source)
        }
        if (_uiState.value.ttsSource != source) return
        // ElevenLabs ships no packaged samples, so it synthesizes live like MiniMax; Chirp 3: HD
        // has no packaged samples either and always synthesizes from the Google key.
        if (source in OnlineVoiceCatalog.SELECTABLE_SOURCES &&
            source != OnlineVoiceCatalog.ELEVENLABS &&
            source != OnlineVoiceCatalog.CHIRP
        ) {
            val targetVoiceId = voiceId ?: run {
                val gender = if (_uiState.value.agentGender == "f") TtsGender.FEMALE else TtsGender.MALE
                val stored = _uiState.value.onlineVoiceSelection[OnlineVoiceCatalog.prefKey(source, gender)]
                OnlineVoiceCatalog.resolve(source, gender, stored).id
            }
            voiceSamples.play(source, targetVoiceId, VoiceLanguage.RU)
        } else {
            ttsEngine.speakPreview(VoiceOverlayText.voicePreviewSample(VoiceLanguage.RU))
        }
    }

    // --- Wave N: online TTS source (Gemini and Seed via OpenRouter, MiniMax, ElevenLabs) ---

    /**
     * Switches which voice renders agent replies: "offline" (the local voice list) or an
     * online backend id ("gemini"/"seed"/"chirp"/"minimax"/"elevenlabs"). Persists into SharedPreferences("voice")
     * under "tts_source", the same access pattern as setTtsVoice/setTtsRate -- TtsRouter
     * (VoiceModule.provideTtsEngine) reads it directly with no Room round-trip and no reload,
     * since it re-checks the source on every speak() call. Selecting "minimax" or "elevenlabs"
     * while its key is unset is rejected here too, mirroring the disabled row in the UI, and a
     * hidden provider (currently "chirp") is always rejected. Selecting "offline" loads the local
     * model in the background, which the start with an online voice skipped.
     */
    fun setTtsSource(source: String) {
        if (visibleTtsSource(source) != source) return
        if (!onlineVoiceKeyReady(source)) return
        _uiState.update { it.copy(ttsSource = source) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString("tts_source", source).apply()
        prewarmSelectedOnlineSource()
        if (source == TtsRouter.OFFLINE) ttsEngine.warmUp()
    }

    /**
     * Warms the connection of the persisted online TTS source so the first preview skips DNS+TLS.
     * No-op while the offline voice is selected. Reads the persisted source rather than the UI
     * state, which still holds the default until the settings load finished.
     */
    fun prewarmSelectedOnlineSource() {
        val source = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .getString("tts_source", null) ?: return
        if (!OnlineProviderCatalog.isOnline(source)) return
        ttsEngine.prewarmNetwork(source)
    }

    /** True when [source]'s own key (or Google key for Chirp) is set; other sources have no key gate. */
    private fun onlineVoiceKeyReady(source: String): Boolean = when (source) {
        OnlineProviderCatalog.MINIMAX -> _uiState.value.minimaxKeySet
        OnlineVoiceCatalog.ELEVENLABS -> _uiState.value.elevenLabsKeySet
        OnlineVoiceCatalog.CHIRP -> _uiState.value.googleApiKey.isNotBlank()
        else -> true
    }

    /** Persists the MiniMax transport ("official"/"fal"/"replicate") read by MiniMaxTtsBackend. */
    fun setMinimaxProvider(provider: String) {
        _uiState.update { it.copy(minimaxProvider = provider) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, provider)
        }
    }

    /**
     * Persists the MiniMax API key. The raw value never enters [SettingsUiState] -- only
     * [SettingsUiState.minimaxKeySet] does, so the Settings screen can never echo it back.
     * Clearing the key while it's the active tts_source falls back to offline via
     * [setTtsSource], since a selected-but-disabled MiniMax row would otherwise be stuck.
     */
    fun setMinimaxKey(key: String) {
        val trimmed = key.trim()
        _uiState.update { it.copy(minimaxKeySet = trimmed.isNotBlank()) }
        if (trimmed.isBlank() && _uiState.value.ttsSource == OnlineProviderCatalog.MINIMAX) {
            setTtsSource(TtsRouter.OFFLINE)
        }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_MINIMAX_TTS_KEY, trimmed)
        }
    }

    /**
     * Persists the ElevenLabs API key. The raw value never enters [SettingsUiState] -- only
     * [SettingsUiState.elevenLabsKeySet] does, so the Settings screen can never echo it back.
     * Clearing the key while it's the active tts_source falls back to offline via
     * [setTtsSource], since a selected-but-disabled ElevenLabs row would otherwise be stuck.
     */
    fun setElevenLabsKey(key: String) {
        val trimmed = key.trim()
        _uiState.update { it.copy(elevenLabsKeySet = trimmed.isNotBlank()) }
        if (trimmed.isBlank() && _uiState.value.ttsSource == OnlineVoiceCatalog.ELEVENLABS) {
            setTtsSource(TtsRouter.OFFLINE)
        }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_ELEVENLABS_API_KEY, trimmed)
        }
    }

    /**
     * Persists the selected model of a streaming online TTS provider ([OnlineProviderCatalog.GEMINI]
     * or [OnlineProviderCatalog.ELEVENLABS]) into SharedPreferences("voice") under
     * [OnlineProviderCatalog.modelPref], the same file the backends in VoiceModule read on every
     * speak() call, so no reload is needed. An unknown id resolves to the catalog default.
     */
    fun setOnlineTtsModel(providerId: String, modelId: String) {
        val resolved = OnlineProviderCatalog.resolveModel(providerId, modelId)
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString(OnlineProviderCatalog.modelPref(providerId), resolved).apply()
        _uiState.update { it.copy(onlineTtsModels = it.onlineTtsModels + (providerId to resolved)) }
    }

    // --- Speech recognition (offline/online STT model selection) ---

    fun downloadAsrModel(spec: AsrModelSpec) = voiceModelDownloads.downloadAsr(spec)

    /** Deletes an installed offline STT model; refused while any language selects it. */
    fun deleteAsrModel(spec: AsrModelSpec) = voiceModelDownloads.deleteAsr(spec)

    fun downloadVad() = voiceModelDownloads.downloadVad()

    // --- Voice agent (hidden) ---

    override fun setAgentEnabled(enabled: Boolean) {
        if (!enabled && _uiState.value.agentLocked) return
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().remove(PREF_AGENT_ON_FOR_LANGUAGE).apply()
        _uiState.update { it.copy(agentEnabled = enabled) }
        viewModelScope.launch { settingsRepository.setAgentEnabled(enabled) }
    }

    /**
     * Persists the agent's wake/display name into SharedPreferences("voice") under
     * "agent_name", same access pattern as setTtsEnabled/setTtsVoice, so
     * VoiceModule.provideAgentIdentity() can read it without querying Room.
     */
    fun setAgentName(name: String) {
        _uiState.update { it.copy(agentName = name) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString("agent_name", name).apply()
    }

    /**
     * Switches the agent's persona (spoken-reply style). Persists into
     * SharedPreferences("voice") under "agent_persona", same access pattern as
     * setAgentName, so VoiceModule.provideAgentIdentity() can read it without querying Room.
     */
    fun setAgentPersona(id: String) {
        _uiState.update { it.copy(agentPersona = id) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString("agent_persona", id).apply()
    }

    /** Re-reads persona and seasonal unlock state when returning to Assistant settings after Year-in-Review. */
    fun refreshVoicePersonaState() {
        val voicePrefs = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val persona = voicePrefs.getString("agent_persona", null) ?: AgentPersona.NAVIGATOR.id
        val unlocked = com.bydmate.app.voice.SeasonalPersonaUnlock.isUnlocked(appContext)
        _uiState.update { it.copy(agentPersona = persona, seasonalPersonasUnlocked = unlocked) }
    }

    /**
     * Picks the map app the navigate action opens (#190, #200): Google Maps is the default and
     * other installed navigators (Yandex, DGIS, Maps, Waze) stay selectable; unknown values
     * normalize to Google. Persisted in the same SharedPreferences("voice") file as the other
     * agent settings, which is where [com.bydmate.app.data.automation.ActionDispatcher] reads it
     * on every route.
     */
    fun setRouteNavigator(value: String) {
        val normalized = com.bydmate.app.data.automation.RouteNavigatorUris.normalize(value)
        _uiState.update { it.copy(routeNavigator = normalized) }
        appContext.getSharedPreferences(
            com.bydmate.app.data.automation.RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE
        ).edit()
            .putString(com.bydmate.app.data.automation.RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, normalized)
            .apply()
    }

    /**
     * Picks the Google Maps multi-stop strategy (D2.0): `legs` lets Maps guide one stop at a
     * time and start the next leg automatically; `native` opens the multi-stop preview and
     * presses Maps' Start button. Persisted in the `voice` prefs through [AssistantSettings];
     * the route planner reads it on the next launch.
     */
    fun setGoogleMultistopMode(mode: GoogleMultistopMode) {
        assistantSettings.setGoogleMultistopMode(mode)
        _uiState.update { it.copy(googleMultistopMode = mode) }
    }

    /** `auto` | `osm` | `google` | `brave`; "auto" is stored blank, matching the resolver's contract. */
    fun setPoiSource(value: String) {
        val normalized = normalizePoiSource(value)
        _uiState.update { it.copy(poiSource = normalized) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_POI_SOURCE, normalized)
        }
    }

    private fun normalizePoiSource(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        POI_SOURCE_OSM -> POI_SOURCE_OSM
        POI_SOURCE_GOOGLE -> POI_SOURCE_GOOGLE
        POI_SOURCE_BRAVE, POI_SOURCE_BRAVE_ALIAS -> POI_SOURCE_BRAVE
        else -> ""
    }

    /** Maps Platform key for Places/Routes; trimmed so a pasted trailing space cannot break auth. */
    fun setGoogleMapsApiKey(value: String) {
        _uiState.update { it.copy(googleMapsApiKey = value) }
        viewModelScope.launch {
            settingsRepository.setString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, value.trim())
        }
    }

    /**
     * Switches the voice-assistant language, persists it to SharedPreferences("voice"), and
     * reconciles the offline voice and TTS source so the active voice can speak the new language.
     */
    override fun setVoiceLanguage(code: String) {
        val agentToPersist = applyVoiceLanguageCore(code)
        if (agentToPersist != null) {
            viewModelScope.launch { settingsRepository.setAgentEnabled(agentToPersist) }
        }
    }

    private suspend fun applyVoiceLanguageFromPreset(code: String) {
        val agentToPersist = applyVoiceLanguageCore(code)
        if (agentToPersist != null) {
            settingsRepository.setAgentEnabled(agentToPersist)
        }
    }

    private fun applyVoiceLanguageCore(code: String): Boolean? {
        val target = VoiceLanguage.fromCode(code)
        val previous = VoiceLanguage.fromCode(_uiState.value.voiceLanguage)
        val prefs = appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
        prefs.edit().putString(VoiceLanguage.PREF_KEY, target.code).apply()
        val turningOnForLanguage = !target.offline && !_uiState.value.agentEnabled
        val turningOffAfterLanguage = target.offline && prefs.getBoolean(PREF_AGENT_ON_FOR_LANGUAGE, false)
        if (target == previous) {
            if (!turningOnForLanguage) return null
            _uiState.update { it.copy(agentEnabled = true) }
            prefs.edit().putBoolean(PREF_AGENT_ON_FOR_LANGUAGE, true).apply()
            return true
        }
        _uiState.update {
            it.copy(
                voiceLanguage = target.code,
                sttOfflineChoice = assistantSettings.sttOfflineChoice(target),
                sttLockedSpecIds = lockedSttSpecIds(it.asrReady),
            )
        }
        val agentToPersist = when {
            turningOnForLanguage -> {
                _uiState.update { it.copy(agentEnabled = true) }
                prefs.edit().putBoolean(PREF_AGENT_ON_FOR_LANGUAGE, true).apply()
                true
            }
            turningOffAfterLanguage && !_uiState.value.agentLocked -> {
                prefs.edit().remove(PREF_AGENT_ON_FOR_LANGUAGE).apply()
                _uiState.update { it.copy(agentEnabled = false) }
                false
            }
            else -> null
        }
        reconcileVoiceForLanguage(target)
        viewModelScope.launch(ioDispatcher) { runCatching { continuousAsr.warmUp() } }
        return agentToPersist
    }

    private fun reconcileVoiceForLanguage(language: VoiceLanguage) {
        val state = _uiState.value
        val gender = if (state.agentGender == "f") TtsGender.FEMALE else TtsGender.MALE
        val currentVoice = TtsVoiceCatalog.byId(state.ttsVoice)
        val (nextVoice, nextSource) = AndroidSetupPresetRuntime.resolveVoiceForLanguage(
            target = language,
            gender = gender,
            currentVoice = currentVoice,
            currentSource = state.ttsSource,
            readyVoices = state.ttsReadyVoices,
            hasCloudKey = state.openRouterApiKey.isNotBlank() || state.googleApiKey.isNotBlank(),
        )
        if (nextVoice.id != currentVoice.id) {
            setTtsVoice(nextVoice.id)
        }
        if (nextSource != state.ttsSource) {
            setTtsSource(nextSource)
        }
    }

    /**
     * Switches the agent's gender ("m"/"f"). Persists into SharedPreferences("voice")
     * under "agent_gender", same access pattern as setAgentPersona. If the currently
     * selected TTS voice doesn't match the new gender, switches it to its counterpart
     * for the active voice language.
     */
    fun setAgentGender(gender: String) {
        _uiState.update { it.copy(agentGender = gender) }
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString("agent_gender", gender).apply()
        val wantGender = if (gender == "f") TtsGender.FEMALE else TtsGender.MALE
        val currentVoice = TtsVoiceCatalog.byId(_uiState.value.ttsVoice)
        if (currentVoice.gender != wantGender) {
            val language = VoiceLanguage.fromCode(_uiState.value.voiceLanguage)
            setTtsVoice(TtsVoiceCatalog.counterpart(currentVoice, language).id)
        }
    }

    // --- Settings → Assistant → Memory (MemoryStore v3, Section 4.12) ---

    private var memoryAddressSearchJob: Job? = null
    private var memoryPlaceSaveJob: Job? = null
    private var nameContactsJob: Job? = null
    private var memoryPlaceSaveSession = 0L

    /**
     * Re-reads the MemoryStore v3 snapshot and the memory settings. The agent can change memory
     * while Settings is closed, so the Memory page calls this on entry; an in-flight address
     * lookup and an in-flight place save are cancelled, and the last place-save outcome is
     * dropped with it.
     */
    fun refreshMemory() {
        memoryAddressSearchJob?.cancel()
        memoryAddressSearchJob = null
        memoryPlaceSaveJob?.cancel()
        memoryPlaceSaveJob = null
        _uiState.update { it.copy(memory = storedMemoryState(MemoryUiState())) }
    }

    /** Stores `assistant_proactive_memory`; the change applies from the next conversation (AV-15). */
    fun setMemoryProactive(enabled: Boolean) {
        assistantSettings.setProactiveMemory(enabled)
        updateMemoryState()
    }

    /**
     * Stores the fact limit `agent_memory_max_facts`. Returns false and stores nothing when
     * [limit] is outside [AssistantSettings.MIN_MEMORY_MAX_FACTS]..[AssistantSettings.MAX_MEMORY_MAX_FACTS].
     * A lower limit is accepted: existing facts above it stay and only new facts are blocked.
     */
    fun setMemoryMaxFacts(limit: Int): Boolean {
        if (limit !in AssistantSettings.MIN_MEMORY_MAX_FACTS..AssistantSettings.MAX_MEMORY_MAX_FACTS) {
            return false
        }
        assistantSettings.setMemoryMaxFacts(limit)
        updateMemoryState()
        return true
    }

    /**
     * Adds a fact from the Memory page and returns the store outcome. [MemoryService] emits the
     * `memory_changed` event so the next live turn sees the change.
     */
    fun addMemoryFact(text: String, topic: MemoryTopic): RememberOutcome {
        val outcome = memoryService.settingsAddFact(text, topic)
        updateMemoryState()
        return outcome
    }

    /**
     * Updates the fact [id] from the Memory page, keeping its recorded source; a null [topic]
     * keeps the stored topic. Returns the store outcome.
     */
    fun updateMemoryFact(id: String, text: String, topic: MemoryTopic?): RememberOutcome {
        val outcome = memoryService.settingsUpdateFact(id, text, topic)
        updateMemoryState()
        return outcome
    }

    /** Deletes the fact or name [id] from the Memory page. */
    fun deleteMemoryFact(id: String) {
        memoryService.settingsDeleteFact(id)
        updateMemoryState()
    }

    /** Saves a name and its misheard forms from the Memory page; a null [id] adds a new name. */
    fun saveMemoryName(id: String?, name: String, heard: List<String>): RememberOutcome {
        val outcome = memoryService.settingsSaveName(id, name, heard)
        updateMemoryState()
        return outcome
    }

    /** Looks up contacts named like [query] for the name dialog. */
    fun searchNameContacts(query: String) {
        clearNameContacts()
        val port = contacts ?: return
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        setNameContacts(NameContactsState.Searching)
        nameContactsJob = viewModelScope.launch {
            val deadlineMs = System.currentTimeMillis() + NAME_CONTACTS_TIMEOUT_MS
            val outcome = port.search(trimmed, NAME_CONTACTS_LIMIT, deadlineMs)
            setNameContacts(
                when (outcome) {
                    is ContactSearchOutcome.Matches ->
                        NameContactsState.Found(outcome.matches.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct())
                    is ContactSearchOutcome.Failure, ContactSearchOutcome.Loading -> NameContactsState.Unavailable
                },
            )
        }
    }

    /** Drops the name dialog's contact lookup and cancels one in flight. */
    fun clearNameContacts() {
        nameContactsJob?.cancel()
        nameContactsJob = null
        setNameContacts(NameContactsState.Idle)
    }

    private fun setNameContacts(value: NameContactsState) {
        _uiState.update { it.copy(memory = it.memory.copy(nameContacts = value)) }
    }

    /** Stores the comfort preference [preference] from the Memory page; returns the store outcome. */
    fun setMemoryComfort(preference: ComfortPreference, text: String): RememberOutcome {
        val outcome = memoryService.settingsSetComfort(preference, text)
        updateMemoryState()
        return outcome
    }

    /** Clears the comfort preference [preference]. */
    fun clearMemoryComfort(preference: ComfortPreference) {
        memoryService.settingsClearComfort(preference)
        updateMemoryState()
    }

    /** Clears the place slot [label]; a linked saved Place stays untouched for automations. */
    fun clearMemoryPlace(label: String) {
        memoryService.settingsClearPlaceSlot(label)
        updateMemoryState()
    }

    /**
     * Looks up address candidates for [query] through [SavedPlacesService] for the place dialog.
     * The outcome lands in [MemoryUiState.addressCandidates] or [MemoryUiState.addressFailed];
     * a blank query only clears the previous result.
     */
    fun searchMemoryAddress(query: String) {
        val trimmed = query.trim()
        memoryAddressSearchJob?.cancel()
        memoryAddressSearchJob = null
        if (trimmed.isEmpty()) {
            clearMemoryAddressSearch()
            return
        }
        _uiState.update { state ->
            state.copy(
                memory = state.memory.copy(
                    addressQuery = trimmed,
                    addressSearching = true,
                    addressCandidates = emptyList(),
                    addressFailed = false,
                ),
            )
        }
        memoryAddressSearchJob = viewModelScope.launch {
            val outcome = savedPlacesService.lookupAddress(trimmed)
            _uiState.update { state ->
                // A stale answer from an older query must not replace the current dialog's result.
                if (state.memory.addressQuery != trimmed) return@update state
                state.copy(
                    memory = state.memory.copy(
                        addressCandidates = (outcome as? AddressLookupOutcome.Candidates)?.candidates.orEmpty(),
                        addressSearching = false,
                        addressFailed = outcome is AddressLookupOutcome.Failure,
                    ),
                )
            }
        }
    }

    /** Drops the address lookup result and cancels an in-flight lookup. */
    fun clearMemoryAddressSearch() {
        memoryAddressSearchJob?.cancel()
        memoryAddressSearchJob = null
        _uiState.update { state ->
            state.copy(
                memory = state.memory.copy(
                    addressQuery = null,
                    addressSearching = false,
                    addressCandidates = emptyList(),
                    addressFailed = false,
                ),
            )
        }
    }

    /**
     * Opens a place-dialog session: cancels a save left in flight by a previous dialog, resets
     * [MemoryUiState.placeSaveState] to IDLE and returns the new session token.
     *
     * The dialog stores the token for its lifetime and passes it to [saveMemoryPlace]; it only
     * reacts to a [MemoryUiState.placeSaveState] carrying the same token, so a late outcome from
     * an earlier dialog cannot close or mark this one.
     */
    fun beginMemoryPlaceSession(): Long {
        memoryPlaceSaveJob?.cancel()
        memoryPlaceSaveJob = null
        memoryPlaceSaveSession += 1
        val session = memoryPlaceSaveSession
        _uiState.update {
            it.copy(
                memory = it.memory.copy(
                    placeSaveState = MemoryPlaceSaveState.IDLE,
                    placeSaveSession = session,
                ),
            )
        }
        return session
    }

    /**
     * Saves a place slot from the place dialog through [MemoryService]: coordinates are linked
     * to a saved Place and the `memory_changed` event is emitted. Progress lands in
     * [MemoryUiState.placeSaveState] under [session] (see [beginMemoryPlaceSession]).
     *
     * [coordPrecision] names the source of the coordinates: `EXACT` for a live fix or map pick,
     * `HOUSE` for a house-level geocode match, or a geocode candidate's precision name (for
     * example `AREA`); null is a caller that names no source and keeps coordinates-first
     * behaviour. A house-number address from a weaker source is saved as address text only, and
     * only `EXACT`/`HOUSE` are stored on the slot (D3.3).
     *
     * One save runs at a time within a session: a call while another save is in flight, or with
     * a [session] that is not the open dialog's, is ignored.
     */
    @Suppress("LongParameterList") // the dialog's save form plus the coordinate source precision
    fun saveMemoryPlace(
        label: String,
        address: String?,
        lat: Double?,
        lon: Double?,
        session: Long,
        coordPrecision: String? = null,
    ) {
        val memory = _uiState.value.memory
        if (session == 0L || memory.placeSaveSession != session) return
        if (memory.placeSaveState == MemoryPlaceSaveState.SAVING) return
        _uiState.update { it.copy(memory = it.memory.copy(placeSaveState = MemoryPlaceSaveState.SAVING)) }
        val keepCoordinates = keepsSlotCoordinates(address, coordPrecision)
        memoryPlaceSaveJob = viewModelScope.launch {
            val outcome = memoryService.settingsSavePlaceSlot(
                PlaceSlotWrite(
                    label = label,
                    address = address,
                    lat = if (keepCoordinates) lat else null,
                    lon = if (keepCoordinates) lon else null,
                    source = MemoryService.SOURCE_FROM_SETTINGS,
                    coordPrecision = normalizeCoordPrecision(coordPrecision),
                ),
            )
            val placeState = when (outcome) {
                is PlaceSlotSaveOutcome.Saved -> MemoryPlaceSaveState.SAVED
                is PlaceSlotSaveOutcome.MemoryFull -> MemoryPlaceSaveState.MEMORY_FULL
                is PlaceSlotSaveOutcome.Failure -> MemoryPlaceSaveState.FAILED
            }
            _uiState.update { state ->
                // The dialog closed or a newer session opened while the save ran: drop the outcome.
                if (state.memory.placeSaveSession != session) return@update state
                state.copy(memory = storedMemoryState(state.memory).copy(placeSaveState = placeState))
            }
        }
    }

    /**
     * Resets [MemoryUiState.placeSaveState] to IDLE when the place dialog closes and cancels the
     * dialog session's in-flight save, so its outcome can never reach a state the next dialog sees.
     */
    fun resetMemoryPlaceSaveState() {
        memoryPlaceSaveJob?.cancel()
        memoryPlaceSaveJob = null
        _uiState.update { it.copy(memory = it.memory.copy(placeSaveState = MemoryPlaceSaveState.IDLE)) }
    }

    /** "Forget everything": clears places, comfort preferences, facts and the "earlier today" digests. */
    fun forgetAllMemory() {
        memoryService.settingsForgetAll()
        updateMemoryState()
    }

    /**
     * The car's last known position for "use current location": the tracking service's most
     * recent fix when it has one, otherwise the system's last-known GPS or network fix when
     * location permission is granted. Both sources are last-known positions that can be stale
     * (neither is cleared when the signal is lost), so the saved slot is where the car was last
     * seen, not necessarily where it is now. Null when no fix is available.
     */
    fun currentMemoryLocation(): GeoFix? {
        TrackingService.lastLocation.value?.let { return GeoFix(it.latitude, it.longitude) }
        if (!hasLocationPermission()) return null
        val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        for (provider in LAST_LOCATION_PROVIDERS) {
            @Suppress("MissingPermission") // guarded by hasLocationPermission() above; lint cannot see through it
            val location = runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull() ?: continue
            return GeoFix(location.latitude, location.longitude)
        }
        return null
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun updateMemoryState() {
        _uiState.update { it.copy(memory = storedMemoryState(it.memory)) }
    }

    /**
     * Copies the stored MemoryStore v3 values and memory settings into [current], so transient
     * address-lookup and place-save progress survives a refresh of the stored fields.
     */
    private fun storedMemoryState(current: MemoryUiState): MemoryUiState {
        val snapshot = memoryStore.snapshot()
        return current.copy(
            proactive = assistantSettings.proactiveMemory(),
            places = snapshot.places,
            comfort = snapshot.comfort,
            facts = snapshot.facts,
            names = snapshot.names,
            maxFacts = assistantSettings.memoryMaxFacts(),
        )
    }

    /**
     * Runs a canned prompt through the REAL assistant engine (tools included) so the timing
     * matches actual voice usage, and reports wall time + reply. One in-flight guard: a tap while
     * already running is ignored.
     */
    fun testAgentModel() {
        if (_uiState.value.modelTestRunning) return
        _uiState.update { it.copy(modelTestRunning = true) }
        viewModelScope.launch {
            val modelLabel = llmConnectionResolver.primary()?.model?.ifBlank { "?" } ?: "?"
            val start = SystemClock.elapsedRealtime()
            val output = assistantEngine.startTurn(TurnInput.typed(AGENT_TEST_PROMPT))
            val elapsedSec = (SystemClock.elapsedRealtime() - start) / 1000.0
            val text = when (output.outcome) {
                TurnOutcome.COMPLETED -> {
                    val reply = output.finalReply?.trim().orEmpty()
                    if (reply.isEmpty()) {
                        failureText(output.failure ?: AssistantFailure.EMPTY_REPLY)
                    } else {
                        appStrings.get(R.string.agent_test_model_result, modelLabel, elapsedSec, reply.take(80))
                    }
                }
                TurnOutcome.CANCELLED -> failureText(AssistantFailure.INTERRUPTED)
                TurnOutcome.FAILED -> {
                    val failure = output.failure ?: AssistantFailure.INTERNAL_ERROR
                    if (failure == AssistantFailure.NOT_CONFIGURED || failure == AssistantFailure.DISABLED) {
                        appStrings.get(R.string.agent_test_model_disabled)
                    } else {
                        failureText(failure)
                    }
                }
            }
            _uiState.update { it.copy(modelTestRunning = false, modelTestResult = text) }
        }
    }

    /** The settings error row of a failed model test, phrased in the assistant's voice language. */
    private fun failureText(failure: AssistantFailure): String = appStrings.get(
        R.string.settings_error_with_message,
        VoiceOverlayText.failurePhrase(assistantSettings.voiceLanguage(), failure),
    )

    companion object {
        private const val TAG = "SettingsViewModel"
        /** Default for new users only (decision Andy 2026-09-25): the Lite tier, cheapest and
         *  fastest of the current line, which is what the voice path is tuned for. */
        internal const val DEFAULT_OPENROUTER_MODEL = LlmConnectionResolver.DEFAULT_OPENROUTER_MODEL
        /** Model-facing connection probe: checks the tool round-trip and asks for a one-line reply. */
        private const val AGENT_TEST_PROMPT =
            "Connectivity check. Call the vehicle_status tool and reply in one short sentence: " +
                "what is the battery charge."
        /** Pause after the last edit before the Google direct model id is persisted (ms). */
        private const val GOOGLE_MODEL_SAVE_DEBOUNCE_MS = 400L

        /** Serializes Google model writes across ViewModel instances, including an [onCleared] flush. */
        private val googleModelPersistMutex = Mutex()
        /** `poi_source` values the settings picker can persist; blank means auto. */
        private const val POI_SOURCE_OSM = "osm"
        private const val POI_SOURCE_GOOGLE = "google"
        private const val POI_SOURCE_BRAVE = "brave"
        /** Tool-name spelling accepted from restored or hand-edited prefs; normalized to `brave`. */
        private const val POI_SOURCE_BRAVE_ALIAS = "brave_place_search"
        private const val PREF_AGENT_ON_FOR_LANGUAGE = "agent_on_for_language"
        private const val NAME_CONTACTS_LIMIT = 8

        // A cold Bluetooth phonebook takes longer than a voice turn allows; the dialog can wait.
        private const val NAME_CONTACTS_TIMEOUT_MS = 15_000L
        /** Providers tried for "use current location" when the tracking service has no live fix. */
        private val LAST_LOCATION_PROVIDERS = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        /** Telegram bind code: six digits. */
        private const val BIND_CODE_MIN = 100_000
        private const val BIND_CODE_SPAN = 900_000
        /** Same tag as TelegramReporter: the report's settings changes sit next to its sends. */
        private const val TAG_TG_REPORT = "TgReport"
    }

    fun startLogRecording() {
        viewModelScope.launch {
            // Status for a successful start (and for a stop, including the 2h auto-stop)
            // comes from the recorder state; only failures are reported here.
            when (val result = logRecorder.start { file -> dumpWriter.write(file, viewModelScope) }) {
                is LogRecorder.StartResult.Started, LogRecorder.StartResult.AlreadyRecording -> Unit
                LogRecorder.StartResult.NoStorage -> _uiState.update {
                    it.copy(logSaveStatus = appStrings.get(R.string.settings_log_error_no_fs_access))
                }
                is LogRecorder.StartResult.Failed -> _uiState.update {
                    it.copy(logSaveStatus = appStrings.get(R.string.settings_error_with_message, result.message))
                }
            }
        }
    }

    fun stopLogRecording() {
        viewModelScope.launch { logRecorder.stop() }
    }

    /**
     * Mirrors the recorder state into the UI: a ViewModel created after the app
     * window was closed picks up a recording that is still running, and a stop
     * (manual or the 2h auto-stop) reports the saved file from any instance.
     */
    private fun observeLogRecorder() {
        viewModelScope.launch {
            var first = true
            logRecorder.state.collect { state ->
                _uiState.update {
                    val status = when {
                        state.isRecording -> appStrings.get(
                            R.string.settings_log_recording_started, state.filePath ?: "?"
                        )
                        // A fresh ViewModel must not surface the result of a recording
                        // the user stopped long ago.
                        first -> it.logSaveStatus
                        else -> state.lastStopped?.let { stopped ->
                            appStrings.get(R.string.settings_log_saved, stopped.path, stopped.sizeKb)
                        } ?: it.logSaveStatus
                    }
                    val path = state.lastStopped?.path
                    val sent = logTelegramSender.sentPath.value
                    it.copy(
                        isRecordingLogs = state.isRecording,
                        logSaveStatus = status,
                        lastLogPath = path,
                        lastLogSent = path != null && sent == path,
                    )
                }
                first = false
            }
        }
    }

    /**
     * The upload's status lines, from the button and the automatic path alike (#324). A recording
     * started during the upload owns the status line.
     */
    private fun observeLogSender() {
        viewModelScope.launch {
            logTelegramSender.sending.collect { sending -> _uiState.update { it.copy(logSending = sending) } }
        }
        viewModelScope.launch {
            logTelegramSender.results.collect { status ->
                _uiState.update { if (it.isRecordingLogs) it else it.copy(logSaveStatus = status) }
            }
        }
        viewModelScope.launch {
            logTelegramSender.sentPath.collect { sent ->
                _uiState.update { it.copy(lastLogSent = it.lastLogPath != null && sent == it.lastLogPath) }
            }
        }
    }

    /** The saved-log button: the bound bot (#324), or the system share sheet without one (#380). */
    fun sendLog() {
        val route = com.bydmate.app.diagnostics.logSendRoute(botConfigured = _uiState.value.tgBackupBinding != null)
        Log.i(TAG, "log send: route=$route")
        when (route) {
            com.bydmate.app.diagnostics.LogSendRoute.TELEGRAM -> sendLogToTelegram()
            com.bydmate.app.diagnostics.LogSendRoute.SHARE_SHEET -> shareLog()
        }
    }

    private fun shareLog() {
        val path = _uiState.value.lastLogPath ?: return
        try {
            shareFile(File(path), "text/plain")
        } catch (e: Exception) {
            Log.w(TAG, "log share failed: ${e.javaClass.simpleName}")
            _uiState.update { it.copy(logSaveStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?")) }
        }
    }

    /** Uploads the saved log to the bound bot chat once per tap; the file stays in Download (#324). */
    fun sendLogToTelegram() {
        val path = _uiState.value.lastLogPath ?: return
        if (_uiState.value.logSending) return
        // Set here, not only from the sender: a second tap before the upload starts is a no-op.
        _uiState.update { it.copy(logSending = true) }
        viewModelScope.launch {
            try {
                logTelegramSender.send(File(path))
            } finally {
                _uiState.update { it.copy(logSending = logTelegramSender.sending.value) }
            }
        }
    }

    fun showUpdateDialog() {
        _uiState.update { it.copy(showUpdateDialog = true, updateDialogState = UpdateState.Idle) }
    }

    fun hideUpdateDialog() {
        // Cancel any in-flight download so the progress callback stops re-emitting
        // Downloading (which reopened the dialog) and the finished download no longer
        // fires the system install prompt after the user closed it (issue #23).
        downloadJob?.cancel()
        downloadJob = null
        _uiState.update { it.copy(showUpdateDialog = false, updateDialogState = UpdateState.Idle) }
    }

    fun setAutoCheckUpdates(enabled: Boolean) {
        UpdateChecker.setAutoCheckEnabled(appContext, enabled)
        _uiState.update { it.copy(autoCheckUpdates = enabled) }
    }

    /** Check for app updates on GitHub. */
    fun checkForUpdate() {
        viewModelScope.launch {
            _uiState.update { it.copy(updateDialogState = UpdateState.Checking) }
            try {
                val update = updateChecker.checkForUpdate(appContext, forceCheck = true)
                if (update != null) {
                    _uiState.update {
                        it.copy(
                            updateDialogState = UpdateState.Available(
                                version = update.version,
                                notes = update.releaseNotes ?: ""
                            )
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            updateDialogState = UpdateState.UpToDate
                        )
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        updateDialogState = UpdateState.Error(e.message ?: "Unknown error")
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Config backup / restore
    // -------------------------------------------------------------------------

    /**
     * Save configuration ([R.string.settings_config_save_title], #238): exports [parts] to
     * Download and sends a copy to the bot when it is connected. The choice is remembered for
     * the next save. Errors go to configStatus.
     */
    fun saveConfiguration(parts: Set<BackupPart>) {
        if (parts.isEmpty() || _uiState.value.restoreInProgress || _uiState.value.presetInProgress) return
        _uiState.update { it.copy(manualBackupParts = parts, restoreInProgress = true) }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(configStatus = appStrings.get(R.string.settings_export_in_progress)) }
            try {
                settingsRepository.setManualBackupParts(parts)
                val result = AutoBackupRunner(backupManager, telegramBackupSink, settingsRepository).saveManual(parts)
                val telegram = when {
                    result.sent -> appStrings.get(R.string.settings_config_save_sent)
                    result.sendError != null -> appStrings.get(
                        R.string.settings_config_save_send_failed,
                        telegramErrorText(appStrings.context, result.sendError),
                    )
                    else -> null
                }
                // The share dialog ([R.string.settings_backup_share]) shows the saved file instead of the status line.
                _uiState.update { it.copy(configStatus = null, savedBackup = SavedBackup(result.file, telegram)) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(configStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"))
                }
            } finally {
                _uiState.update { it.copy(restoreInProgress = false) }
            }
        }
    }

    /** Export zips found in the public Download folder, newest first. */
    /** Lists the backups off the main thread (a scan of the whole Download folder), then opens the picker. */
    // Scan behind the picker: repeated taps don't start a second one, and a closed picker
    // must not be reopened by a late result.
    private var restoreScanJob: Job? = null

    // Test seam: tests swap it for a test dispatcher so the restore scan runs on virtual time.
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    fun openRestorePicker() {
        if (_uiState.value.restoreInProgress || _uiState.value.presetInProgress || restoreScanJob?.isActive == true) {
            return
        }
        restoreScanJob = viewModelScope.launch(ioDispatcher) {
            val files = backupManager.listBackups()
            ensureActive()
            _uiState.update { it.copy(restoreCandidates = files) }
        }
    }

    fun closeRestorePicker() {
        restoreScanJob?.cancel()
        _uiState.update { it.copy(restoreCandidates = null) }
    }

    /** A file tapped in the picker: reads the parts its manifest lists, then opens the restore-choice dialog. */
    fun pickRestoreFile(file: File) {
        closeRestorePicker()
        viewModelScope.launch(ioDispatcher) {
            try {
                val parts = backupManager.archiveParts(file)
                _uiState.update { it.copy(restoreChoice = RestoreChoice(file, parts)) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(configStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"))
                }
            }
        }
    }

    fun dismissRestoreChoice() {
        _uiState.update { it.copy(restoreChoice = null) }
    }

    /**
     * Restore [parts] of the app state from a user-picked backup zip.
     * On success the process is immediately restarted so Room re-opens the replaced DB.
     * On failure configStatus is set to the error message.
     */
    fun restoreConfig(file: File, parts: Set<BackupPart>) {
        // One restore at a time: a second one would run over the first one's temp files.
        if (_uiState.value.restoreInProgress || _uiState.value.presetInProgress) return
        restoreScanJob?.cancel()
        _uiState.update { it.copy(restoreChoice = null, restoreInProgress = true) }
        viewModelScope.launch(ioDispatcher) {
            _uiState.update { it.copy(configStatus = appStrings.get(R.string.settings_export_in_progress)) }
            try {
                backupManager.restore(file, parts)
                // The restore replaced the persisted state and closed the database; restartApp
                // starts a fresh process whose BYDMateApp.onCreate runs the startup migrations
                // (memory v3 and the assistant settings keys), so nothing is migrated here.
                restartApp()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(configStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"))
                }
            } finally {
                _uiState.update { it.copy(restoreInProgress = false) }
            }
        }
    }

    /** Share ([R.string.settings_backup_share]) in the dialog after a manual export (#237). */
    fun shareExportedBackup() {
        val file = _uiState.value.savedBackup?.file ?: return
        _uiState.update { it.copy(savedBackup = null) }
        try {
            shareFile(file, "application/zip")
        } catch (e: Exception) {
            _uiState.update {
                it.copy(configStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"))
            }
        }
    }

    fun dismissExportedBackup() {
        _uiState.update { it.copy(savedBackup = null) }
    }

    // -------------------------------------------------------------------------
    // Setup presets (bydmate_setup_*.json)
    // -------------------------------------------------------------------------

    private var presetScanJob: Job? = null
    private var presetPickJob: Job? = null

    // Test seams: tests swap applier/directory so export, scan, preview, and apply stay hermetic.
    internal var presetApplierFactory: (() -> SetupPresetApplier)? = null
    internal var presetDownloadDir: File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    private fun createPresetApplier(): SetupPresetApplier {
        presetApplierFactory?.let { return it() }
        val entryPoint = EntryPointAccessors.fromApplication(appContext, ClusterEntryPoint::class.java)
        return SetupPresetApplier(
            AndroidSetupPresetRuntime(
                context = appContext,
                settingsRepository = settingsRepository,
                localePreferences = localePreferences,
                hudController = entryPoint.hudController(),
                splitPreferences = splitPreferences,
                adbRestoreManager = entryPoint.adbRestoreManager(),
                helperClient = helperClient,
                helperBootstrap = helperBootstrap,
                ttsEngine = ttsEngine,
                readyTtsVoicesProvider = { _uiState.value.ttsReadyVoices },
                onAppLanguageChanged = { lang -> _appLanguage.value = lang },
                onFontScaleChanged = { scale -> _fontScale.value = scale },
                onVoiceLanguageChanged = { code -> applyVoiceLanguageFromPreset(code) },
                onAgentGenderChanged = { gender -> setAgentGender(gender) },
            ),
        )
    }

    fun saveSetupPreset(name: String) {
        if (_uiState.value.presetInProgress || _uiState.value.restoreInProgress) return
        _uiState.update { it.copy(presetInProgress = true, presetStatus = null) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val preset = createPresetApplier().exportCurrent(name.trim())
                val file = SetupPresetFiles.writeTo(presetDownloadDir, preset, getVersion())
                _uiState.update { it.copy(savedPresetFile = file, presetInProgress = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        presetStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"),
                        presetInProgress = false,
                    )
                }
            }
        }
    }

    fun shareExportedPreset() {
        val file = _uiState.value.savedPresetFile ?: return
        _uiState.update { it.copy(savedPresetFile = null) }
        try {
            shareFile(file, "application/json")
        } catch (e: Exception) {
            _uiState.update {
                it.copy(presetStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"))
            }
        }
    }

    fun dismissExportedPreset() {
        _uiState.update { it.copy(savedPresetFile = null) }
    }

    fun openPresetPicker() {
        if (_uiState.value.presetInProgress || _uiState.value.restoreInProgress || presetScanJob?.isActive == true) {
            return
        }
        presetScanJob = viewModelScope.launch(ioDispatcher) {
            val files = SetupPresetFiles.listPresetFiles(presetDownloadDir)
            ensureActive()
            _uiState.update { it.copy(presetCandidates = files, presetPickError = null) }
        }
    }

    fun closePresetPicker() {
        presetScanJob?.cancel()
        presetPickJob?.cancel()
        _uiState.update { it.copy(presetCandidates = null, presetPickError = null) }
    }

    fun pickPresetFile(file: File) {
        if (_uiState.value.presetInProgress || _uiState.value.restoreInProgress) return
        presetPickJob?.cancel()
        presetPickJob = viewModelScope.launch(ioDispatcher) {
            val text = try {
                SetupPresetFiles.readLimited(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                _uiState.update {
                    it.copy(presetPickError = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"))
                }
                return@launch
            }
            ensureActive()
            if (text == null) {
                _uiState.update {
                    it.copy(presetPickError = appStrings.get(R.string.settings_preset_error_too_large))
                }
                return@launch
            }
            handlePresetText(text)
        }
    }

    private suspend fun handlePresetText(text: String) {
        when (val parsed = SetupPresetCodec.parse(text)) {
            SetupPresetParseResult.Invalid -> {
                currentCoroutineContext().ensureActive()
                _uiState.update {
                    it.copy(presetPickError = appStrings.get(R.string.settings_preset_error_invalid))
                }
            }
            SetupPresetParseResult.NewerVersion -> {
                currentCoroutineContext().ensureActive()
                _uiState.update {
                    it.copy(presetPickError = appStrings.get(R.string.settings_preset_error_newer_version))
                }
            }
            is SetupPresetParseResult.Ok -> {
                val preview = try {
                    createPresetApplier().preview(parsed.preset)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    _uiState.update {
                        it.copy(
                            presetPickError = appStrings.get(
                                R.string.settings_error_with_message,
                                e.message ?: "?",
                            ),
                        )
                    }
                    return
                }
                currentCoroutineContext().ensureActive()
                _uiState.update {
                    it.copy(presetCandidates = null, presetPickError = null, presetPreview = preview)
                }
            }
        }
    }

    fun dismissPresetPreview() {
        _uiState.update { it.copy(presetPreview = null) }
    }

    fun applySetupPreset() {
        if (_uiState.value.presetInProgress || _uiState.value.restoreInProgress) return
        val preview = _uiState.value.presetPreview ?: return
        _uiState.update { it.copy(presetPreview = null, presetInProgress = true, presetStatus = null) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val applied = createPresetApplier().apply(preview)
                loadSettings()
                loadSettingsJob?.join()
                _uiState.update {
                    it.copy(
                        autoCheckUpdates = UpdateChecker.isAutoCheckEnabled(appContext),
                        presetInProgress = false,
                        presetApplyEpoch = it.presetApplyEpoch + 1,
                        presetStatus = appStrings.get(R.string.settings_preset_applied, applied),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadSettings()
                loadSettingsJob?.join()
                _uiState.update {
                    it.copy(
                        autoCheckUpdates = UpdateChecker.isAutoCheckEnabled(appContext),
                        presetInProgress = false,
                        presetApplyEpoch = it.presetApplyEpoch + 1,
                        presetStatus = appStrings.get(R.string.settings_error_with_message, e.message ?: "?"),
                    )
                }
            }
        }
    }

    /** Standard ACTION_SEND share sheet for a file in Download (or the app's external files). */
    private fun shareFile(file: File, mime: String) {
        val uri = FileProvider.getUriForFile(
            appContext, "${appContext.packageName}.fileprovider", file,
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, null).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(chooser)
    }

    // -------------------------------------------------------------------------
    // Automatic backup (#237)
    // -------------------------------------------------------------------------

    /** Loads the bot once, then mirrors period and last run live so the status follows the worker. */
    private fun observeAutoBackup() {
        viewModelScope.launch {
            val config = settingsRepository.getTgBackupConfig()
            val binding = if (config.configured) TgBackupBinding(config.botName, config.chatName) else null
            val manualParts = settingsRepository.getManualBackupParts()
            _uiState.update {
                it.copy(tgBackupToken = config.token, tgBackupBinding = binding, manualBackupParts = manualParts)
            }
            combine(
                settingsRepository.observeAutoBackupPeriod(),
                settingsRepository.observeAutoBackupLastTs(),
                settingsRepository.observeAutoBackupLastResult(),
                settingsRepository.observeAutoBackupParts(),
            ) { period, lastTs, lastResult, parts ->
                { s: SettingsUiState ->
                    s.copy(
                        autoBackupPeriod = period,
                        autoBackupLastTs = lastTs,
                        autoBackupLastResult = lastResult,
                        autoBackupParts = parts,
                    )
                }
            }.collect { apply -> _uiState.update(apply) }
        }
        viewModelScope.launch {
            combine(
                settingsRepository.observeTgReportOffEnabled(),
                settingsRepository.observeTgReportOffFields(),
            ) { enabled, fields -> enabled to fields }
                .collect { (enabled, fields) ->
                    _uiState.update { it.copy(tgReportOffEnabled = enabled, tgReportOffFields = fields) }
                }
        }
        viewModelScope.launch {
            settingsRepository.observeTgLogAutoSendEnabled()
                .collect { enabled -> _uiState.update { it.copy(tgLogAutoSendEnabled = enabled) } }
        }
    }

    /** Automatic Telegram log upload ([R.string.settings_tg_log_auto_title]): the sender reads it at the end of each recording. */
    fun setTgLogAutoSendEnabled(enabled: Boolean) {
        _uiState.update { it.copy(tgLogAutoSendEnabled = enabled) }
        Log.i(TAG_TG_REPORT, "log auto-send: enabled=$enabled")
        viewModelScope.launch { settingsRepository.setTgLogAutoSendEnabled(enabled) }
    }

    /** Power-off Telegram report ([R.string.settings_tg_report_off_title]); phase B arms the helper daemon from these settings. */
    fun setTgReportOffEnabled(enabled: Boolean) {
        _uiState.update { it.copy(tgReportOffEnabled = enabled) }
        Log.i(TAG_TG_REPORT, "power-off report: enabled=$enabled")
        viewModelScope.launch { settingsRepository.setTgReportOffEnabled(enabled) }
    }

    /** An item chip under the switch; the last checked item cannot be unchecked. */
    fun toggleTgReportOffField(field: ReportField) {
        val fields = _uiState.value.tgReportOffFields.let { if (field in it) it - field else it + field }
        if (fields.isEmpty()) return
        _uiState.update { it.copy(tgReportOffFields = fields) }
        Log.i(TAG_TG_REPORT, "power-off report: fields=[${ReportField.toCsv(fields)}]")
        viewModelScope.launch { settingsRepository.setTgReportOffFields(fields) }
    }

    fun setAutoBackupPeriod(period: AutoBackupPeriod) {
        _uiState.update { it.copy(autoBackupPeriod = period) }
        if (period == AutoBackupPeriod.OFF) autoBackupScheduler.cancelScheduled(appContext)
        viewModelScope.launch { settingsRepository.setAutoBackupPeriod(period) }
    }

    /** A part chip under the period chips; the last checked part cannot be unchecked. */
    fun toggleAutoBackupPart(part: BackupPart) {
        val parts = _uiState.value.autoBackupParts.let { if (part in it) it - part else it + part }
        if (parts.isEmpty()) return
        _uiState.update { it.copy(autoBackupParts = parts) }
        viewModelScope.launch { settingsRepository.setAutoBackupParts(parts) }
    }

    /**
     * Token field edits stay in the state; the token is stored once the check
     * ([R.string.settings_tg_backup_check]) accepts it.
     * Trimmed: a token pasted from a chat often carries a trailing space or newline.
     */
    fun updateTgBackupToken(value: String) {
        _uiState.update { it.copy(tgBackupToken = value.trim()) }
    }

    private var tgCheckJob: Job? = null

    /** Check ([R.string.settings_tg_backup_check]): token, then bot name, then the chat bound by a code, then a greeting message. */
    fun checkTelegramBackup() {
        val token = _uiState.value.tgBackupToken.trim()
        if (token.isEmpty() || _uiState.value.tgBackupChecking) return
        _uiState.update {
            it.copy(tgBackupChecking = true, tgBackupStatus = appStrings.get(R.string.settings_tg_backup_checking))
        }
        tgCheckJob = viewModelScope.launch {
            val status = connectTelegramBot(token)
            _uiState.update {
                // The field was edited while the check ran: the result belongs to another token.
                if (it.tgBackupToken != token) it.copy(tgBackupChecking = false, tgBackupStatus = null)
                else it.copy(tgBackupChecking = false, tgBackupStatus = status)
            }
        }
    }

    /**
     * Binds the chat that sent the one-time code and stores the binding only after the greeting
     * went through; any error changes nothing. A bot already bound with this token keeps its chat.
     * Returns the status line to show; null = the stepper itself tells what happened.
     */
    private suspend fun connectTelegramBot(token: String): String? {
        val botName = telegramBackupSink.getMe(token).getOrElse { return tgBackupError(it) }
        val stored = settingsRepository.getTgBackupConfig()
        val chat = if (stored.token == token && stored.chatId != null) {
            TelegramChat(stored.chatId, stored.chatName)
        } else {
            val code = _uiState.value.tgBackupCode
            if (code == null) {
                _uiState.update { it.copy(tgBackupCode = newBindCode(), tgBackupBotName = botName) }
                return null
            }
            telegramBackupSink.findLinkChat(token, code).getOrElse { return tgBackupError(it) }
                ?: return appStrings.get(R.string.settings_tg_backup_code_not_received)
        }
        telegramBackupSink.sendMessage(token, chat.id, appStrings.get(R.string.settings_tg_backup_greeting))
            .getOrElse { return tgBackupError(it) }
        // The field now holds another token: store nothing, the caller drops this status.
        if (_uiState.value.tgBackupToken != token) return null
        settingsRepository.saveTgBackup(token, botName, chat.id, chat.name)
        logTelegramSender.forgetSent()
        _uiState.update { it.copy(tgBackupCode = null, tgBackupBinding = TgBackupBinding(botName, chat.name)) }
        return null
    }

    /** Back on the code step: drops the code, the token stays in the field for another try. */
    fun cancelTelegramCode() {
        tgCheckJob?.cancel()
        _uiState.update { it.copy(tgBackupCode = null, tgBackupStatus = null, tgBackupChecking = false) }
    }

    private fun newBindCode(): String = (BIND_CODE_MIN + SecureRandom().nextInt(BIND_CODE_SPAN)).toString()

    private fun tgBackupError(error: Throwable): String = appStrings.get(
        R.string.settings_error_with_message,
        (error as? TelegramSinkException)?.let { telegramErrorText(appStrings.context, it.key) } ?: error.message ?: "?",
    )

    /**
     * Disconnect ([R.string.settings_tg_backup_disconnect]): stops a running check and a waiting
     * scheduled run, then forgets token, chat and bot name; backups stay local.
     */
    fun disconnectTelegramBackup() {
        val check = tgCheckJob
        autoBackupScheduler.cancelScheduled(appContext)
        logTelegramSender.forgetSent()
        _uiState.update {
            it.copy(
                tgBackupToken = "",
                tgBackupStatus = null,
                tgBackupChecking = false,
                tgBackupCode = null,
                tgBackupBotName = "",
                tgBackupBinding = null,
            )
        }
        viewModelScope.launch {
            // Joined first so a check that was about to save cannot write after the clear.
            check?.cancelAndJoin()
            settingsRepository.clearTgBackup()
        }
    }

    /**
     * Reflects all static int/long constants out of the BYD SDK fid classes via the helper
     * daemon, writes the result to the public Download/fid-dump-<timestamp>.txt, prepends a
     * 3-line header, then fires the standard ACTION_SEND share sheet.
     *
     * The folder is public (W6-F4) because the previous private filesDir target was reachable
     * neither by a file manager nor by `adb pull`, so users could not hand the dump over.
     *
     * Privacy: NO automatic upload, NO background collection. The dump contains only SDK
     * constant names/values; no VIN, no location, no personal data. The file leaves the
     * device only through the user-driven share sheet.
     */
    fun dumpFids() {
        // Compute the locale-aware context on the calling thread (Main) before switching to IO.
        // This avoids thread-specific Robolectric issues and is cheap (createConfigurationContext).
        val lc = appContext.appLocalizedContext()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(fidDumpStatus = lc.getString(R.string.settings_fid_dump_in_progress)) }
            // C-3: ensure fresh daemon so old-format TX_DUMP_FIDS replies are never encountered.
            helperBootstrap.ensureRunning()
            val dumpResult = helperClient.dumpFids()
            val dump: String = when (dumpResult) {
                is DumpFidsResult.BinderAbsent -> {
                    _uiState.update {
                        it.copy(fidDumpStatus = lc.getString(
                            R.string.settings_error_with_message,
                            lc.getString(R.string.settings_fid_dump_error_unavailable),
                        ))
                    }
                    return@launch
                }
                is DumpFidsResult.ReadError -> {
                    _uiState.update {
                        it.copy(fidDumpStatus = lc.getString(
                            R.string.settings_error_with_message,
                            lc.getString(R.string.settings_fid_dump_error_read, dumpResult.detail),
                        ))
                    }
                    return@launch
                }
                is DumpFidsResult.Success -> dumpResult.dump
            }
            if (dump.isBlank()) {
                _uiState.update { it.copy(fidDumpStatus = lc.getString(R.string.settings_fid_dump_empty)) }
                return@launch
            }
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val fileName = "fid-dump-$timestamp.txt"
                // Same candidate chain and same target folder as startLogRecording(): straight
                // into the public Download, no subfolder — CSV export, config backup and the APK
                // update all land there too.
                val dir = listOfNotNull(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    File("/storage/emulated/0/Download"),
                    appContext.getExternalFilesDir(null),
                ).firstOrNull { (it.isDirectory || it.mkdirs()) && it.canWrite() }
                if (dir == null) {
                    _uiState.update { it.copy(fidDumpStatus = lc.getString(R.string.settings_log_error_no_fs_access)) }
                    return@launch
                }
                // Keep only the most recent dump so a share still reading the previous URI
                // can finish; the new file makes it the second, giving a two-file rolling window.
                dir.listFiles { _, name -> name.startsWith("fid-dump-") && name.endsWith(".txt") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(1)
                    ?.forEach { it.delete() }
                val file = File(dir, fileName)
                file.bufferedWriter().use { out ->
                    val pi = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                    val vName = pi.versionName ?: "?"
                    val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                        pi.longVersionCode.toString()
                    else
                        @Suppress("DEPRECATION") pi.versionCode.toString()
                    val model = Build.MODEL
                    val buildId = Build.DISPLAY
                    val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                    out.appendLine("BYDMate $vName ($vCode), $date")
                    out.appendLine("model: $model  build: $buildId")
                    out.appendLine("---")
                    out.append(dump)
                }
                shareFile(file, "text/plain")
                // Show the path the user actually sees in a file manager (storage root stripped),
                // e.g. "Download/fid-dump-20260729-120000.txt".
                val storageRoot = Environment.getExternalStorageDirectory()?.absolutePath
                val visiblePath = file.absolutePath.let { path ->
                    if (storageRoot != null && path.startsWith(storageRoot))
                        path.removePrefix(storageRoot).trimStart('/')
                    else
                        path
                }
                _uiState.update { it.copy(fidDumpStatus = lc.getString(R.string.settings_fid_dump_saved, visiblePath)) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(fidDumpStatus = lc.getString(R.string.settings_error_with_message, e.message ?: "?"))
                }
            }
        }
    }

    /**
     * Relaunch the app from scratch so Room re-opens the freshly restored DB file.
     * FLAG_ACTIVITY_CLEAR_TASK terminates all existing activities before the new launch.
     */
    private fun restartApp() {
        val intent = appContext.packageManager
            .getLaunchIntentForPackage(appContext.packageName)
            ?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        if (intent != null) {
            appContext.startActivity(intent)
        }
        Runtime.getRuntime().exit(0)
    }

    fun downloadUpdate() {
        downloadJob = viewModelScope.launch {
            try {
                val update = updateChecker.checkForUpdate(appContext, forceCheck = true)
                if (update != null) {
                    _uiState.update {
                        it.copy(updateDialogState = UpdateState.Downloading(update.version, appStrings.get(R.string.update_downloading_start)))
                    }
                    updateChecker.downloadAndInstall(appContext, update) { progress ->
                        // Ignore late progress after the job was cancelled (Close pressed)
                        // so a closed dialog is never resurrected.
                        if (isActive) {
                            _uiState.update {
                                it.copy(updateDialogState = UpdateState.Downloading(update.version, progress))
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e // cooperative cancellation from hideUpdateDialog(); not an error
            } catch (e: Exception) {
                _uiState.update { it.copy(updateDialogState = UpdateState.Error(e.message ?: "Download failed")) }
            }
        }
    }
}

/** Human-readable name for [android.content.pm.PackageManager.getApplicationEnabledSetting] values. */
/** Localized text for a [TelegramSinkException.key]; an unknown key is shown as is. */
internal fun telegramErrorText(context: Context, key: String): String {
    if (key.startsWith("HTTP:")) return context.getString(R.string.settings_tg_error_http, key.removePrefix("HTTP:"))
    val res = when (TelegramError.entries.firstOrNull { it.name == key }) {
        TelegramError.BAD_TOKEN -> R.string.settings_tg_error_bad_token
        TelegramError.NO_NETWORK -> R.string.settings_tg_error_no_network
        TelegramError.NO_CHAT -> R.string.settings_tg_error_no_chat
        TelegramError.TOO_LARGE -> R.string.settings_tg_error_too_large
        TelegramError.WEBHOOK -> R.string.settings_tg_error_webhook
        TelegramError.BAD_RESPONSE -> R.string.settings_tg_error_bad_response
        TelegramError.HTTP, null -> return key
    }
    return context.getString(res)
}

/** Localized text for the stored auto backup result key (see [AutoBackupRunner] RESULT_*). */
internal fun autoBackupResultText(context: Context, key: String): String = when {
    key == AutoBackupRunner.RESULT_SENT -> context.getString(R.string.settings_auto_backup_result_sent)
    key == AutoBackupRunner.RESULT_LOCAL_ONLY -> context.getString(R.string.settings_auto_backup_result_local_only)
    key == AutoBackupRunner.RESULT_EXPORT_ERROR -> context.getString(R.string.settings_auto_backup_result_export_error)
    key.startsWith(AutoBackupRunner.RESULT_SEND_ERROR_PREFIX) -> context.getString(
        R.string.settings_auto_backup_result_send_error,
        telegramErrorText(context, key.removePrefix(AutoBackupRunner.RESULT_SEND_ERROR_PREFIX)),
    )
    else -> key
}
