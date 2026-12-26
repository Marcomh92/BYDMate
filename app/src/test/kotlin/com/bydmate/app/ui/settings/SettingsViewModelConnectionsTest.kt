package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.core.ReasoningEffort
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.agent.CheckStatus
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmWireProtocol
import com.bydmate.app.agent.OpenCodeGoModel
import com.bydmate.app.agent.OpenCodeGoModels
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.ChargeSummary
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.remote.OpenRouterModel
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.setup.SetupEnvironment
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupPreset
import com.bydmate.app.data.setup.SetupPresetApplier
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPresetRuntime
import com.bydmate.app.data.setup.SetupValue
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SeatChannelStore
import com.bydmate.app.navdata.NavigatorTextCapture
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.ui.setup.AssistantSettingsPort
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Wave J: connection state, selectors and the "Проверить" (test connection) action on
 * [SettingsViewModel]. Setup mirrors [SettingsViewModelTest]'s Robolectric/mockk factory.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsViewModelConnectionsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val seatChannelStore: SeatChannelStore = mockk(relaxed = true)
    private val windowChannelStore: com.bydmate.app.data.vehicle.WindowChannelStore = mockk(relaxed = true)
    private val helperClient: HelperClient = mockk(relaxed = true)
    private val helperBootstrap: HelperBootstrap = mockk(relaxed = true)
    private val assistantEngine: AssistantEngine = mockk(relaxed = true)
    private val llmConnectionResolver: LlmConnectionResolver = mockk(relaxed = true)
    private val openRouterClient: OpenRouterClient = mockk(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        // The bare test Application does not run the app's locale bootstrap: pin the language the assertions read.
        LocalePreferences(ApplicationProvider.getApplicationContext<Context>()).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        NavigatorTextCapture.resetForTest()
    }

    // --- Fake DAOs (mirrors SettingsViewModelTest) ---

    private class FakeSettingsDao : SettingsDao {
        val map = mutableMapOf<String, String>()

        /** Values in the order writes landed; lets ordering tests see stale-overwrite regressions. */
        val writtenValues = mutableListOf<Pair<String, String>>()

        /** Gates consumed one per [set] call, suspending that write until completed (default: none). */
        val setGates = ArrayDeque<CompletableDeferred<Unit>>()

        override suspend fun get(key: String): String? = map[key]
        override suspend fun getMany(keys: List<String>): List<SettingEntity> =
            keys.mapNotNull { k -> map[k]?.let { SettingEntity(k, it) } }
        /** When true, [observe] re-emits on every later write (a Room-like live query). */
        var liveObserve = false
        private val liveFlows = mutableMapOf<String, kotlinx.coroutines.flow.MutableStateFlow<String?>>()

        override fun observe(key: String): Flow<String?> =
            if (liveObserve) liveFlows.getOrPut(key) { kotlinx.coroutines.flow.MutableStateFlow(map[key]) } else flowOf(map[key])
        override suspend fun set(entity: SettingEntity) {
            setGates.removeFirstOrNull()?.await()
            val value = entity.value ?: ""
            map[entity.key] = value
            liveFlows[entity.key]?.value = value
            writtenValues += entity.key to value
        }
        override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
    }

    private class StubTripDao : TripDao {
        override suspend fun insert(trip: TripEntity): Long = 0L
        override suspend fun update(trip: TripEntity) {}
        override fun getAll(): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): TripEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<TripEntity>> = flowOf(emptyList())
        override fun getRecent(limit: Int): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getCount(): Int = 0
        override suspend fun getByBydId(bydId: Long): TripEntity? = null
        override suspend fun getTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getEnergyDataTripsWithoutCounters(sinceTs: Long): List<TripEntity> = emptyList()
        override suspend fun getHybridTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getPeriodSummary(from: Long, to: Long): TripSummary = TripSummary(0.0, 0.0)
        override suspend fun getLiveTrips(): List<TripEntity> = emptyList()
        override suspend fun getSameTripByTime(startTs: Long, windowMs: Long): TripEntity? = null
        override suspend fun getAllSnapshot(): List<TripEntity> = emptyList()
        override suspend fun unlinkBydId(id: Long, bydId: Long): Int = 0
        override suspend fun getWithEnergyInRange(from: Long, to: Long): List<TripEntity> = emptyList()
        override suspend fun deleteById(id: Long) {}
        override suspend fun deleteZeroKmTrips(): Int = 0
        override suspend fun fillOdometerIfEmpty(id: Long, startKm: Double?, endKm: Double?): Int = 0
        override suspend fun getRecentForEma(limit: Int): List<TripEntity> = emptyList()
        override suspend fun getRecentForEmaFiltered(minKm: Double, limit: Int): List<TripEntity> = emptyList()
        override fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats> = flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
        override fun observeHasDrivingTripInRange(from: Long, to: Long, minKm: Double, maxKm: Double): Flow<Boolean> = flowOf(false)
    }

    private class StubTripPointDao : TripPointDao {
        override suspend fun insertAll(points: List<TripPointEntity>) {}
        override suspend fun getByTripId(tripId: Long): List<TripPointEntity> = emptyList()
        override suspend fun getCount(): Int = 0
        override suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int = 0
        override suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int = 0
        override suspend fun deleteByTripId(tripId: Long): Int = 0
    }

    private class StubChargeDao : ChargeDao {
        override suspend fun insert(charge: ChargeEntity): Long = 0L
        override suspend fun update(charge: ChargeEntity) {}
        override fun getAll(): Flow<List<ChargeEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): ChargeEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<ChargeEntity>> = flowOf(emptyList())
        override suspend fun getPeriodSummary(from: Long, to: Long): ChargeSummary = ChargeSummary(0, 0.0, 0.0)
        override suspend fun getAllAutoserviceCharges(): List<ChargeEntity> = emptyList()
        override suspend fun hasLegacyCharges(): Boolean = false
        override suspend fun deleteEmpty(): Int = 0
        override suspend fun getCompletedSince(since: Long): List<ChargeEntity> = emptyList()
        override suspend fun getInRangeAsc(from: Long, to: Long): List<ChargeEntity> = emptyList()
        override suspend fun getCompletedForPricing(until: Long): List<ChargeEntity> = emptyList()
        override suspend fun getWithMeterReading(): List<ChargeEntity> = emptyList()
        override suspend fun deletePhantomAutoserviceRows(): Int = 0
        override suspend fun delete(charge: ChargeEntity) {}
    }

    private class StubIdleDrainDao : IdleDrainDao {
        override suspend fun insert(drain: IdleDrainEntity): Long = 0L
        override suspend fun update(drain: IdleDrainEntity) {}
        override suspend fun getCount(): Int = 0
        override suspend fun getAll(): List<IdleDrainEntity> = emptyList()
        override suspend fun deleteAll() {}
        override suspend fun getKwhSince(since: Long): Double = 0.0
        override suspend fun getHoursSince(since: Long): Double = 0.0
        override suspend fun getKwhBetween(from: Long, to: Long): Double = 0.0
        override suspend fun getSince(since: Long): List<IdleDrainEntity> = emptyList()
    }

    // --- Factory ---

    private lateinit var settingsDao: FakeSettingsDao
    private lateinit var settingsRepo: SettingsRepository

    /** Stateless DAO stubs shared by the history-importer and insights wiring. */
    private class DaoStubs(
        val tripDao: StubTripDao = StubTripDao(),
        val tripPointDao: StubTripPointDao = StubTripPointDao(),
        val chargeDao: StubChargeDao = StubChargeDao(),
        val idleDrainDao: StubIdleDrainDao = StubIdleDrainDao(),
    )

    /** Relaxed collaborators shared between the dump writer and the view model under test. */
    private class SharedMocks(ctx: Context) {
        val localePreferences: LocalePreferences = LocalePreferences(ctx)
        val ttsEngine: com.bydmate.app.voice.TtsEngine = mockk(relaxed = true)
        val energyDataDeadDetector: com.bydmate.app.data.local.EnergyDataDeadDetector = mockk(relaxed = true)
        val splitPreferences: com.bydmate.app.split.SplitPreferences = mockk(relaxed = true)
        val ruleDao: com.bydmate.app.data.local.dao.RuleDao = mockk(relaxed = true)
        val costCalculator: com.bydmate.app.domain.cost.CostCalculator = mockk(relaxed = true)
        val adbVerdictMonitor: com.bydmate.app.data.autoservice.AdbVerdictMonitor = mockk(relaxed = true) {
            io.mockk.every { verdict } returns kotlinx.coroutines.flow.MutableStateFlow(null)
            io.mockk.every { checking } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        }
        val vehicleKindMonitor: com.bydmate.app.data.nativestack.VehicleKindMonitor = mockk(relaxed = true)
    }

    /** Memory wiring handed to the view model: store, service, saved places, and settings. */
    private class MemoryParts(
        val memoryStore: com.bydmate.app.assistant.memory.MemoryStore,
        val memoryService: com.bydmate.app.assistant.services.MemoryService,
        val savedPlacesService: com.bydmate.app.assistant.services.SavedPlacesService,
        val assistantSettings: AssistantSettings,
    )

    private fun buildMemoryParts(ctx: Context, withRepository: Boolean): MemoryParts {
        val memoryPrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val assistantSettings = if (withRepository) {
            AssistantSettings(memoryPrefs, settingsRepo)
        } else {
            AssistantSettings(memoryPrefs)
        }
        val memoryStore = com.bydmate.app.assistant.memory.MemoryStore(memoryPrefs, assistantSettings)
        val savedPlacesService = com.bydmate.app.assistant.services.SavedPlacesService(
            mockk<com.bydmate.app.data.repository.PlaceRepository>(relaxed = true),
        )
        return MemoryParts(
            memoryStore = memoryStore,
            memoryService = com.bydmate.app.assistant.services.MemoryService(memoryStore),
            savedPlacesService = savedPlacesService,
            assistantSettings = assistantSettings,
        )
    }

    private fun buildHistoryImporter(ctx: Context, daos: DaoStubs, tripRepo: TripRepository): HistoryImporter =
        HistoryImporter(
            ctx, EnergyDataReader(ctx), tripRepo, daos.tripDao, daos.tripPointDao, daos.idleDrainDao,
            settingsRepo, com.bydmate.app.data.repository.LastSessionRepository(ctx),
            mockk<TripTombstoneDao>(relaxed = true), mockk(relaxed = true),
            com.bydmate.app.data.repository.OdometerMarks(ctx),
            com.bydmate.app.data.nativestack.kindMonitor(), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true),
        )

    private fun buildVoiceModelDownloads(
        ttsModelManager: TtsModelManager,
        continuousAsr: com.bydmate.app.voice.ContinuousAsr,
    ): com.bydmate.app.voice.VoiceModelDownloads = com.bydmate.app.voice.VoiceModelDownloads(
        tts = ttsModelManager,
        gigaAm = mockk<com.bydmate.app.voice.GigaAmModelManager>(relaxed = true),
        ruStressMarker = com.bydmate.app.voice.RuStressMarker { null },
        continuousAsr = continuousAsr,
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + testDispatcher),
    )

    private fun buildLogRecorder(ctx: Context) = com.bydmate.app.diagnostics.LogRecorder(ctx) {
        throw UnsupportedOperationException("no logcat in tests")
    }

    private fun buildDumpWriter(
        ctx: Context,
        historyImporter: HistoryImporter,
        activeResolver: LlmConnectionResolver,
        mocks: SharedMocks,
    ): DiagnosticDumpWriter = DiagnosticDumpWriter(
        appContext = ctx,
        settingsRepository = settingsRepo,
        historyImporter = historyImporter,
        localePreferences = mocks.localePreferences,
        chargingStateStore = com.bydmate.app.data.charging.ChargingStateStore(settingsRepo),
        catchUpJournal = com.bydmate.app.data.charging.CatchUpJournal(settingsRepo),
        windowChannelStore = windowChannelStore,
        helperClient = helperClient,
        helperBootstrap = helperBootstrap,
        llmConnectionResolver = activeResolver,
        energyDataDeadDetector = mocks.energyDataDeadDetector,
        hudController = mockk(relaxed = true),
        fidPushChannel = mockk(relaxed = true),
        splitPreferences = mocks.splitPreferences,
        splitSessionManager = mockk(relaxed = true),
        splitJournal = com.bydmate.app.split.NoSplitJournal,
        adbRestoreManager = com.bydmate.app.data.autoservice.AdbRestoreManager(
            com.bydmate.app.data.autoservice.AdbRestorePreferencesImpl(ctx),
            mockk(relaxed = true),
            kotlinx.coroutines.test.TestScope(),
        ),
        cloudOverWifiManager = mockk(relaxed = true),
        fidCatalogManager = mockk(relaxed = true),
        writeAllowlist = com.bydmate.app.data.vehicle.WriteAllowlist.EMPTY,
        ruleDao = mocks.ruleDao,
        automationEngine = mockk(relaxed = true),
        voiceJournal = com.bydmate.app.voice.VoiceJournal(),
        costCalculator = mocks.costCalculator,
        blindSpotController = mockk(relaxed = true),
        adbVerdictMonitor = mocks.adbVerdictMonitor,
        telegramReporter = mockk(relaxed = true),
        clusterMusicBridge = mockk(relaxed = true),
        vehicleWriteLogDao = mockk(relaxed = true),
        vehicleKindMonitor = mocks.vehicleKindMonitor,
    )

    @Suppress("LongParameterList") // test factory with one opt-in knob per scenario
    private fun buildViewModel(
        useRealResolver: Boolean = false,
        ttsModelManager: TtsModelManager = mockk(relaxed = true),
        assistantSettingsWithRepository: Boolean = false,
        openCodeGoModels: OpenCodeGoModels = mockk(relaxed = true),
        liveSettings: Boolean = false,
        ttsEngine: com.bydmate.app.voice.TtsEngine? = null,
    ): SettingsViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()

        settingsDao = FakeSettingsDao().also { it.liveObserve = liveSettings }
        settingsRepo = SettingsRepository(settingsDao, mockk<LocalePreferences>(relaxed = true))
        val activeResolver = if (useRealResolver) LlmConnectionResolver(settingsRepo) else llmConnectionResolver

        val daos = DaoStubs()
        val tripRepo = TripRepository(daos.tripDao, daos.tripPointDao, mockk<TripTombstoneDao>(relaxed = true), mockk<AppDatabase>(relaxed = true))
        val historyImporter = buildHistoryImporter(ctx, daos, tripRepo)
        val httpClient = OkHttpClient()
        val insightsManager = InsightsManager(ctx, OpenRouterClient(httpClient), daos.tripDao, daos.idleDrainDao, daos.chargeDao, settingsRepo)
        val mocks = SharedMocks(ctx)
        val continuousAsr: com.bydmate.app.voice.ContinuousAsr = mockk(relaxed = true)
        val voiceModelDownloads = buildVoiceModelDownloads(ttsModelManager, continuousAsr)
        // Real recorder with an exec seam that would blow up: these tests never record.
        val logRecorder = buildLogRecorder(ctx)
        val dumpWriter = buildDumpWriter(ctx, historyImporter, activeResolver, mocks)
        val memoryParts = buildMemoryParts(ctx, assistantSettingsWithRepository)
        return SettingsViewModel(
            appContext = ctx,
            settingsRepository = settingsRepo,
            updateChecker = UpdateChecker(httpClient, com.bydmate.app.util.AppStrings(ctx)),
            historyImporter = historyImporter,
            insightsManager = insightsManager,
            localePreferences = mocks.localePreferences,
            backupManager = mockk<BackupManager>(relaxed = true),
            voiceModelDownloads = voiceModelDownloads,
            continuousAsr = continuousAsr,
            ttsEngine = ttsEngine ?: mocks.ttsEngine,
            voiceSamples = mockk(relaxed = true),
            seatChannelStore = seatChannelStore,
            helperClient = helperClient,
            helperBootstrap = helperBootstrap,
            assistantEngine = assistantEngine,
            llmConnectionResolver = activeResolver,
            openRouterClient = openRouterClient,
            energyDataDeadDetector = mocks.energyDataDeadDetector,
            logRecorder = logRecorder,
            dumpWriter = dumpWriter,
            splitPreferences = mocks.splitPreferences,
            memoryStore = memoryParts.memoryStore,
            memoryService = memoryParts.memoryService,
            savedPlacesService = memoryParts.savedPlacesService,
            assistantSettings = memoryParts.assistantSettings,
            ruleDao = mocks.ruleDao,
            tariffPeriodDao = mockk(relaxed = true),
            costCalculator = mocks.costCalculator,
            adbVerdictMonitor = mocks.adbVerdictMonitor,
            telegramBackupSink = mockk(relaxed = true),
            autoBackupScheduler = mockk(relaxed = true),
            appStrings = com.bydmate.app.util.AppStrings(ctx),
            logTelegramSender = com.bydmate.app.diagnostics.LogTelegramSender(
                logRecorder, settingsRepo, mockk(relaxed = true), com.bydmate.app.util.AppStrings(ctx),
            ),
            vehicleKindMonitor = mocks.vehicleKindMonitor,
            llmConnectionCheck = LlmConnectionCheck(activeResolver, openRouterClient, settingsRepo),
            openCodeGoModels = openCodeGoModels,
        )
    }

    // --- Tests ---

    // QR / phone key intake writes the repository behind the ViewModel's back: the key flags must
    // follow without re-creating it, or the Chirp tile stays disabled and setTtsSource is a no-op.
    @Test fun `tts key flags follow a repository write without recreating the view model`() = runTest {
        val vm = buildViewModel(liveSettings = true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.googleApiKey)
        assertFalse(vm.uiState.value.minimaxKeySet)

        settingsRepo.setString(SettingsRepository.KEY_GOOGLE_API_KEY, "g-key")
        settingsRepo.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "or-key")
        settingsRepo.setString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "mm-key")
        settingsRepo.setString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "el-key")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals("g-key", state.googleApiKey)
        assertEquals("or-key", state.openRouterApiKey)
        assertTrue(state.minimaxKeySet)
        assertTrue(state.elevenLabsKeySet)

        settingsRepo.setString(SettingsRepository.KEY_GOOGLE_API_KEY, "")
        settingsRepo.setString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.googleApiKey)
        assertFalse(vm.uiState.value.minimaxKeySet)
        assertTrue("an untouched key is not cleared", vm.uiState.value.elevenLabsKeySet)
    }

    @Test fun `selecting a key-gated source becomes possible once an intake stores its key`() = runTest {
        val engine: com.bydmate.app.voice.TtsEngine = mockk(relaxed = true)
        val vm = buildViewModel(liveSettings = true, ttsEngine = engine)
        testDispatcher.scheduler.advanceUntilIdle()
        vm.setTtsSource("elevenlabs")
        assertFalse("rejected without a key", vm.uiState.value.ttsSource == "elevenlabs")
        io.mockk.verify(exactly = 0) { engine.prewarmNetwork("elevenlabs") }

        settingsRepo.setString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "el-key")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.setTtsSource("elevenlabs")

        assertEquals("elevenlabs", vm.uiState.value.ttsSource)
        io.mockk.verify(exactly = 1) { engine.prewarmNetwork("elevenlabs") }
    }

    @Test fun `listenOnlineVoice previews through speakPreview, never plain speak`() = runTest {
        val engine: com.bydmate.app.voice.TtsEngine = mockk(relaxed = true)
        val vm = buildViewModel(liveSettings = true, ttsEngine = engine)
        testDispatcher.scheduler.advanceUntilIdle()
        settingsRepo.setString(SettingsRepository.KEY_GOOGLE_API_KEY, "g-key")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.setVoiceLanguage("en")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.listenOnlineVoice(OnlineVoiceCatalog.GEMINI)
        testDispatcher.scheduler.advanceUntilIdle()

        io.mockk.verify(exactly = 1) { engine.speakPreview(com.bydmate.app.voice.VoiceLanguage.EN.previewPhrase) }
        io.mockk.verify(exactly = 0) { engine.speak(any()) }
        io.mockk.verify(atLeast = 1) { engine.prewarmNetwork("gemini") }
    }

    @Test fun `prewarmSelectedOnlineSource is a no-op while the offline voice is selected`() = runTest {
        val engine: com.bydmate.app.voice.TtsEngine = mockk(relaxed = true)
        val vm = buildViewModel(ttsEngine = engine)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setTtsSource("offline")
        vm.prewarmSelectedOnlineSource()

        io.mockk.verify(exactly = 0) { engine.prewarmNetwork(any<String>()) }
    }

    @Test fun `selecting the offline voice warms the local model, an online source does not`() = runTest {
        val engine: com.bydmate.app.voice.TtsEngine = mockk(relaxed = true)
        val vm = buildViewModel(liveSettings = true, ttsEngine = engine)
        settingsRepo.setString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "el-key")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setTtsSource("elevenlabs")
        assertEquals("elevenlabs", vm.uiState.value.ttsSource)
        io.mockk.verify(exactly = 0) { engine.warmUp() }

        vm.setTtsSource("offline")
        io.mockk.verify(exactly = 1) { engine.warmUp() }
    }

    @Test fun `applyCustomPreset fills name url and model but not the key`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomApiKey("existing-key")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.applyCustomPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals("DeepSeek", state.customName)
        assertEquals("https://api.deepseek.com/v1", state.customBaseUrl)
        assertEquals("deepseek-chat", state.customModel)
        assertEquals("existing-key", state.customApiKey)
    }

    @Test fun `selectPrimaryConn persists agent_primary_conn`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectPrimaryConn("google")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("google", vm.uiState.value.primaryConn)
        assertEquals("google", settingsDao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN])
    }

    @Test fun `selectFallbackConn empty clears fallback`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectFallbackConn("google")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.selectFallbackConn("")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", vm.uiState.value.fallbackConn)
        assertEquals("", settingsDao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN])
    }

    @Test fun `agentConnConfigured follows primary connection`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectPrimaryConn("custom")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(!vm.uiState.value.agentConnConfigured)

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("ck")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(!vm.uiState.value.agentConnConfigured) // the model is still missing

        vm.saveCustomModel("m")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.agentConnConfigured)
    }

    @Test fun `testConnection reports round trip on success`() = runTest {
        val conn = LlmConnection(id = "custom", label = "Своё", baseUrl = "https://api.example.com/v1", apiKey = "ck", model = "m")
        coEvery { llmConnectionResolver.get("custom") } returns conn
        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery { openRouterClient.chatRaw(conn.baseUrl, conn.apiKey, conn.model, any<JSONArray>(), null) } returns
            Result.success(message)

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.testConnection("custom")
        testDispatcher.scheduler.advanceUntilIdle()

        val result = vm.uiState.value.connTestResults["custom"]
        assertTrue(result != null)
        // Locale-agnostic: assert the "check_ok" branch ran (elapsed-seconds figure present),
        // not the "not configured" branch (Robolectric's default locale is en_US, not ru).
        assertTrue(result!!.contains(Regex("""\d+\.\d""")))
        assertEquals(null, vm.uiState.value.connTestRunning)
        coVerify { openRouterClient.chatRaw(conn.baseUrl, conn.apiKey, conn.model, any<JSONArray>(), null) }
    }

    @Test fun `testConnection on unconfigured connection reports not configured`() = runTest {
        coEvery { llmConnectionResolver.get("custom") } returns null

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.testConnection("custom")
        testDispatcher.scheduler.advanceUntilIdle()

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val expected = ctx.getString(com.bydmate.app.R.string.settings_conn_not_configured)
        assertEquals(expected, vm.uiState.value.connTestResults["custom"])
        assertEquals(null, vm.uiState.value.connTestRunning)
    }

    // --- Wave O T10 fix: default-fill race + model name ---

    @Test fun `saveOpenRouterApiKey default-fill does not clobber concurrent selectModel`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.openRouterModel)

        // Queue the save coroutine without running it yet
        vm.saveOpenRouterApiKey("sk-key")
        // Before the coroutine runs, user selects a model (sync state update + queued persist)
        vm.selectModel(OpenRouterModel(id = "meta/llama-4", name = "Llama 4", pricingPrompt = 0.0))
        // Now run both coroutines to completion
        testDispatcher.scheduler.advanceUntilIdle()

        // Default-fill must NOT have fired: user's explicit choice wins
        assertEquals("meta/llama-4", vm.uiState.value.openRouterModel)
        assertEquals("meta/llama-4", settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
    }

    @Test fun `saveOpenRouterApiKey default-fill sets openRouterModelName`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.openRouterModel)

        vm.saveOpenRouterApiKey("sk-key")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(SettingsViewModel.DEFAULT_OPENROUTER_MODEL, vm.uiState.value.openRouterModel)
        assertEquals("gemini-3.5-flash-lite", vm.uiState.value.openRouterModelName)
    }

    @Test fun `testConnection second tap while running is ignored`() = runTest {
        val conn = LlmConnection(id = "custom", label = "Своё", baseUrl = "https://api.example.com/v1", apiKey = "ck", model = "m")
        coEvery { llmConnectionResolver.get("custom") } returns conn
        val gate = CompletableDeferred<Unit>()
        coEvery { openRouterClient.chatRaw(any(), any(), any(), any<JSONArray>(), null) } coAnswers {
            gate.await()
            Result.success(JSONObject().put("role", "assistant").put("content", "готов"))
        }

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.testConnection("custom")
        testDispatcher.scheduler.runCurrent() // in flight, suspended on gate
        assertEquals("custom", vm.uiState.value.connTestRunning)

        vm.testConnection("custom") // second tap while running — must be ignored
        testDispatcher.scheduler.runCurrent()

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { openRouterClient.chatRaw(any(), any(), any(), any<JSONArray>(), null) }
    }

    // --- Wave O T10: default OpenRouter model ---

    @Test fun `saveOpenRouterApiKey with empty model auto-fills DEFAULT_OPENROUTER_MODEL`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.openRouterModel)

        vm.saveOpenRouterApiKey("sk-test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(SettingsViewModel.DEFAULT_OPENROUTER_MODEL, vm.uiState.value.openRouterModel)
        assertEquals(SettingsViewModel.DEFAULT_OPENROUTER_MODEL, settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
    }

    @Test fun `saveOpenRouterApiKey with existing model leaves model unchanged`() = runTest {
        val vm = buildViewModel()
        // Pre-populate model before loadSettings coroutine runs
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "my-chosen-model"
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("my-chosen-model", vm.uiState.value.openRouterModel)

        vm.saveOpenRouterApiKey("sk-test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("my-chosen-model", vm.uiState.value.openRouterModel)
        assertEquals("my-chosen-model", settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
    }

    @Test fun `saveOpenRouterApiKey persists the key trimmed`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveOpenRouterApiKey(" sk-or-v1-abc \n")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("sk-or-v1-abc", settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY])
    }

    // --- Wave O T11: custom connection model list + Russian network errors ---

    @Test fun `loadCustomModels fetches and stores model list`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://ai-gateway.vercel.sh/v1")
        vm.saveCustomApiKey("vercel-test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery {
            openRouterClient.fetchModelsFromUrl("https://ai-gateway.vercel.sh/v1", "vercel-test-key")
        } returns Result.success(listOf("openai/gpt-4o-mini", "openai/gpt-4o"))

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("openai/gpt-4o-mini", "openai/gpt-4o"), vm.uiState.value.customModelList)
        assertEquals(null, vm.uiState.value.customModelsError)
    }

    @Test fun `loadCustomModels with UnknownHostException shows Russian DNS error`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://bad-host.invalid/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery {
            openRouterClient.fetchModelsFromUrl("https://bad-host.invalid/v1", "test-key")
        } returns Result.failure(java.net.UnknownHostException("bad-host.invalid"))

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val expected = ctx.getString(com.bydmate.app.R.string.settings_error_dns)
        assertEquals(expected, vm.uiState.value.customModelsError)
        assertTrue(vm.uiState.value.customModelList.isEmpty())
    }

    // --- Wave O T11 fix round 1: unwrap causes + stale list ---

    @Test fun `loadCustomModels with wrapped UnknownHostException shows Russian DNS error`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://bad-host.invalid/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        // Wrapped exception: IOException("wrap", UnknownHostException(...))
        val wrapped = java.io.IOException("wrap", java.net.UnknownHostException("bad-host.invalid"))
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://bad-host.invalid/v1", "test-key")
        } returns Result.failure(wrapped)

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val expected = ctx.getString(com.bydmate.app.R.string.settings_error_dns)
        assertEquals(expected, vm.uiState.value.customModelsError)
    }

    @Test fun `loadCustomModels with LlmHttpException 403 shows HTTP 403 not LLM HTTP`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("bad-key")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "bad-key")
        } returns Result.failure(com.bydmate.app.data.remote.LlmHttpException(403))

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        val error = vm.uiState.value.customModelsError ?: ""
        assertTrue("error should contain 'HTTP 403': $error", error.contains("HTTP 403"))
        assertTrue("error must not contain 'LLM HTTP': $error", !error.contains("LLM HTTP"))
    }

    @Test fun `loadCustomModels on error clears stale model list`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        // First load succeeds — seeds the list
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "test-key")
        } returns Result.success(listOf("model-a", "model-b"))
        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("model-a", "model-b"), vm.uiState.value.customModelList)

        // Second load fails — stale list must be cleared immediately (while loading)
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "test-key")
        } returns Result.failure(java.io.IOException("timeout"))
        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("stale list must be empty on error", vm.uiState.value.customModelList.isEmpty())
        assertTrue("error must be set", vm.uiState.value.customModelsError != null)
    }

    @Test fun `saveCustomBaseUrl clears stale customModelList`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        // Seed a model list
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "test-key")
        } returns Result.success(listOf("model-x"))
        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("model-x"), vm.uiState.value.customModelList)

        // Change the URL — list must be cleared immediately
        vm.saveCustomBaseUrl("https://other-provider.com/v1")
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("model list must be cleared on URL change", vm.uiState.value.customModelList.isEmpty())
        assertEquals(null, vm.uiState.value.customModelsError)
    }

    // --- Step 4a: AssistantSettingsPort, loaded flag, reloadConnections ---

    @Test fun `SettingsViewModel implements AssistantSettingsPort and sets loaded once settings load`() = runTest {
        assertFalse(SettingsUiState().loaded)

        val vm = buildViewModel()
        val port: AssistantSettingsPort = vm
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.loaded)
        assertEquals(vm.uiState.value, port.settings.value)
    }

    @Test fun `reloadConnections picks up connection keys written behind ViewModel back`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.uiState.value.googleConfigured)

        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g"
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("g", vm.uiState.value.googleApiKey)
        assertTrue(vm.uiState.value.googleConfigured)
    }

    // --- Step 4c: per-connection check status ---

    @Test fun `loadSettings populates connChecks for configured connection and keeps unconfigured non-Ok`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        val fixedAt = 1_700_000_000_000L
        val checker = LlmConnectionCheck(LlmConnectionResolver(settingsRepo), openRouterClient, settingsRepo) { fixedAt }
        checker.markChecked(LlmConnectionResolver.ID_OPENROUTER, true)

        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            CheckStatus.Ok(fixedAt),
            vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER],
        )
        val googleStatus = vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE]
        assertTrue(googleStatus == null || googleStatus == CheckStatus.Unchecked)
    }

    @Test fun `testConnection updates connChecks to Ok on success and Failed on network error`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "sk-or-test",
                "openai/gpt-4o-mini",
                any<JSONArray>(),
                null,
            )
        } returns Result.success(message)

        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Ok)

        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "sk-or-test",
                "openai/gpt-4o-mini",
                any<JSONArray>(),
                null,
            )
        } returns Result.failure(java.io.IOException("network error"))

        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Failed)
    }

    @Test fun `reloadConnections invalidates connChecks when key changes in storage and picks up new markChecked`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-old"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        val oldAt = 1_700_000_000_000L
        LlmConnectionCheck(LlmConnectionResolver(settingsRepo), openRouterClient, settingsRepo) { oldAt }
            .markChecked(LlmConnectionResolver.ID_OPENROUTER, true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(CheckStatus.Ok(oldAt), vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])

        // Key changes in storage behind the ViewModel's back (as KeyIntake does).
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-new"
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])

        val newAt = 1_700_000_123_000L
        LlmConnectionCheck(LlmConnectionResolver(settingsRepo), openRouterClient, settingsRepo) { newAt }
            .markChecked(LlmConnectionResolver.ID_OPENROUTER, true)
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Ok(newAt), vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])
    }

    // --- C5: invalidate connChecks & clear connTestResults on edits / reload ---

    private fun seedCheckedCustom(vm: SettingsViewModel) {
        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("ck-1")
        vm.saveCustomModel("m-1")
        testDispatcher.scheduler.advanceUntilIdle()
        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw("https://api.example.com/v1", "ck-1", "m-1", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_CUSTOM)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `selectModel invalidates openrouter connChecks and clears openrouter connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "sk-or-test",
                "openai/gpt-4o-mini",
                any<JSONArray>(),
                null,
            )
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))

        vm.selectModel(OpenRouterModel(id = "anthropic/claude-sonnet", name = "Claude Sonnet", pricingPrompt = 0.0))
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test fun `saveCustomApiKey invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.saveCustomApiKey("k2")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `saveCustomBaseUrl invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.saveCustomBaseUrl("https://other/v1")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `saveCustomModel invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.saveCustomModel("m2")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `applyCustomPreset invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.applyCustomPreset("Other", "https://other/v1", "m2")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `reloadConnections clears connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.connTestResults.isEmpty())
    }

    // --- D1: deleteConnKey ---

    @Test fun `deleteConnKey clears openrouter key, keeps model, sets Unchecked, and removes test line`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-1"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "m1"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(LlmConnectionResolver.OPENROUTER_BASE_URL, "sk-1", "m1", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))

        vm.deleteConnKey(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY])
        assertEquals("m1", settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
        assertEquals("", vm.uiState.value.openRouterApiKey)
        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test fun `deleteConnKey clears google key, keeps model, sets Unchecked, and removes test line`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(LlmConnectionResolver.GOOGLE_BASE_URL, "g-1", "gemini-x", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_GOOGLE)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_GOOGLE))

        vm.deleteConnKey(LlmConnectionResolver.ID_GOOGLE)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY])
        assertEquals("gemini-x", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        assertEquals("", vm.uiState.value.googleApiKey)
        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_GOOGLE))
    }

    // --- D2: testAgentModel names active primary model ---

    @Test fun `testAgentModel with Google primary names google model and not openRouterModel`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = LlmConnectionResolver.ID_GOOGLE
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "or-model"
        testDispatcher.scheduler.advanceUntilIdle()

        val output = mockk<TurnOutput> {
            every { outcome } returns TurnOutcome.COMPLETED
            every { finalReply } returns "Заряд 80%"
            every { failure } returns null
        }
        coEvery { assistantEngine.startTurn(any()) } returns output
        vm.testAgentModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val result = vm.uiState.value.modelTestResult ?: ""
        assertTrue("Expected modelTestResult to contain gemini-x, got: $result", result.contains("gemini-x"))
        assertFalse("Expected modelTestResult not to contain or-model, got: $result", result.contains("or-model"))
    }

    // --- F3: chooseOfflineVoice ---

    @Test fun `chooseOfflineVoice keeps current voice and starts download when chosen voice is not ready`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        voicePrefs.edit().putString("tts_voice", "irina").putString("tts_source", TtsRouter.OFFLINE).apply()

        val tts = mockk<TtsModelManager>(relaxed = true)
        val ruslan = TtsVoiceCatalog.byId("ruslan")
        val gate = CompletableDeferred<Unit>()
        every { tts.isReady(any()) } returns false
        every { tts.isReady(TtsVoiceCatalog.byId("irina")) } returns true
        coEvery { tts.download(ruslan, any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }

        val vm = buildViewModel(ttsModelManager = tts)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.chooseOfflineVoice("ruslan")
        testDispatcher.scheduler.runCurrent()

        assertEquals("irina", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        assertEquals("irina", voicePrefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, voicePrefs.getString("tts_source", null))
        coVerify(exactly = 1) { tts.download(ruslan, any()) }

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
    }

    @Test fun `chooseOfflineVoice selects ready voice immediately without starting download`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        voicePrefs.edit().putString("tts_voice", "irina").putString("tts_source", TtsRouter.OFFLINE).apply()

        val tts = mockk<TtsModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns true

        val vm = buildViewModel(ttsModelManager = tts)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.chooseOfflineVoice("ruslan")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("ruslan", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        assertEquals("ruslan", voicePrefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, voicePrefs.getString("tts_source", null))
        coVerify(exactly = 0) { tts.download(any(), any()) }
    }

    @Test fun `chooseOfflineVoice switches source from gemini to OFFLINE when chosen voice is ready`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        voicePrefs.edit().putString("tts_voice", "irina").putString("tts_source", "gemini").apply()

        val tts = mockk<TtsModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns true

        val vm = buildViewModel(ttsModelManager = tts)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.chooseOfflineVoice("ruslan")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("ruslan", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        assertEquals("ruslan", voicePrefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, voicePrefs.getString("tts_source", null))
        coVerify(exactly = 0) { tts.download(any(), any()) }
    }

    // --- P5 (Section 4.20): assistant behaviour setters, migrations, Google model ---

    /** Clears the shared `voice` prefs so migration markers/defaults start from a clean slate. */
    private fun clearedVoicePrefs(): android.content.SharedPreferences {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return prefs
    }

    @Test fun `loadSettings migrates legacy idle window and close flag into the new fields`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        voicePrefs.edit()
            .putBoolean(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
            .putString(AssistantSettings.KEY_REASONING_EFFORT, "low")
            .putInt(AssistantSettings.KEY_MEMORY_MAX_FACTS, 12)
            .commit()

        val vm = buildViewModel(assistantSettingsWithRepository = true)
        // Seeded after construction but before the queued load runs, like the real upgrade path
        // where the legacy Room value already exists when Settings first opens.
        settingsDao.map[SettingsRepository.KEY_SESSION_RESUME_WINDOW_SEC] = "2700"
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(45, state.assistantIdleMinutes)
        assertEquals(0, state.assistantFollowUpSec)
        assertEquals(ReasoningEffort.LOW, state.assistantReasoningEffort)
        assertEquals(12, state.memory.maxFacts)
        assertEquals(AssistantSettings.DEFAULT_CARD_SECONDS, state.assistantCardSeconds)
        assertEquals(ReplyStyle.BRIEF, state.assistantReplyStyle)
        assertEquals(CardTextSize.STANDARD, state.assistantCardTextSize)
        assertTrue(state.assistantWaitCue)
        assertTrue(state.assistantEarlierToday)
        assertTrue(state.assistantCards)
        assertFalse(state.assistantConfirmAllCalls)
        assertTrue(state.assistantAnnounceCalls)
        assertEquals(45, voicePrefs.getInt(AssistantSettings.KEY_IDLE_MINUTES, -1))
        assertEquals(0, voicePrefs.getInt(AssistantSettings.KEY_FOLLOW_UP_SEC, -1))
    }

    @Test fun `loadSettings keeps an existing follow-up value over the legacy close flag`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        voicePrefs.edit()
            .putBoolean(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
            .putInt(AssistantSettings.KEY_FOLLOW_UP_SEC, 15)
            .commit()

        val vm = buildViewModel(assistantSettingsWithRepository = true)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(15, vm.uiState.value.assistantFollowUpSec)
    }

    @Test fun `assistant enum setters persist through AssistantSettings and update state`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantReasoningEffort(ReasoningEffort.MEDIUM)
        vm.setAssistantReplyStyle(ReplyStyle.NORMAL)
        vm.setAssistantCardTextSize(CardTextSize.LARGE)

        val state = vm.uiState.value
        assertEquals(ReasoningEffort.MEDIUM, state.assistantReasoningEffort)
        assertEquals(ReplyStyle.NORMAL, state.assistantReplyStyle)
        assertEquals(CardTextSize.LARGE, state.assistantCardTextSize)
        assertEquals("medium", voicePrefs.getString(AssistantSettings.KEY_REASONING_EFFORT, null))
        assertEquals("normal", voicePrefs.getString(AssistantSettings.KEY_REPLY_STYLE, null))
        assertEquals("large", voicePrefs.getString(AssistantSettings.KEY_CARD_TEXT_SIZE, null))

        val reread = AssistantSettings(voicePrefs)
        assertEquals(ReasoningEffort.MEDIUM, reread.reasoningEffortSetting())
        assertEquals(ReplyStyle.NORMAL, reread.replyStyle())
        assertEquals(CardTextSize.LARGE, reread.cardTextSize())
    }

    @Test fun `settings ui state defaults the assistant card position to below`() {
        assertEquals(AssistantCardPosition.BELOW, SettingsUiState().assistantCardPosition)
    }

    @Test fun `loadSettings restores the stored assistant card position`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        voicePrefs.edit()
            .putString(AssistantSettings.KEY_CARD_POSITION, "left")
            .commit()

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(AssistantCardPosition.LEFT, vm.uiState.value.assistantCardPosition)
    }

    @Test fun `loadSettings falls back to below for an unknown stored card position`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        voicePrefs.edit()
            .putString(AssistantSettings.KEY_CARD_POSITION, "diagonal")
            .commit()

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(AssistantCardPosition.BELOW, vm.uiState.value.assistantCardPosition)
    }

    @Test fun `setAssistantCardPosition persists every position and updates state`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        for (position in AssistantCardPosition.entries) {
            vm.setAssistantCardPosition(position)

            assertEquals(position, vm.uiState.value.assistantCardPosition)
            assertEquals(position.wire, voicePrefs.getString(AssistantSettings.KEY_CARD_POSITION, null))
            assertEquals(position, AssistantSettings(voicePrefs).cardPosition())
        }
    }

    @Test fun `setAssistantCardPosition leaves sibling assistant settings untouched`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantCardTextSize(CardTextSize.LARGE)
        vm.setAssistantReplyStyle(ReplyStyle.NORMAL)
        vm.setAssistantWaitCue(false)
        val before = vm.uiState.value

        // Repeatedly setting the same position must stay a pure copy of that one field.
        vm.setAssistantCardPosition(AssistantCardPosition.RIGHT)
        vm.setAssistantCardPosition(AssistantCardPosition.RIGHT)

        assertEquals(
            before.copy(assistantCardPosition = AssistantCardPosition.RIGHT),
            vm.uiState.value,
        )
        // Persistence purity too: the stored sibling keys must survive the card setter.
        assertEquals("large", voicePrefs.getString(AssistantSettings.KEY_CARD_TEXT_SIZE, null))
        assertEquals("normal", voicePrefs.getString(AssistantSettings.KEY_REPLY_STYLE, null))
        assertFalse(voicePrefs.getBoolean(AssistantSettings.KEY_WAIT_CUE, true))
        assertEquals("right", voicePrefs.getString(AssistantSettings.KEY_CARD_POSITION, null))
        val reread = AssistantSettings(voicePrefs)
        assertEquals(CardTextSize.LARGE, reread.cardTextSize())
        assertEquals(ReplyStyle.NORMAL, reread.replyStyle())
    }

    @Test fun `applySetupPreset reload reflects a changed stored card position`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val downloadDir = tmp.newFolder("preset-reload")
        val presetFile = File(downloadDir, "bydmate_setup_miles.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(name = "Miles", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("miles"))),
                    "4.6.0",
                ),
            )
        }
        val runtime = mockk<SetupPresetRuntime>(relaxed = true) {
            every { readEnvironment() } returns SetupEnvironment()
        }
        coEvery { runtime.readSnapshot() } returns mapOf(SetupField.APP_UNITS to SetupValue.Str("km"))
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(runtime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(AssistantCardPosition.BELOW, vm.uiState.value.assistantCardPosition)

        // The preset apply path re-runs loadSettings(); a stored position changed behind the
        // ViewModel's back (as a real preset voice-prefs write would) must surface afterwards.
        voicePrefs.edit().putString(AssistantSettings.KEY_CARD_POSITION, "above").commit()
        vm.pickPresetFile(presetFile)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue("preset preview must be ready before apply", vm.uiState.value.presetPreview != null)

        vm.applySetupPreset()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(AssistantCardPosition.ABOVE, vm.uiState.value.assistantCardPosition)
    }

    @Test fun `assistant numeric setters clamp and normalize through AssistantSettings`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantIdleMinutes(600)
        assertEquals(60, vm.uiState.value.assistantIdleMinutes)
        assertEquals(60, voicePrefs.getInt(AssistantSettings.KEY_IDLE_MINUTES, -1))
        vm.setAssistantIdleMinutes(0)
        assertEquals(2, vm.uiState.value.assistantIdleMinutes)
        assertEquals(2, voicePrefs.getInt(AssistantSettings.KEY_IDLE_MINUTES, -1))
        vm.setAssistantIdleMinutes(30)
        assertEquals(30, vm.uiState.value.assistantIdleMinutes)

        vm.setAssistantFollowUpSec(3)
        assertEquals(8, vm.uiState.value.assistantFollowUpSec)
        assertEquals(8, voicePrefs.getInt(AssistantSettings.KEY_FOLLOW_UP_SEC, -1))
        vm.setAssistantFollowUpSec(0)
        assertEquals(0, vm.uiState.value.assistantFollowUpSec)
        vm.setAssistantFollowUpSec(15)
        assertEquals(15, vm.uiState.value.assistantFollowUpSec)

        vm.setAssistantCardSeconds(99)
        assertEquals(15, vm.uiState.value.assistantCardSeconds)
        assertEquals(15, voicePrefs.getInt(AssistantSettings.KEY_CARD_SECONDS, -1))
        vm.setAssistantCardSeconds(30)
        assertEquals(30, vm.uiState.value.assistantCardSeconds)
        assertEquals(30, voicePrefs.getInt(AssistantSettings.KEY_CARD_SECONDS, -1))
    }

    @Test fun `long wait and spoken offer toggles load on by default and persist off`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.assistantQuestionLongWait)
        assertTrue(vm.uiState.value.assistantSpeakerSeats)
        assertTrue(vm.uiState.value.messagesOfferAloud)

        vm.setAssistantQuestionLongWait(false)
        vm.setAssistantSpeakerSeats(false)
        vm.setMessagesOfferAloud(false)

        assertFalse(vm.uiState.value.assistantQuestionLongWait)
        assertFalse(vm.uiState.value.messagesOfferAloud)
        assertFalse(vm.uiState.value.assistantSpeakerSeats)
        assertFalse(AssistantSettings.speakerSeatsEnabledFromPrefs(voicePrefs))
        assertFalse(AssistantSettings(voicePrefs).questionLongWait())
        assertFalse(AssistantSettings(voicePrefs).messagesOfferAloud())
        val reloaded = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(reloaded.uiState.value.assistantQuestionLongWait)
        assertFalse(reloaded.uiState.value.assistantSpeakerSeats)
        assertFalse(reloaded.uiState.value.messagesOfferAloud)
    }

    @Test fun `read-out length loads a stored old value as its new choice and keeps the full message`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        voicePrefs.edit().putInt(AssistantSettings.KEY_MESSAGES_READ_CHARS, 800).commit()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1200, vm.uiState.value.messagesReadChars)

        vm.setMessagesReadChars(AssistantSettings.MESSAGES_READ_CHARS_FULL)

        assertEquals(AssistantSettings.MESSAGES_READ_CHARS_FULL, vm.uiState.value.messagesReadChars)
        assertEquals(AssistantSettings.MESSAGES_READ_CHARS_FULL, AssistantSettings(voicePrefs).messagesReadChars())
    }

    @Test fun `assistant boolean setters persist through AssistantSettings and update state`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setAssistantWaitCue(false)
        vm.setAssistantEarlierToday(false)
        vm.setAssistantCards(false)
        vm.setAssistantConfirmAllCalls(true)
        vm.setAssistantAnnounceCalls(false)

        val state = vm.uiState.value
        assertFalse(state.assistantWaitCue)
        assertFalse(state.assistantEarlierToday)
        assertFalse(state.assistantCards)
        assertTrue(state.assistantConfirmAllCalls)
        assertFalse(state.assistantAnnounceCalls)
        assertFalse(voicePrefs.getBoolean(AssistantSettings.KEY_WAIT_CUE, true))
        assertFalse(voicePrefs.getBoolean(AssistantSettings.KEY_EARLIER_TODAY, true))
        assertFalse(voicePrefs.getBoolean(AssistantSettings.KEY_CARDS, true))
        assertTrue(voicePrefs.getBoolean(AssistantSettings.KEY_CONFIRM_ALL_CALLS, false))
        assertFalse(voicePrefs.getBoolean(AssistantSettings.KEY_ANNOUNCE_CALLS, true))

        val reread = AssistantSettings(voicePrefs)
        assertFalse(reread.waitCueEnabled())
        assertFalse(reread.earlierTodayEnabled())
        assertFalse(reread.cardsEnabled())
        assertTrue(reread.confirmAllCalls())
        assertFalse(reread.announceCalls())
    }

    @Test fun `capture navigator text setter persists starts and stops the holder`() = runTest {
        // D4.4: the setter stores the pref, starts/stops the in-memory holder, and the
        // uiState flag follows the holder (the holder owns the 15-minute auto-off).
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse("off by default", vm.uiState.value.captureNavigatorText)

        vm.setCaptureNavigatorText(true)
        assertTrue(vm.uiState.value.captureNavigatorText)
        assertTrue(voicePrefs.getBoolean(AssistantSettings.KEY_CAPTURE_NAVIGATOR_TEXT, false))
        assertTrue("enabling starts the holder", NavigatorTextCapture.isActive())

        vm.setCaptureNavigatorText(false)
        assertFalse(vm.uiState.value.captureNavigatorText)
        assertFalse(voicePrefs.getBoolean(AssistantSettings.KEY_CAPTURE_NAVIGATOR_TEXT, true))
        assertFalse("disabling stops the holder", NavigatorTextCapture.isActive())
    }

    @Test fun `a stored capture opt-in with an inactive holder is healed off on load`() = runTest {
        // Process restart / auto-off: the in-memory holder is off, so the pref self-heals
        // to false and the toggle reads off instead of lying.
        val voicePrefs = clearedVoicePrefs()
        NavigatorTextCapture.resetForTest()
        AssistantSettings(voicePrefs).setCaptureNavigatorText(true)

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.uiState.value.captureNavigatorText)
        assertFalse(
            "the pref heals back to false",
            voicePrefs.getBoolean(AssistantSettings.KEY_CAPTURE_NAVIGATOR_TEXT, true),
        )
    }

    @Test fun `setMemoryMaxFacts accepts in-range limits and rejects out-of-range ones unchanged`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(AssistantSettings.DEFAULT_MEMORY_MAX_FACTS, vm.uiState.value.memory.maxFacts)

        assertTrue(vm.setMemoryMaxFacts(7))
        assertEquals(7, vm.uiState.value.memory.maxFacts)
        assertEquals(7, voicePrefs.getInt(AssistantSettings.KEY_MEMORY_MAX_FACTS, -1))

        assertFalse(vm.setMemoryMaxFacts(AssistantSettings.MIN_MEMORY_MAX_FACTS - 1))
        assertFalse(vm.setMemoryMaxFacts(AssistantSettings.MAX_MEMORY_MAX_FACTS + 1))
        assertEquals(7, vm.uiState.value.memory.maxFacts)
        assertEquals(7, voicePrefs.getInt(AssistantSettings.KEY_MEMORY_MAX_FACTS, -1))
    }

    @Test fun `saveGoogleModel persists the model and invalidates the google connection check`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(LlmConnectionResolver.GOOGLE_BASE_URL, "g-1", "gemini-x", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_GOOGLE)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_GOOGLE))

        vm.saveGoogleModel("gemini-y")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("gemini-y", vm.uiState.value.googleModel)
        assertEquals("gemini-y", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_GOOGLE))
    }

    @Test fun `saveGoogleModel blank stores empty so the resolver falls back to the default model`() = runTest {
        val voicePrefs = clearedVoicePrefs()
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveGoogleModel("")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", vm.uiState.value.googleModel)
        assertEquals("", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        val resolved = LlmConnectionResolver(settingsRepo).get(LlmConnectionResolver.ID_GOOGLE)
        assertEquals(LlmConnectionResolver.DEFAULT_GOOGLE_MODEL, resolved?.model)
        assertEquals("gemini-3.5-flash-lite", resolved?.model)
        assertEquals(
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
            AssistantSettings(voicePrefs, settingsRepo).googleModel(),
        )
    }

    // --- C4.8 debounce: the field follows keystrokes, writes land once after a pause ---

    @Test fun `rapid google model edits write once with the trimmed final value after the pause`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()
        settingsDao.writtenValues.clear()

        vm.saveGoogleModel("g")
        assertEquals("g", vm.uiState.value.googleModel)
        testDispatcher.scheduler.advanceTimeBy(399)
        testDispatcher.scheduler.runCurrent()
        assertEquals("no write before the pause elapses", "gemini-x", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])

        vm.saveGoogleModel("  gemini-final  ")
        assertEquals("the field shows the raw edit at once", "  gemini-final  ", vm.uiState.value.googleModel)
        testDispatcher.scheduler.advanceTimeBy(399)
        testDispatcher.scheduler.runCurrent()
        assertEquals("the superseded edit must never land", "gemini-x", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])

        testDispatcher.scheduler.advanceTimeBy(1)
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("gemini-final", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        assertEquals(
            "only the final trimmed value is ever written",
            listOf("gemini-final"),
            settingsDao.writtenValues.filter { it.first == SettingsRepository.KEY_GOOGLE_MODEL }.map { it.second },
        )
    }

    @Test fun `testConnection flushes a pending google model before probing`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()

        var probedModel: String? = null
        coEvery {
            openRouterClient.chatRaw(LlmConnectionResolver.GOOGLE_BASE_URL, "g-1", any<String>(), any<JSONArray>(), null)
        } coAnswers {
            probedModel = thirdArg()
            Result.success(JSONObject().put("role", "assistant").put("content", "ok"))
        }

        vm.saveGoogleModel("gemini-new")
        vm.testConnection(LlmConnectionResolver.ID_GOOGLE)
        // Well inside the debounce window: the flush must already have persisted and probed.
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.runCurrent()

        assertEquals("gemini-new", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        assertEquals("the probe runs against the model on screen", "gemini-new", probedModel)

        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE] is CheckStatus.Ok)
    }

    @Test fun `a newer google model write never lands before an in-flight older write`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()
        settingsDao.writtenValues.clear()

        val gate = CompletableDeferred<Unit>()
        settingsDao.setGates += gate

        vm.saveGoogleModel("first-model")
        testDispatcher.scheduler.advanceTimeBy(400)
        testDispatcher.scheduler.runCurrent()
        assertTrue(
            "the first write is in flight inside the gated store",
            settingsDao.writtenValues.none { it.first == SettingsRepository.KEY_GOOGLE_MODEL },
        )

        vm.saveGoogleModel("second-model")
        testDispatcher.scheduler.advanceTimeBy(400)
        testDispatcher.scheduler.runCurrent()
        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("second-model", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        assertEquals(
            "serialized writes land oldest first, so the newest edit wins",
            listOf("first-model", "second-model"),
            settingsDao.writtenValues.filter { it.first == SettingsRepository.KEY_GOOGLE_MODEL }.map { it.second },
        )
    }

    @Test fun `clearing the ViewModel flushes a pending google model edit`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()
        vm.ioDispatcher = testDispatcher

        vm.saveGoogleModel("gemini-cleared")
        val onCleared = SettingsViewModel::class.java.getDeclaredMethod("onCleared")
        onCleared.isAccessible = true
        onCleared.invoke(vm)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            "an edit inside the debounce window survives leaving Settings",
            "gemini-cleared",
            settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL],
        )
    }

    // --- OpenCode Go slot (plan A-T) ---

    @Test fun `reloadConnections loads the opencode go key and model into state`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL] = "kimi-k3"
        testDispatcher.scheduler.advanceUntilIdle()

        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals("oc-key", state.openCodeGoApiKey)
        assertEquals("kimi-k3", state.openCodeGoModel)
        assertTrue(state.openCodeGoConfigured)
    }

    @Test fun `selectPrimaryConn persists opencode go as primary`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectPrimaryConn(LlmConnectionResolver.ID_OPENCODE_GO)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(LlmConnectionResolver.ID_OPENCODE_GO, vm.uiState.value.primaryConn)
        assertEquals(
            LlmConnectionResolver.ID_OPENCODE_GO,
            settingsDao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN],
        )
        assertTrue("key alone configures the slot (default model)", vm.uiState.value.agentConnConfigured)
    }

    @Test fun `selectOpenCodeGoModel persists the model and clears the slot test result`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        testDispatcher.scheduler.advanceUntilIdle()
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        // Seed a slot test result so the clearing below is actually exercised.
        val message = JSONObject().put("role", "assistant").put("content", "ready")
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENCODE_GO_BASE_URL,
                "oc-key",
                LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL,
                any<JSONArray>(),
                null,
                any(),
                any(),
            )
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_OPENCODE_GO)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(
            vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENCODE_GO] is CheckStatus.Ok,
        )
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENCODE_GO))

        vm.selectOpenCodeGoModel("mimo-v2.6-pro")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("mimo-v2.6-pro", vm.uiState.value.openCodeGoModel)
        assertEquals("mimo-v2.6-pro", settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL])
        assertEquals(
            "chat-completions",
            settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL],
        )
        assertFalse(vm.uiState.value.showOpenCodeGoModelPicker)
        assertFalse(
            vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENCODE_GO),
        )
        // The new model changes the check fingerprint, so the stored Ok no longer applies.
        assertEquals(
            CheckStatus.Unchecked,
            vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENCODE_GO],
        )
    }

    @Test fun `selectOpenCodeGoModel resolves the protocol from loaded models over the pinned list`() = runTest {
        val models = mockk<OpenCodeGoModels>(relaxed = true)
        // The loaded protocol (RESPONSES) deliberately differs from the pinned protocol for the
        // same id (CHAT_COMPLETIONS), so this test fails if the loaded list is ever ignored.
        val loaded = listOf(
            OpenCodeGoModel("glm-5.3-flash", "GLM-5.3-Flash", LlmWireProtocol.RESPONSES),
        )
        coEvery { models.fetch("oc-key") } returns loaded
        val vm = buildViewModel(useRealResolver = true, openCodeGoModels = models)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        testDispatcher.scheduler.advanceUntilIdle()
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()
        vm.showOpenCodeGoModelPicker()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(loaded, vm.uiState.value.openCodeGoModels)

        vm.selectOpenCodeGoModel("glm-5.3-flash")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("glm-5.3-flash", settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL])
        assertEquals(
            "responses",
            settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL],
        )
    }

    @Test fun `selectOpenCodeGoModel falls back to the pinned protocol then to chat default`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        testDispatcher.scheduler.advanceUntilIdle()
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        // Not in the (never loaded) picker list: the pinned catalog supplies the protocol.
        vm.selectOpenCodeGoModel("gemini-4-argon")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("gemini-4-argon", settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL])
        assertEquals(
            "generate-content",
            settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL],
        )

        // Unknown anywhere: the stored protocol is the chat-completions default.
        vm.selectOpenCodeGoModel("totally-unknown-model")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(
            "totally-unknown-model",
            settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL],
        )
        assertEquals(
            "chat-completions",
            settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL],
        )
    }

    @Test fun `showOpenCodeGoModelPicker fetches models with the stored key`() = runTest {
        val models = mockk<OpenCodeGoModels>(relaxed = true)
        val fetched = listOf(
            OpenCodeGoModel("glm-5.3-flash", "GLM-5.3-Flash", LlmWireProtocol.CHAT_COMPLETIONS),
            OpenCodeGoModel("kimi-k3", "Kimi K3", LlmWireProtocol.CHAT_COMPLETIONS),
        )
        coEvery { models.fetch("oc-key") } returns fetched
        val vm = buildViewModel(useRealResolver = true, openCodeGoModels = models)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        testDispatcher.scheduler.advanceUntilIdle()
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.showOpenCodeGoModelPicker()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(fetched, vm.uiState.value.openCodeGoModels)
        assertFalse(vm.uiState.value.openCodeGoModelsLoading)
        coVerify(exactly = 1) { models.fetch("oc-key") }
    }

    @Test fun `showOpenCodeGoModelPicker without a key never fetches`() = runTest {
        val models = mockk<OpenCodeGoModels>(relaxed = true)
        val vm = buildViewModel(openCodeGoModels = models)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.showOpenCodeGoModelPicker()
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.uiState.value.showOpenCodeGoModelPicker)
        coVerify(exactly = 0) { models.fetch(any()) }
    }

    @Test fun `deleteConnKey clears the opencode go key but preserves its model`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY] = "oc-key"
        settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL] = "kimi-k3"
        testDispatcher.scheduler.advanceUntilIdle()
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.deleteConnKey(LlmConnectionResolver.ID_OPENCODE_GO)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", vm.uiState.value.openCodeGoApiKey)
        assertEquals("", settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_API_KEY])
        assertEquals("kimi-k3", settingsDao.map[SettingsRepository.KEY_OPENCODE_GO_MODEL])
        assertFalse(vm.uiState.value.openCodeGoConfigured)
    }

    // Chirp 3: HD is hidden (Cloud TTS rejects API keys): never selectable, a stored choice migrates.
    @Test fun `hidden chirp cannot be selected even with a google key`() = runTest {
        val vm = buildViewModel(useRealResolver = true, liveSettings = true)
        testDispatcher.scheduler.advanceUntilIdle()
        settingsRepo.setString(SettingsRepository.KEY_GOOGLE_API_KEY, "g-key")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setTtsSource(OnlineVoiceCatalog.CHIRP)

        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
    }

    @Test fun `a stored chirp source loads as gemini`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).edit().putString("tts_source", "chirp").commit()
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(OnlineVoiceCatalog.GEMINI, vm.uiState.value.ttsSource)
    }
}
