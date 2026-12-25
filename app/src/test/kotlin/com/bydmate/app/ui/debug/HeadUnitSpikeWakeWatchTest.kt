package com.bydmate.app.ui.debug

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.testkit.fakeDiPars
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/**
 * Check 10 (W-25 H3): the wake watch classification over simulated anchors — the bench
 * `signals gapMs=…` command shifts the sample's elapsed time exactly like these anchors —
 * plus the persistence contract around arming. The classification and anchor-merge helpers
 * are private to the watch object, so they are invoked reflectively with hand-built anchors:
 * that keeps the test on the pure decision (slept / stayed awake / rebooted / too short /
 * never seen off) without driving the one-second sampling loop on real threads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HeadUnitSpikeWakeWatchTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences(HeadUnitSpikeStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        HeadUnitSpikeWakeWatch.disarm(context)
    }

    @Suppress("LongParameterList") // one knob per SpikeWatchAnchor field the cases vary
    private fun anchor(
        wallMs: Long = 1_000_000L,
        elapsedMs: Long = 100_000L,
        uptimeMs: Long = 100_000L,
        bootCount: Int = 3,
        powerState: Int? = 0,
        offElapsedMs: Long? = null,
        offWallMs: Long? = null,
    ): SpikeWatchAnchor = SpikeWatchAnchor(
        wallMs = wallMs,
        elapsedMs = elapsedMs,
        uptimeMs = uptimeMs,
        bootCount = bootCount,
        powerState = powerState,
        gear = 0,
        belt = 1,
        offElapsedMs = offElapsedMs,
        offWallMs = offWallMs,
        zone = "Europe/Amsterdam",
        offsetMs = 3_600_000,
    )

    private fun wakeObservation(previous: SpikeWatchAnchor, sample: SpikeWatchAnchor): SpikeWakeObservation? {
        val method = HeadUnitSpikeWakeWatch::class.java.getDeclaredMethod(
            "wakeObservation",
            SpikeWatchAnchor::class.java,
            SpikeWatchAnchor::class.java,
        )
        method.isAccessible = true
        return method.invoke(HeadUnitSpikeWakeWatch, previous, sample) as SpikeWakeObservation?
    }

    /** An anchor that has been off for [offForMs] and whose clocks sit at the given sample. */
    private fun offAnchor(offForMs: Long, elapsedMs: Long = 100_000L, uptimeMs: Long = 100_000L): SpikeWatchAnchor =
        anchor(
            elapsedMs = elapsedMs,
            uptimeMs = uptimeMs,
            offElapsedMs = elapsedMs - offForMs,
            offWallMs = 1_000_000L - offForMs,
        )

    @Test
    fun `an ordinary one-second interval is not a wake gap`() {
        val previous = offAnchor(offForMs = 10_000L)
        val sample = anchor(
            wallMs = 1_001_000L, elapsedMs = 101_000L, uptimeMs = 101_000L,
            offElapsedMs = previous.offElapsedMs, offWallMs = previous.offWallMs,
        )
        assertNull(wakeObservation(previous, sample))
    }

    @Test
    fun `elapsed advancing without uptime after the car went off is a slept PASS`() {
        val previous = offAnchor(offForMs = 60_000L)
        val sample = anchor(
            wallMs = 1_120_000L, elapsedMs = 220_000L, uptimeMs = 101_000L,
            offElapsedMs = previous.offElapsedMs, offWallMs = previous.offWallMs,
        )

        val observation = wakeObservation(previous, sample)
        assertEquals(SpikeVerdict.PASS, observation?.verdict)
        assertEquals(119_000L, observation?.sleepMs)
        assertFalse(observation!!.rebooted)
        assertTrue(observation.reason, observation.reason.contains("unit slept"))
        // The observation carries the pre-gap and post-gap vehicle state it claims to report.
        assertEquals(previous.elapsedMs, observation.previousElapsedMs)
        assertEquals(sample.powerState, observation.wakePowerState)
    }

    @Test
    fun `elapsed and uptime advancing together for minutes after off is a stayed-awake FAIL`() {
        val previous = offAnchor(offForMs = 180_000L)
        val sample = anchor(
            wallMs = 1_180_000L, elapsedMs = 280_000L, uptimeMs = 280_000L,
            offElapsedMs = previous.offElapsedMs, offWallMs = previous.offWallMs,
        )

        val observation = wakeObservation(previous, sample)
        assertEquals(SpikeVerdict.FAIL, observation?.verdict)
        assertEquals(0L, observation?.sleepMs)
        assertTrue(observation!!.reason.contains("stayed awake"))
        assertTrue(
            "awake-after-off is measured from the off anchor: ${observation.awakeAfterOffMs}",
            (observation.awakeAfterOffMs ?: 0L) >= 180_000L,
        )
    }

    @Test
    fun `a boot-count change or elapsed reset after off is a rebooted PASS`() {
        val previous = offAnchor(offForMs = 60_000L)
        val rebootedByCount = anchor(
            wallMs = 1_300_000L, elapsedMs = 5_000L, uptimeMs = 5_000L, bootCount = 4,
            offElapsedMs = previous.offElapsedMs, offWallMs = previous.offWallMs,
        )
        val observation = wakeObservation(previous, rebootedByCount)
        assertEquals(SpikeVerdict.PASS, observation?.verdict)
        assertTrue(observation!!.rebooted)
        assertTrue(observation.reason, observation.reason.contains("rebooted"))

        val resetElapsed = rebootedByCount.copy(bootCount = 3)
        assertTrue(wakeObservation(previous, resetElapsed)!!.rebooted)
    }

    @Test
    fun `a sleep before the car was ever seen off cannot measure the off answer`() {
        val previous = anchor(offElapsedMs = null)
        val sample = anchor(wallMs = 1_120_000L, elapsedMs = 220_000L, uptimeMs = 101_000L)
        val observation = wakeObservation(previous, sample)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, observation?.verdict)
        assertTrue(observation!!.reason.contains("not seen off"))
    }

    @Test
    fun `a gap too short to judge after off cannot measure instead of failing`() {
        val previous = offAnchor(offForMs = 10_000L)
        // 70 s gap: past the gap threshold, both clocks together, but under the judge floor.
        val sample = anchor(
            wallMs = 1_070_000L, elapsedMs = 170_000L, uptimeMs = 170_000L,
            offElapsedMs = previous.offElapsedMs, offWallMs = previous.offWallMs,
        )
        val observation = wakeObservation(previous, sample)
        assertEquals(SpikeVerdict.CANNOT_MEASURE, observation?.verdict)
        assertTrue(observation!!.reason.contains("too short"))
    }

    @Test
    fun `unknown boot counts never invent a reboot`() {
        val previous = offAnchor(offForMs = 180_000L).copy(bootCount = -1)
        val sample = anchor(
            wallMs = 1_180_000L, elapsedMs = 280_000L, uptimeMs = 280_000L, bootCount = -1,
            offElapsedMs = previous.offElapsedMs, offWallMs = previous.offWallMs,
        )
        val observation = wakeObservation(previous, sample)
        assertFalse(observation!!.rebooted)
        assertEquals(SpikeVerdict.FAIL, observation.verdict)
    }

    // --- The sampling tick against a real store and a fake feed ------------------------------------

    private val latestTick = MutableStateFlow<CarSignalsTick?>(null)

    private val entry: HeadUnitSpikeEntryPoint = mockk {
        val feed = mockk<CarSignalsFeed> { every { latest } returns latestTick }
        every { carSignalsFeed() } returns feed
        every { ignitionSource() } throws IllegalStateException("no ignition source in this test")
    }

    private fun publishFeedTick(powerState: Int, ageMs: Long) {
        val measuredAt = SystemClock.elapsedRealtime() - ageMs
        latestTick.value = CarSignalsTick(
            data = fakeDiPars(powerState = powerState),
            measuredAtElapsedMs = measuredAt,
            receivedAtWallMs = System.currentTimeMillis() - ageMs,
        )
    }

    /** Persists the last sample before a gap: car off [offForMs] ago, last seen [seenAgoMs] ago. */
    private fun saveOffAnchor(offForMs: Long, seenAgoMs: Long, awakeForMs: Long) {
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        HeadUnitSpikeStore.open(context).saveWatchAnchor(
            anchor(
                wallMs = wall - seenAgoMs,
                elapsedMs = elapsed - seenAgoMs,
                uptimeMs = SystemClock.uptimeMillis() - awakeForMs,
                bootCount = -1,
                offElapsedMs = elapsed - offForMs,
                offWallMs = wall - offForMs,
            ),
        )
    }

    private fun sampleOnce() {
        val method = HeadUnitSpikeWakeWatch::class.java.getDeclaredMethod(
            "tick",
            Context::class.java,
            HeadUnitSpikeEntryPoint::class.java,
            HeadUnitSpikeStore::class.java,
            HeadUnitSpikeClockProbe::class.java,
            Long::class.javaPrimitiveType,
        )
        method.isAccessible = true
        method.invoke(
            HeadUnitSpikeWakeWatch,
            context,
            entry,
            HeadUnitSpikeStore.open(context),
            HeadUnitSpikeClockProbe(context),
            0L,
        )
    }

    private fun wakeResults(): List<SpikeResult> =
        HeadUnitSpikeStore.open(context).results().filter { it.item == "10 wake" }

    @Test
    fun `M6 the state after wake comes from the first fresh tick and not the pre-sleep one`() {
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        saveOffAnchor(offForMs = 600_000L, seenAgoMs = 600_000L, awakeForMs = 1_000L)
        publishFeedTick(powerState = 0, ageMs = 600_000L)

        sampleOnce()
        assertTrue("the feed still holds the pre-sleep tick", wakeResults().isEmpty())

        publishFeedTick(powerState = 2, ageMs = 0L)
        sampleOnce()

        val result = wakeResults().single()
        assertEquals(SpikeVerdict.PASS, result.verdict)
        assertTrue(result.value, result.value.contains("after[power=2"))
    }

    @Test
    fun `M6 a feed that stays stale is judged after thirty samples`() {
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        saveOffAnchor(offForMs = 700_000L, seenAgoMs = 700_000L, awakeForMs = 1_000L)
        publishFeedTick(powerState = 0, ageMs = 700_000L)

        repeat(30) { sampleOnce() }
        assertTrue(wakeResults().isEmpty())

        sampleOnce()
        assertEquals(1, wakeResults().size)
    }

    @Test
    fun `L8 a unit still awake fifteen minutes after the car went off is recorded once`() {
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        saveOffAnchor(offForMs = 900_000L, seenAgoMs = 1_000L, awakeForMs = 1_000L)
        publishFeedTick(powerState = 0, ageMs = 0L)

        sampleOnce()
        sampleOnce()

        val result = wakeResults().single()
        assertEquals(SpikeVerdict.FAIL, result.verdict)
        assertTrue(result.value, result.value.contains("stayed awake"))
    }

    // --- Off-anchor merge and transition reporting ---------------------------------------------

    private fun withOffAnchor(
        previous: SpikeWatchAnchor?,
        sample: SpikeWatchAnchor,
    ): Pair<SpikeWatchAnchor, Boolean> {
        val method = HeadUnitSpikeWakeWatch::class.java.getDeclaredMethod(
            "withOffAnchor",
            SpikeWatchAnchor::class.java,
            SpikeWatchAnchor::class.java,
        )
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(HeadUnitSpikeWakeWatch, previous, sample) as Pair<SpikeWatchAnchor, Boolean>
    }

    @Test
    fun `off anchor is set on the first off sample kept while off and cleared when power returns`() {
        val (set, changedOnSet) = withOffAnchor(null, anchor(elapsedMs = 50_000L, powerState = 0))
        assertTrue(changedOnSet)
        assertEquals(50_000L, set.offElapsedMs)

        val (kept, changedWhileOff) = withOffAnchor(set, anchor(elapsedMs = 60_000L, powerState = 0))
        assertFalse(changedWhileOff)
        assertEquals(50_000L, kept.offElapsedMs)

        val (cleared, changedOnPower) = withOffAnchor(kept, anchor(elapsedMs = 70_000L, powerState = 2))
        assertTrue(changedOnPower)
        assertNull(cleared.offElapsedMs)

        // A missing power reading leaves the anchor alone rather than clearing it.
        val (untouched, changedOnNull) = withOffAnchor(kept, anchor(elapsedMs = 80_000L, powerState = null))
        assertFalse(changedOnNull)
        assertEquals(50_000L, untouched.offElapsedMs)
    }

    @Test
    fun `transitions report power gear and belt changes and stay quiet when nothing changed`() {
        val method = HeadUnitSpikeWakeWatch::class.java.getDeclaredMethod(
            "transitions",
            SpikeWatchAnchor::class.java,
            SpikeWatchAnchor::class.java,
        )
        method.isAccessible = true
        fun transitions(previous: SpikeWatchAnchor?, sample: SpikeWatchAnchor): List<Pair<String, String>> {
            @Suppress("UNCHECKED_CAST")
            return method.invoke(HeadUnitSpikeWakeWatch, previous, sample) as List<Pair<String, String>>
        }

        val before = anchor(powerState = 2).copy(gear = 3, belt = 1)
        assertTrue(transitions(before, before).isEmpty())
        assertTrue(transitions(null, before).isEmpty())

        val after = before.copy(powerState = 0, gear = 0, belt = 0)
        assertEquals(
            listOf("power" to "2 -> 0", "gear" to "3 -> 0", "belt" to "1 -> 0"),
            transitions(before, after),
        )
    }

    // --- Arming persistence and the debug installer ----------------------------------------------

    @Test
    fun `resumeIfArmed is a no-op while the watch was never armed`() {
        HeadUnitSpikeWakeWatch.resumeIfArmed(context)
        assertFalse(HeadUnitSpikeWakeWatch.isRunning())
    }

    @Test
    fun `disarm persists the flag off and stops the loop without erasing observations`() {
        val store = HeadUnitSpikeStore.open(context)
        store.setWatchArmed(true)
        store.saveLastWake(SpikeWakeSnapshot(9L, SpikeVerdict.PASS, "unit slept"))

        HeadUnitSpikeWakeWatch.disarm(context)

        assertFalse(store.watchArmed())
        assertFalse(HeadUnitSpikeWakeWatch.isRunning())
        assertEquals(SpikeVerdict.PASS, store.lastWake()?.verdict)
    }

    @Test
    fun `debug installer resumes the armed watch at process start and serves no data`() {
        val installer = readSource("src/debug/kotlin/com/bydmate/app/bench/SpikeWakeInstaller.kt")
        assertTrue(installer.contains("HeadUnitSpikeWakeWatch.resumeIfArmed"))
        assertTrue("onCreate must succeed so process start continues", installer.contains("return true"))

        val manifest = readSource("src/debug/AndroidManifest.xml")
        assertTrue(
            "the installer is declared in the debug-only manifest",
            manifest.contains(".bench.SpikeWakeInstaller"),
        )
    }

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from user.dir=${System.getProperty("user.dir")}")
        return file.readText(Charsets.UTF_8)
    }
}
