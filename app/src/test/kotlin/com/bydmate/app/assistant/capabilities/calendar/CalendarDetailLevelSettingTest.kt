package com.bydmate.app.assistant.capabilities.calendar

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.diagnostics.LogTelegramSender
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.ui.settings.SettingsViewModel
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.VoiceModelDownloads
import io.mockk.every
import io.mockk.mockk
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Take-over D2: restricting one calendar in Settings must leave the other calendars of the same
 * account as they are and keep Full choosable, while a calendar that appears later starts busy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CalendarDetailLevelSettingTest {

    private val testDispatcher = StandardTestDispatcher()
    private val settings = AssistantSettings(FakeSharedPreferences())

    private val calendars = listOf(
        phoneCalendar(calendarId = "cal-personal", name = "Personal"),
        phoneCalendar(calendarId = "cal-work", name = "Work", primary = false),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun level(calendarId: String, listed: List<com.bydmate.app.phonelink.PhoneCalendar> = calendars) =
        effectiveCalendarDetailLevel(settings, calendarId, listed)

    @Test
    fun `D2 restricting one calendar leaves its sibling full and only later calendars start busy`() {
        val viewModel = viewModel()

        viewModel.setCalendarDetailLevel("cal-work", CalendarDetailLevel.TIME_PLACE, calendars)

        assertEquals(CalendarDetailLevel.TIME_PLACE, level("cal-work"))
        assertEquals(CalendarDetailLevel.FULL, level("cal-personal"))
        val later = calendars + phoneCalendar(calendarId = "cal-new", name = "New", primary = false)
        assertEquals(CalendarDetailLevel.BUSY, level("cal-new", later))

        viewModel.setCalendarDetailLevel("cal-personal", CalendarDetailLevel.BUSY, calendars)
        viewModel.setCalendarDetailLevel("cal-personal", CalendarDetailLevel.FULL, calendars)

        assertEquals(CalendarDetailLevel.FULL, level("cal-personal"))
    }

    @Suppress("LongMethod") // one constructor call: mirrors the Hilt wiring
    private fun viewModel(): SettingsViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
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
            backupManager = mockk(relaxed = true),
            voiceModelDownloads = VoiceModelDownloads(
                tts = mockk(relaxed = true),
                gigaAm = mockk(relaxed = true),
                ruStressMarker = RuStressMarker { null },
                continuousAsr = mockk(relaxed = true),
                scope = CoroutineScope(SupervisorJob() + testDispatcher),
            ),
            continuousAsr = mockk(relaxed = true),
            ttsEngine = mockk(relaxed = true),
            voiceSamples = mockk(relaxed = true),
            seatChannelStore = mockk(relaxed = true),
            helperClient = mockk(relaxed = true),
            helperBootstrap = mockk(relaxed = true),
            assistantEngine = mockk(relaxed = true),
            llmConnectionResolver = llmConnectionResolver,
            openRouterClient = mockk(relaxed = true),
            energyDataDeadDetector = mockk(relaxed = true),
            logRecorder = logRecorder,
            dumpWriter = mockk(relaxed = true),
            splitPreferences = mockk(relaxed = true),
            memoryStore = mockk(relaxed = true),
            memoryService = mockk(relaxed = true),
            savedPlacesService = mockk(relaxed = true),
            assistantSettings = settings,
            ruleDao = mockk(relaxed = true),
            tariffPeriodDao = mockk(relaxed = true),
            costCalculator = mockk(relaxed = true),
            adbVerdictMonitor = mockk(relaxed = true) {
                every { verdict } returns MutableStateFlow(null)
                every { checking } returns MutableStateFlow(false)
            },
            telegramBackupSink = mockk(relaxed = true),
            autoBackupScheduler = mockk(relaxed = true),
            appStrings = appStrings,
            logTelegramSender = LogTelegramSender(logRecorder, settingsRepo, mockk(relaxed = true), appStrings),
            vehicleKindMonitor = mockk(relaxed = true),
            llmConnectionCheck = LlmConnectionCheck(llmConnectionResolver, mockk(relaxed = true), settingsRepo),
            openCodeGoModels = mockk(relaxed = true),
        )
    }
}
