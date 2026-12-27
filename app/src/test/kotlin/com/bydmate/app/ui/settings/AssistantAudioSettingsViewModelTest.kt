package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.diagnostics.LogTelegramSender
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.MediaAction
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceAudioPrefs
import com.bydmate.app.voice.VoiceModelDownloads
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U5 behavior tests for the assistant-audio settings in [SettingsViewModel]:
 * [SettingsUiState] defaults, [SettingsViewModel.loadSettings] wiring to the
 * `"voice"` SharedPreferences via [VoiceAudioPrefs], and the four setter
 * methods (clamping, persistence, and engine-reload semantics).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantAudioSettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ApplicationProvider.getApplicationContext<Context>()).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun voicePrefs() =
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)

    private fun fakeAdbVerdictMonitor(): AdbVerdictMonitor = mockk(relaxed = true) {
        every { verdict } returns MutableStateFlow(null)
        every { checking } returns MutableStateFlow(false)
    }

    private fun fakeVoiceModelDownloads() = VoiceModelDownloads(
        tts = mockk(relaxed = true),
        gigaAm = mockk(relaxed = true),
        ruStressMarker = RuStressMarker { null },
        continuousAsr = mockk(relaxed = true),
        scope = CoroutineScope(SupervisorJob() + testDispatcher),
    )

    private fun buildViewModel(ttsEngine: TtsEngine = mockk(relaxed = true)): SettingsViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
        val openRouterClient: OpenRouterClient = mockk(relaxed = true)
        val llmConnectionResolver: LlmConnectionResolver = mockk(relaxed = true)
        val logRecorder = LogRecorder(ctx) { throw UnsupportedOperationException("no logcat in tests") }
        val adbVerdictMonitor = fakeAdbVerdictMonitor()
        val voiceModelDownloads = fakeVoiceModelDownloads()
        val appStrings = AppStrings(ctx)
        val memoryPrefs = ctx.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val assistantSettings = com.bydmate.app.assistant.core.AssistantSettings(memoryPrefs)
        val memoryStore = com.bydmate.app.assistant.memory.MemoryStore(memoryPrefs, assistantSettings)
        val memoryService = com.bydmate.app.assistant.services.MemoryService(memoryStore)
        val savedPlacesService = com.bydmate.app.assistant.services.SavedPlacesService(
            mockk<com.bydmate.app.data.repository.PlaceRepository>(relaxed = true),
        )
        return SettingsViewModel(
            appContext = ctx,
            settingsRepository = settingsRepo,
            updateChecker = UpdateChecker(OkHttpClient(), appStrings),
            historyImporter = mockk(relaxed = true),
            insightsManager = mockk(relaxed = true),
            localePreferences = LocalePreferences(ctx),
            backupManager = mockk<BackupManager>(relaxed = true),
            voiceModelDownloads = voiceModelDownloads,
            continuousAsr = mockk(relaxed = true),
            ttsEngine = ttsEngine,
            voiceSamples = mockk(relaxed = true),
            seatChannelStore = mockk(relaxed = true),
            helperClient = mockk(relaxed = true),
            helperBootstrap = mockk(relaxed = true),
            assistantEngine = mockk(relaxed = true),
            llmConnectionResolver = llmConnectionResolver,
            openRouterClient = openRouterClient,
            energyDataDeadDetector = mockk(relaxed = true),
            logRecorder = logRecorder,
            dumpWriter = mockk(relaxed = true),
            splitPreferences = mockk(relaxed = true),
            memoryStore = memoryStore,
            memoryService = memoryService,
            savedPlacesService = savedPlacesService,
            assistantSettings = assistantSettings,
            ruleDao = mockk(relaxed = true),
            tariffPeriodDao = mockk(relaxed = true),
            costCalculator = mockk(relaxed = true),
            adbVerdictMonitor = adbVerdictMonitor,
            telegramBackupSink = mockk(relaxed = true),
            autoBackupScheduler = mockk(relaxed = true),
            appStrings = appStrings,
            logTelegramSender = LogTelegramSender(logRecorder, settingsRepo, mockk(relaxed = true), appStrings),
            vehicleKindMonitor = mockk<VehicleKindMonitor>(relaxed = true),
            llmConnectionCheck = LlmConnectionCheck(llmConnectionResolver, openRouterClient, settingsRepo),
            openCodeGoModels = mockk(relaxed = true),
        )
    }

    // Kept here for this file's ViewModel builder.
    @Test
    fun `message text display loads the stored choice and stores a new one`() = runTest(testDispatcher) {
        val stored = com.bydmate.app.assistant.core.AssistantSettings(voicePrefs())
        stored.setMessagesTextDisplay(MessageTextDisplay.NEVER)
        val viewModel = buildViewModel()

        viewModel.refreshAssistantV3Settings()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(MessageTextDisplay.NEVER, viewModel.uiState.value.messagesTextDisplay)

        for (mode in MessageTextDisplay.entries) {
            viewModel.setMessagesTextDisplay(mode)

            assertEquals(mode, viewModel.uiState.value.messagesTextDisplay)
            assertEquals(mode, stored.messagesTextDisplay())
        }
    }

    @Test
    fun `ui state audio fields default to full volume auto route and ducking`() {
        val state = SettingsUiState()

        assertEquals(VoiceAudioPrefs.DEFAULT_ASSISTANT_VOLUME, state.assistantVolume)
        assertEquals(100, state.assistantVolume)
        assertEquals(VoiceAudioPrefs.DEFAULT_OUTPUT_ROUTE, state.assistantOutputRoute)
        assertEquals(AssistantOutputRoute.AUTO, state.assistantOutputRoute)
        assertEquals(VoiceAudioPrefs.DEFAULT_MEDIA_ACTION, state.mediaOnListen)
        assertEquals(MediaAction.DUCK, state.mediaOnListen)
        assertEquals(MediaAction.DUCK, state.mediaOnSpeak)
    }

    @Test
    fun `loadSettings falls back to audio defaults when voice prefs are empty`() = runTest {
        voicePrefs().edit().clear().commit()

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.loaded)
        assertEquals(100, vm.uiState.value.assistantVolume)
        assertEquals(AssistantOutputRoute.AUTO, vm.uiState.value.assistantOutputRoute)
        assertEquals(MediaAction.DUCK, vm.uiState.value.mediaOnListen)
        assertEquals(MediaAction.DUCK, vm.uiState.value.mediaOnSpeak)
    }

    @Test
    fun `loadSettings reads persisted audio prefs into state`() = runTest {
        voicePrefs().edit().clear()
            .putInt(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, 42)
            .putString(VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE, "voice")
            .putString(VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN, "mute")
            .putString(VoiceAudioPrefs.KEY_MEDIA_ON_SPEAK, "pause")
            .commit()

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.loaded)
        assertEquals(42, vm.uiState.value.assistantVolume)
        assertEquals(AssistantOutputRoute.VOICE, vm.uiState.value.assistantOutputRoute)
        assertEquals(MediaAction.MUTE, vm.uiState.value.mediaOnListen)
        assertEquals(MediaAction.PAUSE, vm.uiState.value.mediaOnSpeak)
    }

    @Test
    fun `loadSettings fails closed to audio defaults on corrupt or unknown values`() = runTest {
        voicePrefs().edit().clear()
            .putString(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, "loud")
            .putInt(VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE, 3)
            .putString(VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN, "freeze")
            .putString(VoiceAudioPrefs.KEY_MEDIA_ON_SPEAK, "pause")
            .commit()

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.loaded)
        assertEquals(100, vm.uiState.value.assistantVolume)
        assertEquals(AssistantOutputRoute.AUTO, vm.uiState.value.assistantOutputRoute)
        assertEquals(MediaAction.DUCK, vm.uiState.value.mediaOnListen)
        assertEquals(MediaAction.PAUSE, vm.uiState.value.mediaOnSpeak)
    }

    @Test
    fun `loadSettings clamps an out-of-range persisted volume through wiring`() = runTest {
        voicePrefs().edit().clear()
            .putInt(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, 500)
            .commit()

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.loaded)
        assertEquals(100, vm.uiState.value.assistantVolume)
        assertEquals(AssistantOutputRoute.AUTO, vm.uiState.value.assistantOutputRoute)
        assertEquals(MediaAction.DUCK, vm.uiState.value.mediaOnListen)
        assertEquals(MediaAction.DUCK, vm.uiState.value.mediaOnSpeak)
    }

    @Test
    fun `setAssistantVolume updates state persists and reloads the engine`() = runTest {
        voicePrefs().edit().clear().commit()
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val vm = buildViewModel(ttsEngine = ttsEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantVolume(70)

        assertEquals(70, vm.uiState.value.assistantVolume)
        assertEquals(70, voicePrefs().getInt(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, -1))
        verify(exactly = 1) { ttsEngine.reload() }
    }

    @Test
    fun `setAssistantVolume clamps below-range input to zero`() = runTest {
        voicePrefs().edit().clear().commit()
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val vm = buildViewModel(ttsEngine = ttsEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantVolume(-30)

        assertEquals(0, vm.uiState.value.assistantVolume)
        assertEquals(0, voicePrefs().getInt(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, -1))
        verify(exactly = 1) { ttsEngine.reload() }
    }

    @Test
    fun `setAssistantVolume clamps above-range input to one hundred`() = runTest {
        voicePrefs().edit().clear().commit()
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val vm = buildViewModel(ttsEngine = ttsEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantVolume(250)

        assertEquals(100, vm.uiState.value.assistantVolume)
        assertEquals(100, voicePrefs().getInt(VoiceAudioPrefs.KEY_ASSISTANT_VOLUME, -1))
        verify(exactly = 1) { ttsEngine.reload() }
    }

    @Test
    fun `setAssistantOutputRoute persists every route pref value and reloads`() = runTest {
        voicePrefs().edit().clear().commit()
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val vm = buildViewModel(ttsEngine = ttsEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        val routes = listOf(
            AssistantOutputRoute.AUTO to "auto",
            AssistantOutputRoute.VOICE to "voice",
            AssistantOutputRoute.NAVIGATION to "nav",
            AssistantOutputRoute.NOTIFICATION to "notifications",
        )
        for ((route, prefValue) in routes) {
            vm.setAssistantOutputRoute(route)

            assertEquals("route $route must reach state", route, vm.uiState.value.assistantOutputRoute)
            assertEquals(
                "route $route must persist as $prefValue",
                prefValue,
                voicePrefs().getString(VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE, null),
            )
        }
        verify(exactly = routes.size) { ttsEngine.reload() }
    }

    @Test
    fun `setMediaOnListen persists every action without reloading the engine`() = runTest {
        voicePrefs().edit().clear().commit()
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val vm = buildViewModel(ttsEngine = ttsEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        val actions = listOf(
            MediaAction.DUCK to "duck",
            MediaAction.MUTE to "mute",
            MediaAction.PAUSE to "pause",
        )
        for ((action, prefValue) in actions) {
            vm.setMediaOnListen(action)

            assertEquals("listen $action must reach state", action, vm.uiState.value.mediaOnListen)
            assertEquals(
                "setMediaOnListen must not touch mediaOnSpeak",
                MediaAction.DUCK,
                vm.uiState.value.mediaOnSpeak,
            )
            assertEquals(
                "listen $action must persist as $prefValue",
                prefValue,
                voicePrefs().getString(VoiceAudioPrefs.KEY_MEDIA_ON_LISTEN, null),
            )
        }
        verify(exactly = 0) { ttsEngine.reload() }
    }

    @Test
    fun `setMediaOnSpeak persists every action without reloading the engine`() = runTest {
        voicePrefs().edit().clear().commit()
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val vm = buildViewModel(ttsEngine = ttsEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        val actions = listOf(
            MediaAction.DUCK to "duck",
            MediaAction.MUTE to "mute",
            MediaAction.PAUSE to "pause",
        )
        for ((action, prefValue) in actions) {
            vm.setMediaOnSpeak(action)

            assertEquals("speak $action must reach state", action, vm.uiState.value.mediaOnSpeak)
            assertEquals(
                "setMediaOnSpeak must not touch mediaOnListen",
                MediaAction.DUCK,
                vm.uiState.value.mediaOnListen,
            )
            assertEquals(
                "speak $action must persist as $prefValue",
                prefValue,
                voicePrefs().getString(VoiceAudioPrefs.KEY_MEDIA_ON_SPEAK, null),
            )
        }
        verify(exactly = 0) { ttsEngine.reload() }
    }
}

/*
 * Logic Verified: SettingsUiState audio defaults; loadSettings empty/valid/corrupt
 * voice-pref wiring; setAssistantVolume clamp/persist/reload; setAssistantOutputRoute
 * persist/reload per route; setMediaOnListen/setMediaOnSpeak persist every action with
 * no engine reload.
 * Bugs Documented: none found; no known_issues entries created.
 * Fakes Updated: none (reused shared FakeSettingsDao; other deps are relaxed mockk).
 * Review Status: self-review only; no subagent review pass.
 */
