package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.camera.BlindSpotController
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.autoservice.AdbRestoreManager
import com.bydmate.app.data.autoservice.AdbRestorePreferencesImpl
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.autoservice.CloudOverWifiManager
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.charging.CatchUpJournal
import com.bydmate.app.data.charging.ChargingStateStore
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.ChargeSummary
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.push.FidPushChannel
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.telegram.TelegramReporter
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.local.dao.VehicleWriteLogDao
import com.bydmate.app.data.vehicle.WindowChannelStore
import com.bydmate.app.data.vehicle.WriteAllowlist
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.diagnostics.LogTelegramSender
import com.bydmate.app.diagnostics.TraceRecorder
import com.bydmate.app.hud.HudController
import com.bydmate.app.media.ClusterMusicBridge
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceModelDownloads
import com.bydmate.app.voice.VoiceSamples
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Dutch offline voices ship no packaged preview sample: [SettingsViewModel.listenOfflineVoice]
 * must fall back to live synthesis of the Dutch preview phrase once the voice is downloaded,
 * and stay silent otherwise. Mirrors the [SettingsViewModelTest] rig without touching it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsListenOfflineVoiceTest {

    @get:Rule val trace = TraceRecorder()

    private val testDispatcher = StandardTestDispatcher()
    private val seatChannelStore: com.bydmate.app.data.vehicle.SeatChannelStore = mockk(relaxed = true)
    private val windowChannelStore: WindowChannelStore = mockk(relaxed = true)
    private val helperClient: HelperClient = mockk(relaxed = true)
    private val helperBootstrap: HelperBootstrap = mockk(relaxed = true)
    private val assistantEngine: AssistantEngine = mockk(relaxed = true)
    private val energyDataDeadDetector: EnergyDataDeadDetector = mockk(relaxed = true)

    private val ruleDao: RuleDao by lazy { mockk<RuleDao>(relaxed = true) }
    private val automationEngine: AutomationEngine by lazy { mockk(relaxed = true) }
    private val hudController: HudController by lazy { mockk(relaxed = true) }
    private val blindSpotController: BlindSpotController by lazy { mockk(relaxed = true) }
    private val clusterMusicBridge: ClusterMusicBridge by lazy { mockk(relaxed = true) }
    private val splitPreferences: SplitPreferences by lazy { mockk(relaxed = true) }
    private val splitSessionManager: SplitSessionManager by lazy { mockk(relaxed = true) }
    private val cloudOverWifiManager: CloudOverWifiManager by lazy { mockk(relaxed = true) }
    private val telegramReporter: TelegramReporter by lazy { mockk(relaxed = true) }
    private val vehicleWriteLogDao: VehicleWriteLogDao by lazy { mockk(relaxed = true) }
    private val fidPushChannel: FidPushChannel by lazy { mockk(relaxed = true) }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ApplicationProvider.getApplicationContext<Context>()).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeSettingsDao : SettingsDao {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = map[key]
        override suspend fun getMany(keys: List<String>): List<SettingEntity> =
            keys.mapNotNull { k -> map[k]?.let { SettingEntity(k, it) } }
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun set(entity: SettingEntity) { map[entity.key] = entity.value ?: "" }
        override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
    }

    private open class StubTripDao : TripDao {
        override suspend fun insert(trip: TripEntity): Long = 0L
        override suspend fun update(trip: TripEntity): Unit = Unit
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
        override suspend fun deleteById(id: Long): Unit = Unit
        override suspend fun deleteZeroKmTrips(): Int = 0
        override suspend fun fillOdometerIfEmpty(id: Long, startKm: Double?, endKm: Double?): Int = 0
        override suspend fun getRecentForEma(limit: Int): List<TripEntity> = emptyList()
        override suspend fun getRecentForEmaFiltered(minKm: Double, limit: Int): List<TripEntity> = emptyList()
        override fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats> = flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
        override fun observeHasDrivingTripInRange(from: Long, to: Long, minKm: Double, maxKm: Double): Flow<Boolean> = flowOf(false)
    }

    private class StubTripPointDao : TripPointDao {
        override suspend fun insertAll(points: List<TripPointEntity>): Unit = Unit
        override suspend fun getByTripId(tripId: Long): List<TripPointEntity> = emptyList()
        override suspend fun getCount(): Int = 0
        override suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int = 0
        override suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int = 0
        override suspend fun deleteByTripId(tripId: Long): Int = 0
    }

    private open class StubChargeDao : ChargeDao {
        override suspend fun insert(charge: ChargeEntity): Long = 0L
        override suspend fun update(charge: ChargeEntity): Unit = Unit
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
        override suspend fun delete(charge: ChargeEntity): Unit = Unit
    }

    private class StubIdleDrainDao : IdleDrainDao {
        override suspend fun insert(drain: IdleDrainEntity): Long = 0L
        override suspend fun update(drain: IdleDrainEntity): Unit = Unit
        override suspend fun getCount(): Int = 0
        override suspend fun getAll(): List<IdleDrainEntity> = emptyList()
        override suspend fun deleteAll(): Unit = Unit
        override suspend fun getKwhSince(since: Long): Double = 0.0
        override suspend fun getHoursSince(since: Long): Double = 0.0
        override suspend fun getKwhBetween(from: Long, to: Long): Double = 0.0
        override suspend fun getSince(since: Long): List<IdleDrainEntity> = emptyList()
    }

    private lateinit var settingsDao: FakeSettingsDao
    private lateinit var settingsRepo: SettingsRepository

    private var exportCostCalculator: com.bydmate.app.domain.cost.CostCalculator? = null
    private var vehicleKind: com.bydmate.app.data.nativestack.VehicleKind? = null
    private var tariffPeriodDaoOverride: TariffPeriodDao? = null
    private lateinit var logTelegramSender: LogTelegramSender
    private var logRecorderState: MutableStateFlow<LogRecorder.State>? = null

    private var backupManager: BackupManager = mockk(relaxed = true)
    private var telegramBackupSink: TelegramBackupSink = mockk(relaxed = true)

    private fun buildVoiceModelDownloads(
        tts: TtsModelManager = mockk(relaxed = true),
        gigaAm: GigaAmModelManager = mockk(relaxed = true),
        ruStressMarker: RuStressMarker = RuStressMarker { null },
        continuousAsr: ContinuousAsr = mockk(relaxed = true),
        asrManager: (com.bydmate.app.voice.AsrModelSpec) -> GigaAmModelManager = { gigaAm },
    ): VoiceModelDownloads = VoiceModelDownloads(
        tts = tts,
        gigaAm = gigaAm,
        ruStressMarker = ruStressMarker,
        continuousAsr = continuousAsr,
        scope = CoroutineScope(SupervisorJob() + testDispatcher),
        asrManager = asrManager,
    )

    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
    private fun buildViewModel(
        updateChecker: UpdateChecker? = null,
        ttsModelManager: TtsModelManager? = null,
        ttsEngine: TtsEngine? = null,
        voiceSamples: VoiceSamples? = null,
        gigaAmModelManager: GigaAmModelManager? = null,
        voiceModelDownloads: VoiceModelDownloads? = null,
        llmConnectionResolver: LlmConnectionResolver? = null,
        voiceJournal: VoiceJournal = VoiceJournal(),
        continuousAsr: ContinuousAsr? = null,
    ): SettingsViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()

        settingsDao = FakeSettingsDao()
        settingsRepo = SettingsRepository(settingsDao, mockk<LocalePreferences>(relaxed = true))

        val tripDao = object : StubTripDao() {
            override fun getAll(): Flow<List<TripEntity>> = flowOf(emptyList())
        }
        val tripPointDao = StubTripPointDao()
        val tripRepo = TripRepository(tripDao, tripPointDao, mockk<TripTombstoneDao>(relaxed = true), mockk<AppDatabase>(relaxed = true))

        val chargeDao = object : StubChargeDao() {
            override fun getAll(): Flow<List<ChargeEntity>> = flowOf(emptyList())
        }
        val idleDrainDao = StubIdleDrainDao()

        val httpClient = OkHttpClient()
        val resolvedUpdateChecker = updateChecker ?: UpdateChecker(httpClient, com.bydmate.app.util.AppStrings(ctx))

        val energyReader = EnergyDataReader(ctx)
        val historyImporter = HistoryImporter(
            ctx, energyReader, tripRepo, tripDao, tripPointDao, idleDrainDao,
            settingsRepo, com.bydmate.app.data.repository.LastSessionRepository(ctx),
            mockk<TripTombstoneDao>(relaxed = true), mockk(relaxed = true),
            com.bydmate.app.data.repository.OdometerMarks(ctx),
            com.bydmate.app.data.nativestack.kindMonitor(), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true),
        )

        val openRouterClient = OpenRouterClient(httpClient)
        val insightsManager = InsightsManager(ctx, openRouterClient, tripDao, idleDrainDao, chargeDao, settingsRepo)

        val resolvedTtsEngine = ttsEngine ?: mockk<TtsEngine>(relaxed = true)
        val resolvedVoiceSamples = voiceSamples ?: mockk<VoiceSamples>(relaxed = true)
        val resolvedContinuousAsr = continuousAsr ?: mockk<ContinuousAsr>(relaxed = true)
        val resolvedVoiceModelDownloads = voiceModelDownloads ?: buildVoiceModelDownloads(
            tts = ttsModelManager ?: mockk(relaxed = true),
            gigaAm = gigaAmModelManager ?: mockk(relaxed = true),
            continuousAsr = resolvedContinuousAsr,
        )

        val logRecorder = logRecorderState?.let { flow ->
            mockk<LogRecorder>(relaxed = true) { every { state } returns flow }
        } ?: LogRecorder(ctx) {
            object : Process() {
                override fun getOutputStream() = java.io.ByteArrayOutputStream()
                override fun getInputStream() = java.io.ByteArrayInputStream(ByteArray(0))
                override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
                override fun waitFor() = 0
                override fun exitValue() = 0
                override fun destroy() = Unit
            }
        }
        logTelegramSender = LogTelegramSender(
            logRecorder, settingsRepo, telegramBackupSink, com.bydmate.app.util.AppStrings(ctx),
        )
        val localePreferences = LocalePreferences(ctx)
        val resolvedLlmConnectionResolver = llmConnectionResolver ?: mockk(relaxed = true)
        val costCalculator = exportCostCalculator ?: mockk(relaxed = true)
        val adbVerdictMonitor: AdbVerdictMonitor = mockk(relaxed = true) {
            every { verdict } returns MutableStateFlow(null)
            every { checking } returns MutableStateFlow(false)
        }
        val vehicleKindMonitor = vehicleKind?.let { com.bydmate.app.data.nativestack.kindMonitor(it) }
            ?: mockk(relaxed = true)
        val dumpWriter = DiagnosticDumpWriter(
            appContext = ctx,
            settingsRepository = settingsRepo,
            historyImporter = historyImporter,
            localePreferences = localePreferences,
            chargingStateStore = ChargingStateStore(settingsRepo),
            catchUpJournal = CatchUpJournal(settingsRepo),
            windowChannelStore = windowChannelStore,
            helperClient = helperClient,
            helperBootstrap = helperBootstrap,
            llmConnectionResolver = resolvedLlmConnectionResolver,
            energyDataDeadDetector = energyDataDeadDetector,
            hudController = hudController,
            fidPushChannel = fidPushChannel,
            splitPreferences = splitPreferences,
            splitSessionManager = splitSessionManager,
            splitJournal = com.bydmate.app.split.NoSplitJournal,
            adbRestoreManager = AdbRestoreManager(
                AdbRestorePreferencesImpl(ctx),
                mockk(relaxed = true),
                kotlinx.coroutines.test.TestScope(),
            ),
            cloudOverWifiManager = cloudOverWifiManager,
            fidCatalogManager = mockk(relaxed = true),
            writeAllowlist = WriteAllowlist.EMPTY,
            ruleDao = ruleDao,
            automationEngine = automationEngine,
            voiceJournal = voiceJournal,
            costCalculator = costCalculator,
            blindSpotController = blindSpotController,
            adbVerdictMonitor = adbVerdictMonitor,
            telegramReporter = telegramReporter,
            clusterMusicBridge = clusterMusicBridge,
            vehicleWriteLogDao = vehicleWriteLogDao,
            vehicleKindMonitor = vehicleKindMonitor,
        )
        val memoryPrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val assistantSettings = com.bydmate.app.assistant.core.AssistantSettings(memoryPrefs)
        val memoryStore = com.bydmate.app.assistant.memory.MemoryStore(memoryPrefs, assistantSettings)
        val memoryService = com.bydmate.app.assistant.services.MemoryService(memoryStore)
        val savedPlacesService = com.bydmate.app.assistant.services.SavedPlacesService(
            mockk<com.bydmate.app.data.repository.PlaceRepository>(relaxed = true),
        )
        return SettingsViewModel(
            appContext = ctx,
            settingsRepository = settingsRepo,
            updateChecker = resolvedUpdateChecker,
            historyImporter = historyImporter,
            insightsManager = insightsManager,
            localePreferences = localePreferences,
            backupManager = backupManager,
            voiceModelDownloads = resolvedVoiceModelDownloads,
            continuousAsr = resolvedContinuousAsr,
            ttsEngine = resolvedTtsEngine,
            voiceSamples = resolvedVoiceSamples,
            seatChannelStore = seatChannelStore,
            helperClient = helperClient,
            helperBootstrap = helperBootstrap,
            assistantEngine = assistantEngine,
            llmConnectionResolver = resolvedLlmConnectionResolver,
            openRouterClient = openRouterClient,
            energyDataDeadDetector = energyDataDeadDetector,
            logRecorder = logRecorder,
            dumpWriter = dumpWriter,
            splitPreferences = splitPreferences,
            memoryStore = memoryStore,
            memoryService = memoryService,
            savedPlacesService = savedPlacesService,
            assistantSettings = assistantSettings,
            ruleDao = ruleDao,
            tariffPeriodDao = tariffPeriodDaoOverride ?: mockk(relaxed = true),
            costCalculator = costCalculator,
            adbVerdictMonitor = adbVerdictMonitor,
            telegramBackupSink = telegramBackupSink,
            autoBackupScheduler = mockk(relaxed = true),
            appStrings = com.bydmate.app.util.AppStrings(ctx),
            logTelegramSender = logTelegramSender,
            vehicleKindMonitor = vehicleKindMonitor,
            llmConnectionCheck = LlmConnectionCheck(resolvedLlmConnectionResolver, openRouterClient, settingsRepo),
            openCodeGoModels = mockk(relaxed = true),
        )
    }

    private fun prefsWithDutch(): android.content.SharedPreferences {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        prefs.edit().clear().putString(VoiceLanguage.PREF_KEY, "nl").commit()
        return prefs
    }

    // A downloaded Dutch voice has no packaged sample: the listen button must still speak via live synthesis.
    @Test
    fun `listenOfflineVoice on a downloaded Dutch voice without a sample speaks the Dutch preview phrase`() = runTest {
        val prefs = prefsWithDutch()
        val ttsModelManager = mockk<TtsModelManager>(relaxed = true)
        every { ttsModelManager.isReady(TtsVoiceCatalog.byId("pim")) } returns true
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val voiceSamples = mockk<VoiceSamples>(relaxed = true)
        every { voiceSamples.play(any(), any(), any()) } returns false

        val vm = buildViewModel(
            ttsModelManager = ttsModelManager,
            ttsEngine = ttsEngine,
            voiceSamples = voiceSamples,
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("nl", vm.uiState.value.voiceLanguage)

        vm.listenOfflineVoice("pim")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("pim", prefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, prefs.getString("tts_source", null))
        assertEquals("pim", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        verify(exactly = 1) { voiceSamples.play(TtsRouter.OFFLINE, "pim", VoiceLanguage.NL) }
        verify(exactly = 1) {
            ttsEngine.speakOffline(
                "De accu is tweeënzeventig procent, bereik ongeveer driehonderdenvijftig kilometer. Ik zet de stuurwielverwarming aan.",
            )
        }
    }

    // Without the download there is nothing to synthesize with: no sample, no speech, no pref change.
    @Test
    fun `listenOfflineVoice on an undownloaded Dutch voice without a sample stays silent`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putString(VoiceLanguage.PREF_KEY, "nl")
            .putString("tts_voice", "dmitri")
            .putString("tts_source", OnlineVoiceCatalog.GEMINI)
            .commit()
        val ttsModelManager = mockk<TtsModelManager>(relaxed = true)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val voiceSamples = mockk<VoiceSamples>(relaxed = true)
        every { voiceSamples.play(any(), any(), any()) } returns false

        val vm = buildViewModel(
            ttsModelManager = ttsModelManager,
            ttsEngine = ttsEngine,
            voiceSamples = voiceSamples,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        vm.listenOfflineVoice("pim")
        testDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 1) { voiceSamples.play(TtsRouter.OFFLINE, "pim", VoiceLanguage.NL) }
        assertEquals("dmitri", prefs.getString("tts_voice", null))
        assertEquals(OnlineVoiceCatalog.GEMINI, prefs.getString("tts_source", null))
        assertEquals("dmitri", vm.uiState.value.ttsVoice)
        assertEquals(OnlineVoiceCatalog.GEMINI, vm.uiState.value.ttsSource)
        coVerify(exactly = 0) { ttsModelManager.download(any(), any()) }
        verify(exactly = 0) { ttsEngine.speakOffline(any()) }
    }

    // When a sample does play, it wins: no live synthesis even for a downloaded voice.
    @Test
    fun `listenOfflineVoice on a downloaded Dutch voice with a playing sample speaks nothing live`() = runTest {
        val prefs = prefsWithDutch()
        val ttsModelManager = mockk<TtsModelManager>(relaxed = true)
        every { ttsModelManager.isReady(TtsVoiceCatalog.byId("nathalie")) } returns true
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        val voiceSamples = mockk<VoiceSamples>(relaxed = true)
        every { voiceSamples.play(any(), any(), any()) } returns true

        val vm = buildViewModel(
            ttsModelManager = ttsModelManager,
            ttsEngine = ttsEngine,
            voiceSamples = voiceSamples,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        vm.listenOfflineVoice("nathalie")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("nathalie", prefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, prefs.getString("tts_source", null))
        verify(exactly = 1) { voiceSamples.play(TtsRouter.OFFLINE, "nathalie", VoiceLanguage.NL) }
        verify(exactly = 0) { ttsEngine.speakOffline(any()) }
    }
}
