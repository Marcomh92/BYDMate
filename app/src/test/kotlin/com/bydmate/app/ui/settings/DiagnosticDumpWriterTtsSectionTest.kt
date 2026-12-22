package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnection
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
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.online.GoogleSetupException
import com.bydmate.app.voice.online.GoogleSetupReason
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.OnlineTtsFailure
import com.bydmate.app.voice.online.OnlineTtsFailureNotifier
import com.bydmate.app.voice.online.OnlineTtsFailureOutcome
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsLatencyStats
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The TTS section of the diagnostic dump: the `tts:` line mirrors the
 * Google-direct-first Gemini transport (Google key -> bare catalog id, else the mapped
 * OpenRouter id, exactly like `GeminiTtsBackend.transport()`), derives the elevenlabs
 * voice descriptor from the catalog, reports the stored per-provider model pref, and
 * never prints key material — only model ids.
 *
 * Construction follows `DiagnosticDumpWriterSplitSectionTest` (real repository over an
 * in-memory DAO, relaxed mocks for the unrelated writers).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticDumpWriterTtsSectionTest {

    @get:Rule val tmp = TemporaryFolder()

    // LastOnlineTtsFailure is process-wide: clear it so no other dump test sees this one's failure.
    @org.junit.After fun clearLastFailure() = com.bydmate.app.voice.online.LastOnlineTtsFailure.resetForTest()

    private val googleSecret = "sk-test-google-SECRET"
    private val openRouterSecret = "sk-test-or-SECRET"
    private val elevenLabsSecret = "sk-test-eleven-SECRET"
    private val minimaxSecret = "sk-test-minimax-SECRET"

    private fun dumpText(
        googleKeyPresent: Boolean,
        ttsSource: String,
        secretsInStore: Boolean = true,
        extraVoicePrefs: Map<String, String> = emptyMap(),
        latencyStats: TtsLatencyStats? = null,
    ): String {
        lateinit var text: String
        runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk(relaxed = true))
        if (secretsInStore) {
            settingsRepo.setString(SettingsRepository.KEY_GOOGLE_API_KEY, googleSecret)
            settingsRepo.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, openRouterSecret)
            settingsRepo.setString(SettingsRepository.KEY_ELEVENLABS_API_KEY, elevenLabsSecret)
            settingsRepo.setString(SettingsRepository.KEY_MINIMAX_TTS_KEY, minimaxSecret)
        }
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).edit()
            .putString("tts_source", ttsSource)
            .putString("agent_gender", "m")
        extraVoicePrefs.forEach { (key, value) -> voicePrefs.putString(key, value) }
        voicePrefs.commit()
        val llmConnectionResolver: LlmConnectionResolver = mockk()
        coEvery { llmConnectionResolver.primary() } returns null
        coEvery { llmConnectionResolver.get(LlmConnectionResolver.ID_GOOGLE) } returns
            if (googleKeyPresent) mockk<LlmConnection>() else null
        val writer = diagnosticWriter(ctx, settingsRepo, llmConnectionResolver, latencyStats)
        // Random name: one test calls this helper twice in the same TemporaryFolder.
        val file = tmp.newFile()
        writer.write(file, backgroundScope)
        text = file.readText()
        }
        return text
    }

    private fun ttsLine(
        googleKeyPresent: Boolean,
        ttsSource: String,
        secretsInStore: Boolean = true,
        extraVoicePrefs: Map<String, String> = emptyMap(),
        latencyStats: TtsLatencyStats? = null,
    ): String = dumpText(googleKeyPresent, ttsSource, secretsInStore, extraVoicePrefs, latencyStats)
        .lineSequence().first { it.startsWith("tts:") }

    private fun diagnosticWriter(
        ctx: Context,
        settingsRepo: SettingsRepository,
        llmConnectionResolver: LlmConnectionResolver,
        latencyStats: TtsLatencyStats? = null,
    ): DiagnosticDumpWriter = DiagnosticDumpWriter(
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
        ttsLatencyStats = latencyStats,
    )

    @Test fun `without a Google key the dump reports the OpenRouter Gemini model`() {
        val line = ttsLine(googleKeyPresent = false, ttsSource = "gemini")

        assertTrue("line was: $line", line.contains("gemini_transport=openrouter"))
        assertTrue(
            "line was: $line",
            line.contains("gemini_model=google/gemini-3.8-flash-lite-tts"),
        )
        // Every visible provider contributes its model to the dump line; hidden Chirp does not.
        OnlineProviderCatalog.VISIBLE.forEach { provider ->
            assertTrue("line was: $line", line.contains("${provider.id}_model="))
        }
    }

    @Test fun `with a Google key the dump reports the Google-direct Gemini model`() {
        val line = ttsLine(googleKeyPresent = true, ttsSource = "gemini")

        assertTrue("line was: $line", line.contains("gemini_transport=google"))
        assertTrue("line was: $line", line.contains("gemini_model=gemini-3.8-flash-lite-tts"))
        assertFalse("line was: $line", line.contains("google/gemini-3.8-flash-lite-tts"))
    }

    @Test fun `a stored Gemini fast model is reported per transport`() {
        val fastModel = "gemini-3.8-flash-lite-tts"
        val withoutGoogle = ttsLine(
            googleKeyPresent = false,
            ttsSource = "gemini",
            extraVoicePrefs = mapOf("tts_model_gemini" to fastModel),
        )
        assertTrue("line was: $withoutGoogle", withoutGoogle.contains("gemini_model=google/$fastModel"))

        val withGoogle = ttsLine(
            googleKeyPresent = true,
            ttsSource = "gemini",
            extraVoicePrefs = mapOf("tts_model_gemini" to fastModel),
        )
        assertTrue("line was: $withGoogle", withGoogle.contains("gemini_model=$fastModel"))
        assertFalse("line was: $withGoogle", withGoogle.contains("google/$fastModel"))
    }

    @Test fun `an elevenlabs reply reports its catalog voice descriptor`() {
        val line = ttsLine(googleKeyPresent = false, ttsSource = "elevenlabs")

        assertTrue("line was: $line", line.contains("source=elevenlabs"))
        val expectedVoice = OnlineVoiceCatalog.resolve("elevenlabs", TtsGender.MALE, null).id
        assertTrue("line was: $line", line.contains("online_voice=$expectedVoice"))
    }

    @Test fun `a stored non-default elevenlabs voice is reported verbatim`() {
        // Josh: the second male ElevenLabs voice, so the dump must read the pref, not the default.
        val joshVoiceId = "TxGEqnHWrfWFTfGW9XjX"
        val line = ttsLine(
            googleKeyPresent = false,
            ttsSource = "elevenlabs",
            extraVoicePrefs = mapOf("tts_online_voice_elevenlabs_m" to joshVoiceId),
        )

        assertTrue("line was: $line", line.contains("online_voice=$joshVoiceId"))
    }

    @Test fun `ttfa lines print recorded stats and an empty marker without key material`() {
        val stats = TtsLatencyStats()
        stats.record("chirp|texttospeech|en-US-Chirp3-HD-Charon|linear16|24000", 120, 300)
        stats.record("chirp|texttospeech|en-US-Chirp3-HD-Charon|linear16|24000", 200, 420)
        val withStats = dumpText(
            googleKeyPresent = true,
            ttsSource = "gemini",
            latencyStats = stats,
        )

        assertTrue(
            "dump was: $withStats",
            withStats.contains(
                "ttfa identity=chirp|texttospeech|en-US-Chirp3-HD-Charon|linear16|24000 count=2 " +
                    "first_chunk_ms_p50=120 first_chunk_ms_p90=200 reply_ttfa_ms_p50=300 reply_ttfa_ms_p90=420",
            ),
        )
        assertFalse("hidden Chirp stays out of the models list", withStats.contains("chirp_model="))
        listOf(googleSecret, openRouterSecret, elevenLabsSecret, minimaxSecret).forEach { secret ->
            assertFalse("ttfa dump leaked a secret", withStats.contains(secret))
        }

        val empty = dumpText(
            googleKeyPresent = true,
            ttsSource = "gemini",
            latencyStats = TtsLatencyStats(),
        )
        assertTrue("dump was: $empty", empty.contains("ttfa identity=(none) count=0"))
    }

    @Test fun `the dump prints the last online voice failure reason, outcome and no key`() {
        OnlineTtsFailureNotifier { _, _ -> }.onFailure(
            OnlineTtsFailure(
                "chirp",
                GoogleSetupException(GoogleSetupReason.API_KEY_SERVICE_BLOCKED, 403),
                OnlineTtsFailureOutcome.PARTIAL,
            ),
        )
        val dump = dumpText(googleKeyPresent = true, ttsSource = "gemini")
        val line = dump.lineSequence().first { it.startsWith("tts last failure:") }
        assertTrue(line, line.contains("backend=chirp"))
        assertTrue(line, line.contains("reason=API_KEY_SERVICE_BLOCKED"))
        assertTrue(line, line.contains("spoken_offline=false"))
        assertTrue(line, line.contains("outcome=partial"))
        assertTrue(line, Regex("""at=\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$""").containsMatchIn(line))
        assertFalse(dump.contains(googleSecret))
    }

    @Test fun `no key material ever reaches the dump`() {
        val withGoogle = dumpText(googleKeyPresent = true, ttsSource = "gemini")
        val withoutGoogle = dumpText(googleKeyPresent = false, ttsSource = "elevenlabs")
        listOf(withGoogle, withoutGoogle).forEach { dump ->
            assertFalse("dump was: $dump", dump.contains(googleSecret))
            assertFalse("dump was: $dump", dump.contains(openRouterSecret))
            assertFalse("dump was: $dump", dump.contains(elevenLabsSecret))
            assertFalse("dump was: $dump", dump.contains(minimaxSecret))
        }
    }
}
