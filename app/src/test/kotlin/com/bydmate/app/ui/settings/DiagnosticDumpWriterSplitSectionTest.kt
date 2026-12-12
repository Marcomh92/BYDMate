package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The split section of the diagnostic dump: the `feature_enabled:` line ends with
 * `switch_buttons=<bool>`, following the construction pattern of `SettingsViewModelTest`
 * (real repository over an in-memory DAO, relaxed mocks for the unrelated writers).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticDumpWriterSplitSectionTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun featureEnabledLine(switchButtonsEnabled: Boolean): String {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk(relaxed = true))
        val splitPreferences: SplitPreferences = mockk {
            every { isFeatureEnabled() } returns true
            every { getPaneMode() } returns SplitPaneMode.AUTO
            every { getNarrowSide() } returns SplitSide.RIGHT
            every { getNarrowFraction() } returns DEFAULT_NARROW_FRACTION
            every { getSwitchButtonsEnabled() } returns switchButtonsEnabled
            every { getSteeringKeyCode() } returns 0
            every { getLastPair() } returns null
            every { getMenuPair() } returns null
            every { getSessionPair() } returns null
        }
        val splitSessionManager: SplitSessionManager = mockk {
            every { state } returns MutableStateFlow(SplitSessionState.Idle)
        }
        val adbVerdictMonitor: AdbVerdictMonitor = mockk(relaxed = true) {
            every { verdict } returns MutableStateFlow(null)
            every { checking } returns MutableStateFlow(false)
        }
        val writer = DiagnosticDumpWriter(
            appContext = ctx,
            settingsRepository = settingsRepo,
            historyImporter = mockk<HistoryImporter>(relaxed = true),
            localePreferences = LocalePreferences(ctx),
            chargingStateStore = ChargingStateStore(settingsRepo),
            catchUpJournal = CatchUpJournal(settingsRepo),
            windowChannelStore = mockk(relaxed = true),
            helperClient = mockk(relaxed = true),
            helperBootstrap = mockk(relaxed = true),
            llmConnectionResolver = mockk(relaxed = true),
            energyDataDeadDetector = mockk(relaxed = true),
            hudController = mockk(relaxed = true),
            fidPushChannel = mockk(relaxed = true),
            splitPreferences = splitPreferences,
            splitSessionManager = splitSessionManager,
            splitJournal = NoSplitJournal,
            adbRestoreManager = mockk(relaxed = true),
            cloudOverWifiManager = mockk(relaxed = true),
            fidCatalogManager = mockk(relaxed = true),
            writeAllowlist = WriteAllowlist.EMPTY,
            ruleDao = mockk(relaxed = true),
            automationEngine = mockk(relaxed = true),
            voiceJournal = VoiceJournal(),
            costCalculator = mockk(relaxed = true),
            blindSpotController = mockk(relaxed = true),
            adbVerdictMonitor = adbVerdictMonitor,
            telegramReporter = mockk(relaxed = true),
            clusterMusicBridge = mockk(relaxed = true),
            vehicleWriteLogDao = mockk(relaxed = true),
            vehicleKindMonitor = mockk(relaxed = true),
        )
        val file = tmp.newFile("dump.txt")
        runTest { writer.write(file, backgroundScope) }
        return file.readText().lineSequence().first { it.startsWith("feature_enabled:") }
    }

    @Test fun `dump reports switch_buttons=false at the end of the feature_enabled line`() {
        val line = featureEnabledLine(switchButtonsEnabled = false)

        assertTrue("line was: $line", line.trimEnd().endsWith("switch_buttons=false"))
    }

    @Test fun `dump reports switch_buttons=true at the end of the feature_enabled line by default`() {
        val line = featureEnabledLine(switchButtonsEnabled = true)

        assertTrue("line was: $line", line.trimEnd().endsWith("switch_buttons=true"))
    }
}
