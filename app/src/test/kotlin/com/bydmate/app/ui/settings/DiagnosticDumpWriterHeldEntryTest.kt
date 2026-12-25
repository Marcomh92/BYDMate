package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.charging.CatchUpJournal
import com.bydmate.app.data.charging.ChargingStateStore
import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.WriteAllowlist
import com.bydmate.app.split.DEFAULT_NARROW_FRACTION
import com.bydmate.app.split.NoSplitJournal
import com.bydmate.app.split.SplitPaneMode
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import com.bydmate.app.voice.VoiceJournal
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.bydmate.app.voice.VoiceJournalEntry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Take-over second round, messages-core M1: a held voice-journal entry never leaves in the dump. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticDumpWriterHeldEntryTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun entry(transcript: String, answer: String, held: Boolean) = VoiceJournalEntry(
        transcript = transcript, route = VoiceJournalEntry.Route.AGENT, detail = "",
        outcome = VoiceJournalEntry.Outcome.OK, answer = answer, held = held,
    )

    @Test fun `M1 a held entry is redacted in the dump and a released one keeps its text`() = runTest {
        val journal = VoiceJournal()
        journal.add(entry("HeldHeardSecret", "HeldAnswerSecret", held = true))
        journal.add(entry("ReleasedHeardWords", "ReleasedAnswerWords", held = false))
        val file = tmp.newFile()

        diagnosticWriter(ApplicationProvider.getApplicationContext(), journal).write(file, backgroundScope)

        val dump = file.readText()
        assertTrue(dump, dump.contains("ReleasedHeardWords"))
        assertFalse(dump, dump.contains("HeldHeardSecret"))
        assertFalse(dump, dump.contains("HeldAnswerSecret"))
    }

    @Suppress("LongMethod") // one argument per collaborator of the writer
    private fun diagnosticWriter(ctx: Context, journal: VoiceJournal): DiagnosticDumpWriter {
        val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk(relaxed = true))
        val llmConnectionResolver: LlmConnectionResolver = mockk()
        coEvery { llmConnectionResolver.primary() } returns null
        coEvery { llmConnectionResolver.get(any()) } returns null
        return DiagnosticDumpWriter(
            appContext = ctx,
            settingsRepository = settingsRepo,
            historyImporter = mockk<HistoryImporter>(relaxed = true),
            localePreferences = LocalePreferences(ctx),
            chargingStateStore = ChargingStateStore(settingsRepo),
            catchUpJournal = CatchUpJournal(settingsRepo),
            windowChannelStore = mockk(relaxed = true),
            helperClient = mockk(relaxed = true),
            helperBootstrap = mockk(relaxed = true),
            llmConnectionResolver = llmConnectionResolver,
            energyDataDeadDetector = mockk(relaxed = true),
            hudController = mockk(relaxed = true),
            fidPushChannel = mockk(relaxed = true),
            splitPreferences = mockk<SplitPreferences> {
                every { isFeatureEnabled() } returns true
                every { getPaneMode() } returns SplitPaneMode.AUTO
                every { getNarrowSide() } returns SplitSide.RIGHT
                every { getNarrowFraction() } returns DEFAULT_NARROW_FRACTION
                every { getSwitchButtonsEnabled() } returns true
                every { getSteeringKeyCode() } returns 0
                every { getLastPair() } returns null
                every { getMenuPair() } returns null
                every { getSessionPair() } returns null
            },
            splitSessionManager = mockk<SplitSessionManager> {
                every { state } returns MutableStateFlow(SplitSessionState.Idle)
            },
            splitJournal = NoSplitJournal,
            adbRestoreManager = mockk(relaxed = true),
            cloudOverWifiManager = mockk(relaxed = true),
            fidCatalogManager = mockk(relaxed = true),
            writeAllowlist = WriteAllowlist.EMPTY,
            ruleDao = mockk(relaxed = true),
            automationEngine = mockk(relaxed = true),
            voiceJournal = journal,
            costCalculator = mockk(relaxed = true),
            blindSpotController = mockk(relaxed = true),
            adbVerdictMonitor = mockk<AdbVerdictMonitor>(relaxed = true),
            telegramReporter = mockk(relaxed = true),
            clusterMusicBridge = mockk(relaxed = true),
            vehicleWriteLogDao = mockk(relaxed = true),
            vehicleKindMonitor = mockk(relaxed = true),
            ttsLatencyStats = null,
        )
    }
}
