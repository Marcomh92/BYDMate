package com.bydmate.app.ui.debug

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * W-25 export contract: the single export file carries the device and clock header, every
 * recorded result with its verdict label, the timeline, the wake-watch events and the last
 * wake observation — and nothing else. Recorded values in this suite are the content-free
 * counts/flags/modes the probes write, so a phone-content sentinel (a dialled number, a
 * message text, a contact name) must never appear because it was never recorded; the export
 * also must not invent result rows for an empty store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class HeadUnitSpikeExportTest {

    private lateinit var context: Context
    private lateinit var store: HeadUnitSpikeStore

    private val clock = SpikeClockState(
        nowMs = 1_700_000_000_000L,
        elapsedMs = 123_456L,
        uptimeMs = 120_000L,
        bootWallMs = 1_699_999_876_544L,
        timeZoneId = "Europe/Amsterdam",
        offsetMs = 3_600_000,
        autoTime = 1,
        autoTimeZone = 1,
        persistedTimeZone = "Europe/Amsterdam",
        localeTag = "en-NL",
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences(HeadUnitSpikeStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = HeadUnitSpikeStore(prefs)
    }

    private fun seedContentFreeRecords() {
        store.addResult("1 TTS speak", "ready=true enqueued=true", SpikeVerdict.PASS, wallMs = 1_700_000_100_000L)
        store.addResult("4 audio mode", "mode=NORMAL(0) ringer=NORMAL(2)", SpikeVerdict.CANNOT_MEASURE, wallMs = 1_700_000_200_000L)
        store.addResult("9 seatbeltFL buckled", "value=1 expected=1", SpikeVerdict.FAIL, wallMs = 1_700_000_300_000L)
        store.appendEvent(SpikeTimelineEvent(1_700_000_050_000L, 1_000L, "powerState", "first seen=2"))
        store.appendWatchEvent(SpikeTimelineEvent(1_700_000_060_000L, 2_000L, "watch", "start"))
        store.saveLastWake(SpikeWakeSnapshot(1_700_000_400_000L, SpikeVerdict.PASS, "unit slept sleepMs=60000"))
    }

    @Test
    fun `export carries header results timeline wake events and last wake with verdict labels`() {
        seedContentFreeRecords()

        val text = HeadUnitSpikeExport.buildText(store, clock)

        assertTrue(text.startsWith("Head-unit spike export (P8-S2 / W-25)"))
        assertTrue(text.contains("tz=Europe/Amsterdam (+01:00)"))
        assertTrue("device model line present", Regex("device=\\S+ \\S+ android=").containsMatchIn(text))
        assertTrue(text.contains("clock=now="))
        assertTrue(text.contains("== results (3) =="))
        assertTrue(text, text.contains("[r1]"))
        assertTrue(text, text.contains("PASS | 1 TTS speak | ready=true enqueued=true"))
        assertTrue(text, text.contains("COULD NOT MEASURE | 4 audio mode"))
        assertTrue(text, text.contains("FAIL | 9 seatbeltFL buckled"))
        assertTrue(text.contains("== timeline (1) =="))
        assertTrue(text, text.contains("powerState: first seen=2"))
        assertTrue(text.contains("== wake watch events (1) =="))
        assertTrue(text, text.contains("watch: start"))
        assertTrue(text.contains("== last wake observation =="))
        assertTrue(text, text.contains("verdict=PASS"))
        assertTrue(text, text.contains("unit slept sleepMs=60000"))
        assertTrue(text.endsWith("end of export"))
    }

    @Test
    fun `export of an empty store invents no rows and says none recorded`() {
        val text = HeadUnitSpikeExport.buildText(store, clock)

        assertTrue(text.contains("== results (0) =="))
        assertTrue(text.contains("== timeline (0) =="))
        assertTrue(text.contains("== wake watch events (0) =="))
        assertTrue(text.contains("none recorded"))
        assertFalse(text.contains("[r1]"))
    }

    @Test
    fun `export contains no phone-content shapes for the content-free records the probes write`() {
        seedContentFreeRecords()

        val text = HeadUnitSpikeExport.buildText(store, clock)

        // Sentinels that phone content would take; none of the producers write these shapes.
        assertFalse("no dialled numbers", Regex("\\+\\d{8,}").containsMatchIn(text))
        assertFalse("no tel: URIs", text.contains("tel:"))
        assertFalse("no message bodies", text.contains("message body"))
        assertFalse("no contact names", text.contains("Anna de Vries"))
    }

    @Test
    fun `write creates the spike directory and stores the exact export text`() {
        seedContentFreeRecords()
        val text = HeadUnitSpikeExport.buildText(store, clock)

        val file: File = HeadUnitSpikeExport.write(context, text)

        assertTrue(file.isFile)
        assertEquals("spike", file.parentFile?.name)
        assertTrue(file.name, file.name.startsWith("head-unit-spike-") && file.name.endsWith(".txt"))
        assertEquals(text, file.readText(Charsets.UTF_8))
    }
}
