package com.bydmate.app.diagnostics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorRecorderTest {

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `while never switched on nothing is evaluated, read or written`() = monitorTest(folder.root) { rig ->
        val recorder = rig.recorder()
        recorder.resumeIfEnabled()
        var evaluated = false

        AudioMonitor.event("duck", "begin") {
            evaluated = true
            emptyList()
        }
        AudioMonitor.requestSystemDump("call")
        pass(5_000)

        assertFalse(evaluated)
        assertFalse(AudioMonitor.isOn)
        assertTrue(rig.reads.isEmpty())
        assertFalse(rig.directory.exists())
        assertEquals(AudioMonitorRecorder.State(isOn = false, storedBytes = 0L), recorder.state.value)
        assertEquals(AudioMonitorRecorder.Export.Empty, recorder.export())
        assertTrue(rig.downloads.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `an event is on disk within a second of switching on`() = monitorTest(folder.root) { rig ->
        val recorder = rig.recorder()
        recorder.setEnabled(true)

        AudioMonitor.event("duck", "begin") { listOf("from" to 12, "to" to 1) }
        AudioMonitor.event("duck", "broken") { error("the caller's lambda must not surface") }
        pass(1_000)

        assertTrue(rig.timeline(), rig.timeline().contains(" 0 duck begin from=12 to=1\n"))
        assertTrue(recorder.state.value.isOn)
        assertEquals(
            (rig.segmentFiles() + rig.dumpFiles()).sumOf { it.length() },
            recorder.state.value.storedBytes,
        )
    }

    @Test
    fun `a new recorder after a kill keeps the recording and says it resumed`() = monitorTest(folder.root) { rig ->
        // Its own scheduler, abandoned after the write: that is the killed process.
        val killed = TestCoroutineScheduler()
        rig.recorder(StandardTestDispatcher(killed)).setEnabled(true)
        AudioMonitor.event("tts", "before-restart")
        killed.runCurrent()

        val recorder = rig.recorder()
        assertTrue("the switch survives the restart", recorder.state.value.isOn)
        recorder.resumeIfEnabled()
        recorder.resumeIfEnabled()
        pass(1_000)

        val timeline = rig.timeline()
        assertTrue(timeline, timeline.contains(" tts before-restart\n"))
        assertEquals(timeline, 1, timeline.lines().count { it.contains(" monitor resumed ") })
    }

    @Test
    fun `a line torn by a restart is not glued to the next one`() = monitorTest(folder.root) { rig ->
        val torn = File(rig.directory, "segments/segment_000001.txt")
        torn.parentFile!!.mkdirs()
        torn.writeText("half a li")
        rig.preferences["enabled"] = true

        rig.recorder().resumeIfEnabled()
        pass(1_000)

        assertEquals("half a li", torn.readText())
        assertTrue(rig.segmentFiles().last().readText().contains(" monitor resumed "))
    }

    @Test
    fun `switching off stops recording and keeps what was collected`() = monitorTest(folder.root) { rig ->
        val recorder = rig.recorder()
        recorder.setEnabled(true)
        AudioMonitor.event("tts", "kept")
        pass(2_000)

        recorder.setEnabled(false)
        var evaluated = false
        AudioMonitor.event("tts", "late") {
            evaluated = true
            emptyList()
        }
        pass(2_000)

        assertFalse(evaluated)
        assertFalse(recorder.state.value.isOn)
        assertEquals(false, rig.preferences["enabled"])
        val timeline = rig.timeline()
        assertTrue(timeline, timeline.contains(" tts kept\n"))
        assertTrue(timeline, timeline.contains(" monitor stopped\n"))
        assertTrue(recorder.state.value.storedBytes > 0)
    }

    @Test
    fun `the timeline stays within its segment cap and loses the oldest lines`() = monitorTest(folder.root) { rig ->
        rig.limits = AudioMonitorLimits(segmentBytes = 1_000, maxSegments = 3)
        rig.readDump = { null }
        val recorder = rig.recorder()
        recorder.setEnabled(true)

        repeat(200) { index -> AudioMonitor.event("load", "line") { listOf("i" to index) } }
        pass(2_000)

        val sizes = rig.segmentFiles().map { it.length() }
        assertTrue("$sizes", sizes.size <= 3 && sizes.all { it <= 1_000 })
        assertTrue(rig.timeline().contains(" i=199\n"))
        assertFalse(rig.timeline().contains(" i=0\n"))
        assertEquals(sizes.sum(), recorder.state.value.storedBytes)
    }

    @Test
    fun `speaker evidence has its own queue and cap and costs no other event`() = monitorTest(folder.root) { rig ->
        rig.limits = AudioMonitorLimits(segmentBytes = 2_000, maxSegments = 6, maxSpeakerSegments = 2)
        rig.readDump = { null }
        rig.recorder().setEnabled(true)
        AudioMonitor.event("tts", "before-burst")

        // More than one queue holds, before the writer gets a turn.
        repeat(5_000) { index -> AudioMonitor.event("speaker", "frame") { listOf("i" to index) } }
        AudioMonitor.event("tts", "after-burst")
        pass(2_000)

        val timeline = rig.timeline()
        assertTrue(timeline, timeline.contains(" tts before-burst\n"))
        assertTrue(timeline, timeline.contains(" tts after-burst\n"))
        assertFalse(timeline, timeline.contains(" speaker frame "))
        val sizes = rig.speakerFiles().map { it.length() }
        assertTrue("$sizes", sizes.size in 1..2 && sizes.all { it <= 2_000 })
    }

    @Test
    fun `the state line repeats what has rotated out, and a settings change is logged`() =
        monitorTest(folder.root) { rig ->
            rig.limits = AudioMonitorLimits(segmentBytes = 2_000, maxSegments = 3)
            rig.readDump = { null }
            rig.recorder().setEnabled(true)
            pass(1_000)
            AudioMonitor.event("call", "sources") { listOf("link" to "idle") }
            AudioMonitor.event("call", "car-phase") { listOf("now" to "none") }
            repeat(200) { index -> AudioMonitor.event("load", "line") { listOf("i" to index) } }
            pass(1_000)
            assertFalse(rig.timeline().contains(" call sources "))

            pass(58_000)

            val state = rig.timeline().lines().single { it.contains(" audio state ") }
            for (field in listOf(
                "call.sources.link=idle",
                "call.car-phase.now=none",
                "call.phase=idle",
                "voice_mode.marker=false",
                "output.route=voice",
            )) {
                assertTrue("$field in $state", state.contains(" $field"))
            }

            rig.system.outputRoute = "navigation"
            pass(2_000)
            assertTrue(rig.timeline().contains(" audio output route=navigation\n"))
        }

    @Test
    fun `an unwritable store never throws into the app`() = monitorTest(folder.root) { rig ->
        rig.directory.writeText("a file where the directory belongs")
        val recorder = rig.recorder()

        recorder.setEnabled(true)
        AudioMonitor.event("duck", "begin")
        pass(70_000)
        val export = recorder.export()

        assertTrue("dumps were still attempted", rig.reads.isNotEmpty())
        assertEquals(AudioMonitorRecorder.Export.Empty, export)
        assertEquals(0L, recorder.state.value.storedBytes)
    }
}
