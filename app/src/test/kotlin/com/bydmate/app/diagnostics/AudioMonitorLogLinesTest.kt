package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The log followed every 15 s, and the last minute of it saved with each series. */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorLogLinesTest {

    @get:Rule val folder = TemporaryFolder()

    private val base = AudioMonitorRig.BASE_WALL_MS

    /** A `logcat -v time` line stamped [wallMs]. */
    private fun line(wallMs: Long, message: String): String {
        val stamp = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.US)
            .format(Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()))
        return "$stamp D/AudioTrack(  812): $message\n"
    }

    private fun AudioMonitorRig.periodicBodies(): List<String> = dumps(AudioDumpPart.LOG_LINES)
        .filter { it.substringBefore('\n').contains("reason=periodic ") }
        .map { it.substringAfter('\n') }

    @Test
    fun `a series saves the last 60 s, the periodic read overlaps and keeps each line once`() =
        monitorTest(folder.root) { rig ->
            val first = line(base + 1_000, "first")
            val second = line(base + 2_000, "second")
            var log = first + second
            rig.readLogLines = { log }
            rig.recorder().setEnabled(true)
            pass(16_000)

            log = second + line(base + 20_000, "third")
            pass(15_000)

            // The series of the start read at 750 ms, then the two periodic reads.
            assertEquals(listOf(base + 750 - 60_000, null, base), rig.logSinces)
            assertEquals(listOf(first + second, line(base + 20_000, "third")), rig.periodicBodies())
            assertTrue(
                rig.dumps(AudioDumpPart.LOG_LINES).first().let {
                    it.contains("reason=monitor_start ") && it.endsWith(first + second)
                },
            )
            assertTrue("no gap while the reads overlap", !rig.timeline().contains(" dump log-gap "))
        }

    @Test
    fun `lines lost between two reads are recorded as a gap and read markers are kept each time`() =
        monitorTest(folder.root) { rig ->
            val markers = "[cut: older lines left out]\n[timeout 1000ms]\n"
            var log = markers + line(base + 1_000, "first")
            rig.readLogLines = { log }
            rig.recorder().setEnabled(true)
            pass(16_000)

            log = markers + line(base + 25_000, "much later")
            pass(15_000)

            assertEquals(1, rig.timeline().lines().count { it.contains(" dump log-gap ") })
            val bodies = rig.periodicBodies()
            assertEquals(2, bodies.size)
            assertEquals(markers + line(base + 25_000, "much later"), bodies[1])
        }

    @Test
    fun `a December line read in January belongs to last year`() = monitorTest(folder.root) { rig ->
        val newYear = LocalDateTime.of(2027, 1, 1, 0, 0, 0).atZone(ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        rig.wallClock = { newYear + 5_000 + testScheduler.currentTime }
        val log = line(newYear - 1_000, "old year") + line(newYear + 1_000, "new year")
        rig.readLogLines = { log }
        rig.recorder().setEnabled(true)

        pass(31_000)

        assertEquals(newYear + 1_000 - 2_000, rig.logSinces.last())
    }
}
