package com.bydmate.app.ui.debug

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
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
 * W-25 store contract (H1): recorded results are append-only under unique persisted ids so a
 * repeat recording of one check never overwrites the previous one; the timeline, wake anchor
 * and last wake observation round-trip through the spike preferences; legacy pre-W-25 lines
 * still decode and malformed lines are skipped instead of crashing the screen.
 *
 * Break vectors pinned here: same-item repeats replacing earlier lines, id reuse after a
 * clear, newline/pipe injection splitting one record into two, unbounded growth, cleared
 * results silently resurrecting the id sequence, and a watch clear taking the armed flag
 * (which must survive so the installer can resume the watch) with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HeadUnitSpikeStoreTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var store: HeadUnitSpikeStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prefs = context.getSharedPreferences(HeadUnitSpikeStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = HeadUnitSpikeStore(prefs)
    }

    @Test
    fun `repeated recordings of one check append under fresh ids and never replace`() {
        store.addResult("1 TTS speak", "first run", SpikeVerdict.PASS, wallMs = 1_000L)
        val updated = store.addResult("1 TTS speak", "second run", SpikeVerdict.FAIL, wallMs = 2_000L)

        assertEquals(2, updated.size)
        assertEquals(listOf("r1", "r2"), updated.map { it.id })
        assertEquals(listOf("first run", "second run"), updated.map { it.value })
        assertEquals(listOf(SpikeVerdict.PASS, SpikeVerdict.FAIL), updated.map { it.verdict })
        assertEquals(updated, store.results())
    }

    @Test
    fun `clearing results keeps the id sequence so ids stay unique`() {
        store.addResult("7 clock", "before clear", wallMs = 1L)
        store.clearResults()
        assertTrue(store.results().isEmpty())

        val updated = store.addResult("7 clock", "after clear", wallMs = 2L)
        assertEquals(listOf("r2"), updated.map { it.id })
    }

    @Test
    fun `newlines and pipes in item and value cannot split a record into two lines`() {
        val updated = store.addResult("4 audio\nmode", "mode=NORMAL|ringer=SILENT\nextra", wallMs = 5L)

        assertEquals(1, updated.size)
        assertEquals("4 audio mode", updated.single().item)
        assertEquals("mode=NORMAL/ringer=SILENT extra", updated.single().value)
        assertEquals(updated, store.results())
    }

    @Test
    fun `verdicts round-trip including null and the couldn't-measure label`() {
        store.addResult("a", "v", SpikeVerdict.PASS)
        store.addResult("b", "v", SpikeVerdict.CANNOT_MEASURE)
        store.addResult("c", "v")

        assertEquals(
            listOf(SpikeVerdict.PASS, SpikeVerdict.CANNOT_MEASURE, null),
            store.results().map { it.verdict },
        )
        assertEquals("PASS", SpikeVerdict.PASS.label)
        assertEquals("FAIL", SpikeVerdict.FAIL.label)
        assertEquals("COULD NOT MEASURE", SpikeVerdict.CANNOT_MEASURE.label)
        assertEquals(SpikeVerdict.FAIL, SpikeVerdict.fromName("FAIL"))
        assertNull(SpikeVerdict.fromName("legacy-name"))
        assertNull(SpikeVerdict.fromName(""))
    }

    @Test
    fun `legacy pre-W-25 lines decode by item and malformed lines are skipped`() {
        prefs.edit()
            .putString("results", "1 TTS speak|legacy value\nno-separator-here\n|leading-sep")
            .commit()

        val results = store(prefs).results()
        assertEquals(1, results.size)
        assertEquals("legacy-0", results.single().id)
        assertEquals("1 TTS speak", results.single().item)
        assertEquals("legacy value", results.single().value)
        assertNull(results.single().verdict)
    }

    @Test
    fun `results stay bounded to the newest entries`() {
        repeat(505) { index -> store.addResult("item", "value-$index", wallMs = index.toLong()) }

        val results = store.results()
        assertEquals(500, results.size)
        assertEquals("value-5", results.first().value)
        assertEquals("value-504", results.last().value)
    }

    @Test
    fun `timeline events append in order and persist`() {
        store.appendEvent(SpikeTimelineEvent(100L, 10L, "power", "first"))
        val updated = store.appendEvent(SpikeTimelineEvent(200L, 20L, "power", "second"))

        assertEquals(listOf(100L, 200L), updated.map { it.wallMs })
        assertEquals(updated, store.timeline())
        store.clearTimeline()
        assertTrue(store.timeline().isEmpty())
    }

    @Test
    fun `watch anchor round-trips nulls and values`() {
        assertNull(store.watchAnchor())

        val sparse = SpikeWatchAnchor(
            wallMs = 1_000L, elapsedMs = 500L, uptimeMs = 400L, bootCount = 3,
        )
        store.saveWatchAnchor(sparse)
        assertEquals(sparse, store.watchAnchor())

        val full = sparse.copy(
            powerState = 0, gear = 1, belt = 0,
            ignitionReady = false, ignitionPowered = true, ignitionPower = "POWERED",
            offElapsedMs = 300L, offWallMs = 900L,
            zone = "Europe/Amsterdam", offsetMs = 3_600_000,
        )
        store.saveWatchAnchor(full)
        assertEquals(full, store.watchAnchor())
    }

    @Test
    fun `last wake round-trips and an unknown stored verdict reads as none`() {
        assertNull(store.lastWake())

        val snapshot = SpikeWakeSnapshot(42L, SpikeVerdict.PASS, "unit slept")
        store.saveLastWake(snapshot)
        assertEquals(snapshot, store.lastWake())

        prefs.edit().putString("wake_verdict", "BOGUS").commit()
        assertNull(store.lastWake())
    }

    @Test
    fun `clearing watch data clears anchor events and wake but keeps the armed flag`() {
        store.setWatchArmed(true)
        store.saveWatchAnchor(SpikeWatchAnchor(wallMs = 1L, elapsedMs = 1L, uptimeMs = 1L, bootCount = 1))
        store.appendWatchEvent(SpikeTimelineEvent(1L, 1L, "watch", "start"))
        store.saveLastWake(SpikeWakeSnapshot(1L, SpikeVerdict.FAIL, "stayed awake"))

        store.clearWatchData()

        assertTrue("the armed flag must survive so the installer resumes the watch", store.watchArmed())
        assertNull(store.watchAnchor())
        assertTrue(store.watchEvents().isEmpty())
        assertNull(store.lastWake())
    }

    @Test
    fun `every write bumps the change version a polling screen watches`() {
        val before = HeadUnitSpikeStore.changeVersion
        store.addResult("x", "y")
        assertEquals(before + 1, HeadUnitSpikeStore.changeVersion)
        store.appendEvent(SpikeTimelineEvent(1L, 1L, "s", "d"))
        assertEquals(before + 2, HeadUnitSpikeStore.changeVersion)
        assertFalse(HeadUnitSpikeStore.changeVersion == before)
    }

    private fun store(prefs: SharedPreferences): HeadUnitSpikeStore = HeadUnitSpikeStore(prefs)
}
