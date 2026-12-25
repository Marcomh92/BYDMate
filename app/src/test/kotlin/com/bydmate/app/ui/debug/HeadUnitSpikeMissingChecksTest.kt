package com.bydmate.app.ui.debug

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.voice.TtsEngine
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * W-25 missing-check unit tests (checks 1, 4, 5, 6, 8, 9, 11, 16, 18, 19, 20) plus the
 * check-10 sleep-gap fix and the check-2 STT privacy contract. Checks 2, 3, 7, 10 (basic
 * classification), 12, 13, 14, 15 and 17 already have suites (`HeadUnitSpikeProbesTest`,
 * `HeadUnitSpikeWakeWatchTest`, `HeadUnitSpikeRuntimeTest`).
 *
 * Where the verdict lives in a probe/model function it is driven directly over simulated
 * signals (no device). Where the verdict is only assembled inside the ViewModel, the test
 * pins that assembly by source (the `HeadUnitSpikeRuntimeTest` source-pin precedent) and
 * says so in the test name — no behavior is claimed beyond the pin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HeadUnitSpikeMissingChecksTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun runtimeWithTts(speakResult: Boolean): HeadUnitSpikeRuntime {
        val tts = mockk<TtsEngine>(relaxed = true)
        every { tts.isReady() } returns true
        every { tts.speak(any()) } returns speakResult
        val entry = mockk<HeadUnitSpikeEntryPoint>(relaxed = true)
        every { entry.ttsEngine() } returns tts
        return HeadUnitSpikeRuntime(context, entry)
    }

    // --- Check 1: the test phrase speak leg ------------------------------------------------

    @Test
    fun `check 1 speak leg reports not-enqueued when the engine refuses the phrase`() = runTest {
        val probe = runtimeWithTts(speakResult = false).speechProbe.speakAndSample()

        assertFalse("engine refused the phrase, so check 1 cannot pass", probe.enqueued)
        assertTrue(probe.ready)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, probe.verdict)
        assertTrue(probe.reason.contains("not enqueued"))
    }

    // --- Check 4: audio mode snapshot -------------------------------------------------------

    @Test
    fun `check 4 audio snapshot reports mode -1 when the audio manager refuses every read`() {
        val audioManager = mockk<AudioManager>(relaxed = true) {
            every { mode } throws IllegalStateException("vendor refuses mode")
            every { ringerMode } throws IllegalStateException("vendor refuses ringer")
        }
        val state = HeadUnitSpikeAudioProbe(audioManager, ownUid = 1234).read()

        // The view model records CANNOT_MEASURE exactly when mode < 0 (check 4 verdict).
        assertEquals(-1, state.mode)
        assertEquals(-1, state.ringerMode)
    }

    // --- Check 2 STT privacy: recognized speech is never stored as text ---------------------

    @Test
    fun `check 2 STT outcome stores only counts and character lengths, never the utterance text`() {
        val sentinel = "Anna 06 12345678 rijdt naar Utrecht"
        val outcome = SpikeSttOutcome(
            sourceName = "VOICE_RECOGNITION",
            peakDbfs = -12.0,
            ready = true,
            language = "nl",
            utteranceCount = 1,
            utteranceChars = listOf(sentinel.length),
            failureCount = 0,
            modeName = "NORMAL(0)",
        )

        val described = outcome.describe()
        assertFalse("recognized text must never reach the record: $described", described.contains(sentinel))
        assertFalse(described.contains("12345678"))
        assertTrue(described.contains("utteranceChars=[${sentinel.length}]"))
        // Structural pin: no field can carry raw recognized text at all.
        val fieldNames = SpikeSttOutcome::class.java.declaredFields.map { it.name }
        assertTrue(fieldNames.contains("utteranceChars"))
        assertFalse(fieldNames.any { it in setOf("utterances", "rawText", "text", "transcript") })
    }

    // --- Check 6: keystore round trip ---------------------------------------------------------

    @Test
    fun `check 6 keystore probe never throws and a success is a non-exportable round trip`() {
        val outcome = HeadUnitSpikeKeystoreProbe.run()

        assertTrue("summary must be recorded either way: ${outcome.summary}", outcome.summary.isNotBlank())
        assertTrue("elapsed must be recorded: ${outcome.summary}", outcome.summary.contains("elapsedMs="))
        if (outcome.ok) {
            assertTrue(outcome.summary.contains("roundTrip=true"))
            assertTrue(outcome.summary.contains("exportable=false"))
            assertTrue(outcome.summary.contains("deleted=true"))
        } else {
            assertTrue(
                "a failed probe must say so: ${outcome.summary}",
                outcome.summary.contains("failed:") || outcome.summary.contains("roundTrip=false"),
            )
        }
    }

    // --- Check 8: PBAP call-history analyzer ---------------------------------------------------

    @Test
    fun `check 8 PBAP analyzer counts cards and missed calls without leaking names or numbers`() {
        val body = """
            BEGIN:VCARD
            VERSION:3.0
            FN:SENTINEL-NAME-88
            TEL:+31 6 9999 8888
            X-IRMC-CALL-DATETIME:20261224T093000
            MISSED:yes
            END:VCARD
            BEGIN:VCARD
            VERSION:3.0
            FN:Second Person
            TEL:+31 6 1111 2222
            X-IRMC-CALL-DATETIME:20261224T101500
            END:VCARD
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val report = CallHistoryVCardAnalyzer.analyze("telecom/mch.vcf", body, started = 0L)

        assertTrue(report.ok)
        assertEquals(2, report.cards)
        assertEquals(1, report.missedCount)
        assertTrue(report.callDateTimes.contains("20261224T093000"))
        assertTrue(report.firstCardProperties.contains("FN"))
        val described = report.describe()
        assertFalse("PBAP report must not carry contact names: $described", described.contains("SENTINEL-NAME-88"))
        assertFalse("PBAP report must not carry numbers: $described", described.contains("9999 8888"))
    }

    // --- Check 10: sleep gap excludes the sleep from awake-after-off ---------------------------

    @Test
    fun `check 10 sleep gap with the wake sample still off excludes sleep from awake-after-off`() {
        fun anch(elapsed: Long, uptime: Long, wall: Long) = SpikeWatchAnchor(
            wallMs = wall,
            elapsedMs = elapsed,
            uptimeMs = uptime,
            bootCount = 3,
            powerState = 0,
            zone = "Europe/Amsterdam",
            offsetMs = 3_600_000,
        )
        // Off anchor at elapsed=40s; last awake heartbeat at elapsed=100s (60s after off).
        val previous = anch(elapsed = 100_000L, uptime = 100_000L, wall = 1_000_000L)
            .copy(offElapsedMs = 40_000L, offWallMs = 940_000L)
        // Wake sample 300s of elapsed later, only 1s of uptime: it slept ~299s, still off.
        val sample = anch(elapsed = 400_000L, uptime = 101_000L, wall = 1_300_000L)
            .copy(offElapsedMs = 40_000L, offWallMs = 940_000L)

        val observation = wakeObservation(previous, sample)
        assertNotNull(observation)
        assertEquals(SpikeVerdict.PASS, observation!!.verdict)
        assertTrue(observation.reason.contains("unit slept"))
        // The headline number must be the pre-sleep awake span (100s-40s), NOT 360s.
        assertEquals(60_000L, observation.awakeAfterOffMs)
    }

    private fun wakeObservation(previous: SpikeWatchAnchor, sample: SpikeWatchAnchor): SpikeWakeObservation? {
        val method = HeadUnitSpikeWakeWatch::class.java.getDeclaredMethod(
            "wakeObservation",
            SpikeWatchAnchor::class.java,
            SpikeWatchAnchor::class.java,
        )
        method.isAccessible = true
        return method.invoke(HeadUnitSpikeWakeWatch, previous, sample) as SpikeWakeObservation?
    }

    // --- Check 16: ringtone during speech -------------------------------------------------------

    @Test
    fun `check 16 reports cannot-measure when the test phrase was not enqueued`() = runTest {
        val report = runtimeWithTts(speakResult = false).speechProbe.sampleRingtoneDuringSpeech()

        assertEquals(SpikeVerdict.CANNOT_MEASURE, report.verdict)
        assertTrue(report.value.contains("test phrase was not enqueued"))
    }

    // --- Checks 5, 9, 11, 18: verdicts assembled only in the view model (source pins) -----------

    @Test
    fun `check 5 timeline verdict passes only with a non-empty timeline`() {
        val vm = viewModelSource()
        assertTrue(
            vm.contains("if (events.isNotEmpty()) SpikeVerdict.PASS else SpikeVerdict.CANNOT_MEASURE"),
        )
        assertTrue(vm.contains("record(\"5 timeline\""))
    }

    @Test
    fun `check 9 seatbelt verdict compares seatbeltFL against the buckled expectation`() {
        val vm = viewModelSource()
        assertTrue(vm.contains("val expected = if (buckled) 1 else 0"))
        assertTrue(vm.contains("value == expected -> SpikeVerdict.PASS"))
        assertTrue(vm.contains("value == null -> SpikeVerdict.CANNOT_MEASURE"))
    }

    @Test
    fun `check 11 rfcomm verdict requires both channels connected and pulled`() {
        val vm = viewModelSource()
        assertTrue(vm.contains("val bothConnected = report.aConnected && report.bConnected"))
        assertTrue(vm.contains("val bothPulled = report.aPullOk && report.bPullOk"))
        assertTrue(
            vm.contains("val verdict = if (bothConnected && bothPulled) SpikeVerdict.PASS else SpikeVerdict.FAIL"),
        )
    }

    @Test
    fun `check 18 other-party verdict maps heard yes no and unknown to pass fail cannot-measure`() {
        val vm = viewModelSource()
        assertTrue(vm.contains("true -> SpikeVerdict.PASS"))
        assertTrue(vm.contains("false -> SpikeVerdict.FAIL"))
        assertTrue(vm.contains("null -> SpikeVerdict.CANNOT_MEASURE"))
        assertTrue(vm.contains("record(\"18 mic on call other-party\""))
    }

    // --- Checks 19 and 20: speech-probe verdicts (source pins; behavior pinned in di wiring) ----

    @Test
    fun `check 19 chime passes only on stream 17 started and skips an absent stream`() {
        val probe = readSource("src/main/kotlin/com/bydmate/app/ui/debug/HeadUnitSpikeSpeechProbe.kt")
        assertTrue(probe.contains("reason=stream-not-present-skipped"))
        assertTrue(probe.contains("if (playedStream == stream && started) SpikeVerdict.PASS else SpikeVerdict.FAIL"))
        assertTrue(probe.contains("runtime.voiceEarcon.chimePlayback()"))
    }

    @Test
    fun `check 20 startup verdict passes only when an onCreate trace line exists`() {
        val probe = readSource("src/main/kotlin/com/bydmate/app/ui/debug/HeadUnitSpikeSpeechProbe.kt")
        assertTrue(probe.contains("lines.isEmpty() -> SpikeVerdict.CANNOT_MEASURE"))
        assertTrue(probe.contains("onCreateMs.isNotEmpty() -> SpikeVerdict.PASS"))
        assertTrue(probe.contains("else -> SpikeVerdict.FAIL"))
        assertTrue(probe.contains("app onCreate"))
    }

    private fun viewModelSource(): String =
        readSource("src/main/kotlin/com/bydmate/app/ui/debug/HeadUnitSpikeViewModel.kt")

    private fun readSource(relativePath: String): String {
        val candidates = listOf(File(relativePath), File("app/$relativePath"))
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from user.dir=${System.getProperty("user.dir")}")
        return file.readText(Charsets.UTF_8)
    }
}
