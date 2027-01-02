package com.bydmate.app.diagnostics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A level or mute the app did not write is reported; its own writes are not. */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorVolumeWatchTest {

    @get:Rule val folder = TemporaryFolder()

    private fun AudioMonitorRig.foreignChanges(): List<String> = timeline().lines()
        .filter { it.contains(" audio changed-by-other ") }
        .map { it.substringAfter(" audio changed-by-other ") }

    private fun TestScope.start(rig: AudioMonitorRig) {
        rig.recorder().setEnabled(true)
        pass(20_000)
    }

    @Test
    fun `the app's own write is not reported`() = monitorTest(folder.root) { rig ->
        start(rig)

        AudioMonitor.event("media", "volume-write") { listOf("from" to 12, "to" to 1) }
        rig.system.streams[3] = "1/30"
        pass(5_000)

        assertEquals(emptyList<String>(), rig.foreignChanges())
        assertEquals(listOf("monitor_start"), rig.dumpReasons())
    }

    @Test
    fun `a level written by somebody else is reported and dumped`() = monitorTest(folder.root) { rig ->
        start(rig)
        AudioMonitor.event("media", "volume-write") { listOf("from" to 12, "to" to 1) }

        rig.system.streams[3] = "7/30"
        pass(5_000)

        assertEquals(listOf("stream=3 level=7 muted=false"), rig.foreignChanges())
        assertEquals(listOf("monitor_start", "volume_changed"), rig.dumpReasons())
    }

    @Test
    fun `a mute and a change on stream 14 are reported`() = monitorTest(folder.root) { rig ->
        start(rig)

        rig.system.streams[3] = "12/30/muted"
        pass(3_000)
        rig.system.streams[14] = "2/10"
        pass(3_000)

        assertEquals(
            listOf("stream=3 level=12 muted=true", "stream=14 level=2 muted=false"),
            rig.foreignChanges(),
        )
    }

    @Test
    fun `a broadcast that arrives before the write's event is still the app's own`() =
        monitorTest(folder.root) { rig ->
            start(rig)

            rig.system.streams[3] = "2/30"
            rig.system.announce("volume.s3", listOf("stream" to 3, "value" to 2, "prev" to 12))
            runCurrent()
            pass(200)
            AudioMonitor.event("media", "volume-write") { listOf("from" to 12, "to" to 2) }
            pass(5_000)

            assertEquals(emptyList<String>(), rig.foreignChanges())
        }
}
