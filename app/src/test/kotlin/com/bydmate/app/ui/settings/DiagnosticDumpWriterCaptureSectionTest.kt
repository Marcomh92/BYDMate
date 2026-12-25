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
import com.bydmate.app.navdata.NavigatorTextCapture
import com.bydmate.app.split.NoSplitJournal
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import com.bydmate.app.split.DEFAULT_NARROW_FRACTION
import com.bydmate.app.split.SplitPaneMode
import com.bydmate.app.voice.VoiceJournal
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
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

/**
 * D4.4 dump emission: the capture section appears only while the ring holds entries, sits
 * before the LNK-8 `--- link ---` section (with `--- trace ---` still last), and the capture
 * setting never shows as a settings line. With the ring empty the header is unchanged
 * (the frozen golden pin stays green).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticDumpWriterCaptureSectionTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        NavigatorTextCapture.resetForTest()
    }

    @After
    fun tearDown() {
        NavigatorTextCapture.resetForTest()
    }

    private fun dumpText(): String {
        lateinit var text: String
        runTest {
            val ctx: Context = ApplicationProvider.getApplicationContext()
            val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk(relaxed = true))
            val llmConnectionResolver: LlmConnectionResolver = mockk()
            coEvery { llmConnectionResolver.primary() } returns null
            coEvery { llmConnectionResolver.get(LlmConnectionResolver.ID_GOOGLE) } returns null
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
                voiceJournal = VoiceJournal(),
                costCalculator = mockk(relaxed = true),
                blindSpotController = mockk(relaxed = true),
                adbVerdictMonitor = mockk<AdbVerdictMonitor>(relaxed = true),
                telegramReporter = mockk(relaxed = true),
                clusterMusicBridge = mockk(relaxed = true),
                vehicleWriteLogDao = mockk(relaxed = true),
                vehicleKindMonitor = mockk(relaxed = true),
                ttsLatencyStats = null,
            )
            val file = tmp.newFile()
            writer.write(file, backgroundScope)
            text = file.readText()
        }
        return text
    }

    @Test
    fun `with capture off the dump has no capture section and trace stays last`() {
        val dump = dumpText()

        assertFalse(dump.contains("--- navigator text capture ---"))
        assertFalse("no capture settings line is emitted", dump.contains("capture_navigator_text="))
        assertTraceIsLastSection(dump)
    }

    @Test
    fun `captured texts appear only in the capture section before the trace`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record(
            "notification_extras",
            listOf("android.title" to "Damrak 12, Amsterdam"),
        )
        NavigatorTextCapture.stop()

        val dump = dumpText()

        val dumpLines = dump.lines()
        val traceLine = dumpLines.indexOf("--- trace ---")
        val sectionLine = dumpLines.indexOf("--- navigator text capture ---")
        val linkLine = dumpLines.indexOf("--- link ---")
        assertTrue("capture section present: $dump", sectionLine >= 0)
        // LNK-8: the link section sits between the capture section and the trace (trace last).
        assertTrue("link section present: $dump", linkLine >= 0)
        assertTrue("section sits before the link block", sectionLine < linkLine)
        assertTrue("link block sits before the trace block", linkLine < traceLine)
        // Immediately before the link header: the last capture line, nothing in between.
        assertEquals(
            "  android.title=Damrak 12, Amsterdam",
            dumpLines[linkLine - 1].trimEnd(),
        )
        assertTraceIsLastSection(dump)
        assertTrue(dump.contains("] notification_extras"))
        assertTrue(dump.contains("  android.title=Damrak 12, Amsterdam"))
        assertEquals(
            "the captured address appears exactly once in the dump",
            1,
            dump.split("Damrak 12, Amsterdam").size - 1,
        )
        assertFalse(dump.contains("capture_navigator_text="))
    }

    /** `--- trace ---` is the last section header in the dump (only the footer follows it). */
    private fun assertTraceIsLastSection(dump: String) {
        val headers = dump.lines().filter { it.startsWith("--- ") && it.endsWith(" ---") }
        assertEquals("--- trace ---", headers.lastOrNull())
    }
}
