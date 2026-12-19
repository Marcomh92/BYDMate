package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.EarlierTodayEntry
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.fakes.FakePlaceDao
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.services.AddressLookupSource
import com.bydmate.app.assistant.services.MemoryService
import com.bydmate.app.assistant.services.SavedPlacesService
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.diagnostics.LogTelegramSender
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.VoiceModelDownloads
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Settings → Assistant → Memory page of [SettingsViewModel] (Section 4.12): refresh,
 * proactive toggle, fact limit guard, facts/comfort CRUD outcomes, the place-dialog session
 * epoch (foreign and stale saves ignored, double-save ignored), the address-search stale guard,
 * and forget-everything clearing digests. Backed by the real [MemoryStore] v3, [MemoryService]
 * and [SavedPlacesService] over an in-memory [FakePlaceDao].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsMemoryViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private val nowMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ApplicationProvider.getApplicationContext<Context>()).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Address lookup whose answers the test releases one query at a time. */
    private class ControlledLookup : AddressLookupSource {
        val gates = mutableMapOf<String, CompletableDeferred<AddressLookupOutcome>>()

        override suspend fun lookup(query: String): AddressLookupOutcome =
            gates.getOrPut(query) { CompletableDeferred() }.await()
    }

    private inner class Fixture {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val lookup = ControlledLookup()

        val settings = AssistantSettings(prefs)
        val placeDao = FakePlaceDao()
        val places = PlaceRepository(placeDao, mockk<RuleDao>(relaxed = true))
        val store = MemoryStore(prefs, settings, places, clock = { nowMs })
        val earlierToday = EarlierTodayStore(prefs, clock = { nowMs })
        val service = MemoryService(store, earlierToday = earlierToday, clock = { nowMs })
        val savedPlaces = SavedPlacesService(places, lookup)

        init {
            prefs.edit().clear().commit()
        }

        val vm: SettingsViewModel = buildViewModel()

        init {
            // Drain the init-time memory refresh so it cannot reset dialog state mid-test.
            testDispatcher.scheduler.advanceUntilIdle()
        }

        fun memory() = vm.uiState.value.memory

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

        @Suppress("LongMethod") // one constructor call: mirrors the Hilt wiring verbatim
        private fun buildViewModel(): SettingsViewModel {
            val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
            val openRouterClient: OpenRouterClient = mockk(relaxed = true)
            val llmConnectionResolver: LlmConnectionResolver = mockk(relaxed = true)
            val logRecorder = LogRecorder(ctx) { throw UnsupportedOperationException("no logcat in tests") }
            val appStrings = AppStrings(ctx)
            return SettingsViewModel(
                appContext = ctx,
                settingsRepository = settingsRepo,
                updateChecker = UpdateChecker(OkHttpClient(), appStrings),
                historyImporter = mockk(relaxed = true),
                insightsManager = mockk(relaxed = true),
                localePreferences = LocalePreferences(ctx),
                backupManager = mockk<BackupManager>(relaxed = true),
                voiceModelDownloads = fakeVoiceModelDownloads(),
                continuousAsr = mockk(relaxed = true),
                ttsEngine = mockk(relaxed = true),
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
                memoryStore = store,
                memoryService = service,
                savedPlacesService = savedPlaces,
                assistantSettings = settings,
                ruleDao = mockk(relaxed = true),
                tariffPeriodDao = mockk(relaxed = true),
                costCalculator = mockk(relaxed = true),
                adbVerdictMonitor = fakeAdbVerdictMonitor(),
                telegramBackupSink = mockk(relaxed = true),
                autoBackupScheduler = mockk(relaxed = true),
                appStrings = appStrings,
                logTelegramSender = LogTelegramSender(logRecorder, settingsRepo, mockk(relaxed = true), appStrings),
                vehicleKindMonitor = mockk<VehicleKindMonitor>(relaxed = true),
                llmConnectionCheck = LlmConnectionCheck(llmConnectionResolver, openRouterClient, settingsRepo),
            )
        }
    }

    @Test
    fun `refreshMemory loads stored facts places comfort proactive flag and limit`() {
        val f = Fixture()
        f.service.settingsAddFact("Likes tea", MemoryTopic.ROUTINE)
        f.service.settingsSetComfort(ComfortPreference.CLIMATE, "21 degrees")
        f.settings.setProactiveMemory(false)
        f.settings.setMemoryMaxFacts(12)
        // The agent can change memory while Settings is open; refresh re-reads the store.
        f.store.rememberFact("Added behind the page", MemoryTopic.OTHER, source = "driver")

        f.vm.refreshMemory()

        val memory = f.memory()
        assertEquals(listOf("Likes tea", "Added behind the page"), memory.facts.map { it.text })
        assertEquals("21 degrees", memory.comfort[ComfortPreference.CLIMATE])
        assertFalse(memory.proactive)
        assertEquals(12, memory.maxFacts)
    }

    @Test
    fun `proactive toggle persists to settings and reflects in state`() {
        val f = Fixture()

        f.vm.setMemoryProactive(false)
        assertFalse(f.settings.proactiveMemory())
        assertFalse(f.memory().proactive)

        f.vm.setMemoryProactive(true)
        assertTrue(f.settings.proactiveMemory())
        assertTrue(f.memory().proactive)
    }

    @Test
    fun `fact limit outside the range is rejected storing nothing inside is accepted`() {
        val f = Fixture()

        assertFalse(f.vm.setMemoryMaxFacts(4))
        assertFalse(f.vm.setMemoryMaxFacts(51))
        assertEquals(AssistantSettings.DEFAULT_MEMORY_MAX_FACTS, f.settings.memoryMaxFacts())
        assertEquals(AssistantSettings.DEFAULT_MEMORY_MAX_FACTS, f.memory().maxFacts)

        assertTrue(f.vm.setMemoryMaxFacts(AssistantSettings.MIN_MEMORY_MAX_FACTS))
        assertEquals(AssistantSettings.MIN_MEMORY_MAX_FACTS, f.memory().maxFacts)
        assertTrue(f.vm.setMemoryMaxFacts(AssistantSettings.MAX_MEMORY_MAX_FACTS))
        assertEquals(AssistantSettings.MAX_MEMORY_MAX_FACTS, f.memory().maxFacts)
    }

    @Test
    fun `facts add edit delete flow through outcomes into state`() {
        val f = Fixture()

        val added = f.vm.addMemoryFact("Likes tea", MemoryTopic.ROUTINE)
        val saved = added as RememberOutcome.Saved
        assertEquals(listOf("Likes tea"), f.memory().facts.map { it.text })

        val updated = f.vm.updateMemoryFact(saved.id!!, "Likes coffee", null)
        assertEquals(RememberOutcome.Updated(saved.id), updated)
        val fact = f.memory().facts.single()
        assertEquals("Likes coffee", fact.text)
        assertEquals(MemoryTopic.ROUTINE, fact.topic)
        assertEquals(MemoryService.SOURCE_FROM_SETTINGS, fact.source)

        f.vm.deleteMemoryFact(saved.id)
        assertTrue(f.memory().facts.isEmpty())
        assertTrue(f.store.snapshot().facts.isEmpty())
    }

    @Test
    fun `adding a duplicate fact reports Duplicate so the page can hint instead of doubling`() {
        val f = Fixture()
        f.vm.addMemoryFact("Likes tea", MemoryTopic.ROUTINE)

        val outcome = f.vm.addMemoryFact("likes TEA", MemoryTopic.OTHER)

        assertEquals(RememberOutcome.Duplicate, outcome)
        assertEquals(1, f.memory().facts.size)
    }

    @Test
    fun `comfort set and clear reflect in state`() {
        val f = Fixture()

        val outcome = f.vm.setMemoryComfort(ComfortPreference.SEAT, "seat on level 2")
        assertTrue(outcome is RememberOutcome.Saved || outcome is RememberOutcome.Updated)
        assertEquals("seat on level 2", f.memory().comfort[ComfortPreference.SEAT])

        f.vm.updateMemoryFact("missing", "x", null) // no-op must not disturb comfort state
        f.vm.clearMemoryComfort(ComfortPreference.SEAT)
        assertFalse(f.memory().comfort.containsKey(ComfortPreference.SEAT))
    }

    @Test
    fun `forget everything clears facts places comfort and earlier-today digests`() {
        val f = Fixture()
        f.vm.addMemoryFact("Likes tea", MemoryTopic.ROUTINE)
        f.vm.setMemoryComfort(ComfortPreference.CLIMATE, "21 degrees")
        val session = f.vm.beginMemoryPlaceSession()
        f.vm.saveMemoryPlace("home", "Home street 1", 52.1, 5.1, session)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(MemoryPlaceSaveState.SAVED, f.memory().placeSaveState)
        f.earlierToday.remember(EarlierTodayEntry(nowMs, "driver words", "answer words"))
        assertTrue(f.earlierToday.entries().isNotEmpty())

        f.vm.forgetAllMemory()

        val memory = f.memory()
        assertTrue(memory.facts.isEmpty())
        assertTrue(memory.places.isEmpty())
        assertTrue(memory.comfort.isEmpty())
        assertTrue("digests cleared", f.earlierToday.entries().isEmpty())
        assertEquals("", f.earlierToday.promptBlock())
    }

    @Test
    fun `place save with coordinates lands SAVED under its session and stores the slot`() {
        val f = Fixture()
        val session = f.vm.beginMemoryPlaceSession()

        f.vm.saveMemoryPlace("home", "Home street 1", 52.1, 5.1, session)
        assertEquals(MemoryPlaceSaveState.SAVING, f.memory().placeSaveState)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(MemoryPlaceSaveState.SAVED, f.memory().placeSaveState)
        assertEquals(session, f.memory().placeSaveSession)
        val slot = f.memory().places.single { it.label == "home" }
        assertEquals("Home street 1", slot.address)
        assertEquals(52.1, slot.lat!!, 1e-9)
        assertEquals(5.1, slot.lon!!, 1e-9)
    }

    @Test
    fun `place save with a foreign session is ignored entirely`() {
        val f = Fixture()
        val session = f.vm.beginMemoryPlaceSession()

        f.vm.saveMemoryPlace("home", "Home street 1", 52.1, 5.1, session + 99)
        f.vm.saveMemoryPlace("work", "Other street", null, null, 0L)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(MemoryPlaceSaveState.IDLE, f.memory().placeSaveState)
        assertTrue(f.memory().places.isEmpty())
        assertTrue(f.store.snapshot().places.isEmpty())
    }

    @Test
    fun `a second place save while one is in flight in the same session is ignored`() {
        val f = Fixture()
        val session = f.vm.beginMemoryPlaceSession()

        f.vm.saveMemoryPlace("home", "First street", null, null, session)
        f.vm.saveMemoryPlace("home", "Second street", null, null, session)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(MemoryPlaceSaveState.SAVED, f.memory().placeSaveState)
        assertEquals("First street", f.memory().places.single().address)
    }

    @Test
    fun `a place save superseded by a newer dialog session never lands its outcome`() {
        val f = Fixture()
        val stale = f.vm.beginMemoryPlaceSession()
        f.vm.saveMemoryPlace("home", "Stale street", null, null, stale)

        // The driver closes the dialog and opens a new one before the save runs.
        val current = f.vm.beginMemoryPlaceSession()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(current, f.memory().placeSaveSession)
        assertEquals(MemoryPlaceSaveState.IDLE, f.memory().placeSaveState)
        assertTrue(f.memory().places.isEmpty())
    }

    @Test
    fun `resetting place save state returns the dialog to IDLE`() {
        val f = Fixture()
        val session = f.vm.beginMemoryPlaceSession()
        f.vm.saveMemoryPlace("home", "Home street 1", null, null, session)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(MemoryPlaceSaveState.SAVED, f.memory().placeSaveState)

        f.vm.resetMemoryPlaceSaveState()

        assertEquals(MemoryPlaceSaveState.IDLE, f.memory().placeSaveState)
        assertTrue(f.memory().places.isNotEmpty())
    }

    @Test
    fun `clearing a place slot removes it from state`() {
        val f = Fixture()
        val session = f.vm.beginMemoryPlaceSession()
        f.vm.saveMemoryPlace("work", "Office park 2", null, null, session)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, f.memory().places.size)

        f.vm.clearMemoryPlace("work")

        assertTrue(f.memory().places.isEmpty())
    }

    @Test
    fun `address search shows candidates for the current query only`() {
        val f = Fixture()
        val first = listOf(AddressCandidate("First street 1", 52.0, 5.0))
        val second = listOf(AddressCandidate("Second street 2", 52.2, 5.2))

        f.vm.searchMemoryAddress("first")
        testDispatcher.scheduler.runCurrent()
        assertTrue(f.memory().addressSearching)
        assertEquals("first", f.memory().addressQuery)

        // A newer query supersedes the in-flight one; its late answer must not overwrite.
        f.vm.searchMemoryAddress("second")
        testDispatcher.scheduler.runCurrent()
        f.lookup.gates.getValue("second").complete(AddressLookupOutcome.Candidates(second, "fake"))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(second, f.memory().addressCandidates)
        assertFalse(f.memory().addressSearching)
        assertFalse(f.memory().addressFailed)

        f.lookup.gates.getValue("first").complete(AddressLookupOutcome.Candidates(first, "fake"))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("second", f.memory().addressQuery)
        assertEquals(second, f.memory().addressCandidates)
    }

    @Test
    fun `address search failure flags the dialog and a blank query clears the result`() {
        val f = Fixture()

        f.vm.searchMemoryAddress("nowhere")
        testDispatcher.scheduler.runCurrent()
        f.lookup.gates.getValue("nowhere").complete(AddressLookupOutcome.Failure(PortFailure.FAILED))
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(f.memory().addressFailed)
        assertTrue(f.memory().addressCandidates.isEmpty())

        f.vm.searchMemoryAddress("   ")
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(f.memory().addressQuery)
        assertFalse(f.memory().addressSearching)
        assertFalse(f.memory().addressFailed)
    }

    @Test
    fun `current location without permission or tracking fix is null`() {
        val f = Fixture()

        assertNull(f.vm.currentMemoryLocation())
    }
}
