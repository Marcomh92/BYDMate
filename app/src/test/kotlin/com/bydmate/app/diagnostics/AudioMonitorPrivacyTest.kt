package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the recorder lets reach a file. */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorPrivacyTest {

    @get:Rule val folder = TemporaryFolder()

    /** The body of the dump the monitor's start saved for [part], without its header line. */
    private fun AudioMonitorRig.body(part: AudioDumpPart) = dumps(part).single().substringAfter('\n')

    @Test
    fun `paired names are hidden whole, ignoring case, in dumps and log lines`() = monitorTest(folder.root) { rig ->
        rig.privateNames = { listOf("Vera", " Vera's Phone Pro ", "Al", "Car 12345678") }
        rig.readDump = { "VERA'S PHONE PRO, vera, Veranda, Al, Car 12345678.\n" }
        rig.recorder().setEnabled(true)

        pass(2_000)

        val expected = "<name>, <name>, Veranda, Al, <name>.\n"
        assertEquals(expected, rig.body(AudioDumpPart.AUDIO))
        assertEquals(expected, rig.body(AudioDumpPart.LOG_LINES))
    }

    @Test
    fun `dump text loses phone numbers and keeps hex columns and counters`() = monitorTest(folder.root) { rig ->
        rig.readDump = {
            "+31 6 12345678 / 06-12345678 / 0612345678 / 31612345678 " +
                "00000000 1f000000 frames=123456789 bytes: 98765432101\n"
        }
        rig.recorder().setEnabled(true)

        pass(2_000)

        assertEquals(
            "<phone> / <phone> / <phone> / <phone> 00000000 1f000000 frames=123456789 bytes: 98765432101\n",
            rig.body(AudioDumpPart.AUDIO),
        )
    }

    @Test
    fun `without the paired names the dump is still saved and masked`() = monitorTest(folder.root) { rig ->
        rig.privateNames = { throw SecurityException("no bluetooth permission") }
        rig.readDump = { "dialled 0612345678\n" }
        rig.recorder().setEnabled(true)

        pass(2_000)

        assertEquals("dialled <phone>\n", rig.body(AudioDumpPart.AUDIO))
    }

    @Test
    fun `event strings are masked while measurements stay numeric`() = monitorTest(folder.root) { rig ->
        rig.recorder().setEnabled(true)

        AudioMonitor.event("voice", "probe") {
            listOf(
                "s" to "call 0612345678",
                "t" to "\u043f\u0440\u0438\u0432\u0435\u0442",
                "n" to 31612345678L,
            )
        }
        pass(1_000)

        val timeline = rig.timeline()
        assertTrue(timeline, timeline.contains(" voice probe s=call_<phone> t=<text> n=31612345678\n"))
    }
}
