package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import com.bydmate.app.diagnostics.AudioMonitorRecorder.Export
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import kotlin.coroutines.suspendCoroutine

@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorExportTest {

    @get:Rule val folder = TemporaryFolder()

    private fun entries(path: String): Map<String, ByteArray> = ZipFile(path).use { zip ->
        zip.entries().asSequence().associate { it.name to zip.getInputStream(it).readBytes() }
    }

    private fun Map<String, ByteArray>.timeline() =
        filterKeys { it.startsWith("segments/") }.toSortedMap().values.joinToString("") { it.decodeToString() }

    private fun saved(export: Export): Export.Saved {
        assertTrue("$export", export is Export.Saved)
        return export as Export.Saved
    }

    @Test
    fun `the zip holds header, timeline and fresh dumps and never replaces another`() = monitorTest(folder.root) { rig ->
        // A standing clock: both exports ask for the same file name.
        rig.wallClock = { AudioMonitorRig.BASE_WALL_MS }
        val recorder = rig.recorder()
        recorder.setEnabled(true)
        pass(2_000)
        AudioMonitor.event("duck", "just-before-export")

        val first = saved(recorder.export())
        val firstBytes = File(first.path).readBytes()
        val second = saved(recorder.export())

        assertTrue(first.path, File(first.path).name.matches(Regex("""bydmate_audio_monitor_\d{8}_\d{6}\.zip""")))
        assertEquals(File(first.path).length(), first.bytes)
        assertNotEquals(first.path, second.path)
        assertArrayEquals(firstBytes, File(first.path).readBytes())
        assertEquals(
            setOf(File(first.path).name, File(second.path).name),
            rig.downloads.list().orEmpty().toSet(),
        )
        val zip = entries(first.path)
        val header = zip.getValue("header.txt").decodeToString()
        assertTrue(header, header.startsWith("app: test\nexported at: "))
        assertTrue(zip.timeline().contains(" duck just-before-export\n"))
        val dumps = zip.filterKeys { it.startsWith("dumps/") }.values
            .map { GZIPInputStream(it.inputStream()).readBytes().decodeToString() }
        assertTrue("$dumps", dumps.any { it.startsWith("# part=audio reason=export ") })
    }

    @Test
    fun `export works after switching off and takes no new dumps`() = monitorTest(folder.root) { rig ->
        val recorder = rig.recorder()
        recorder.setEnabled(true)
        pass(2_000)
        AudioMonitor.event("duck", "collected")
        val reads = rig.reads.size
        recorder.setEnabled(false)

        val export = saved(recorder.export())

        val timeline = entries(export.path).timeline()
        assertTrue(timeline, timeline.contains(" duck collected\n"))
        assertTrue(timeline, timeline.contains(" monitor stopped\n"))
        assertEquals(reads, rig.reads.size)
    }

    @Test
    fun `an unwritable Downloads is a failure, not a crash`() = monitorTest(folder.root) { rig ->
        rig.downloads = folder.newFile("not-a-directory")
        val recorder = rig.recorder()
        recorder.setEnabled(true)
        pass(2_000)

        val export = recorder.export()

        assertTrue("$export", export is Export.Failed)
    }

    @Test
    fun `a throwing header fails the export and leaves no half file`() = monitorTest(folder.root) { rig ->
        rig.header = { error("no preferences") }
        val recorder = rig.recorder()
        recorder.setEnabled(true)
        pass(2_000)

        val export = recorder.export()

        assertTrue("$export", export is Export.Failed && export.reason.contains("no preferences"))
        assertEquals(emptyList<String>(), rig.downloads.list().orEmpty().toList())
    }

    @Test
    fun `a dump reader that never returns still ends in a saved zip`() = monitorTest(folder.root) { rig ->
        rig.readDump = { suspendCoroutine<String?> { } }
        val recorder = rig.recorder()
        recorder.setEnabled(true)
        AudioMonitor.event("duck", "stuck-daemon")

        val export = saved(recorder.export())

        assertTrue(entries(export.path).timeline().contains(" duck stuck-daemon\n"))
        assertTrue(rig.reads.contains(AudioDumpPart.AUDIO))
    }

    @Test
    fun `leftover temporary files and a truncated dump do not break the export`() = monitorTest(folder.root) { rig ->
        val segment = File(rig.directory, "segments/segment_000001.txt")
        val truncated = File(rig.directory, "dumps/dump_000001_audio.txt.gz")
        segment.parentFile!!.mkdirs()
        truncated.parentFile!!.mkdirs()
        segment.writeText("older line\n")
        truncated.writeBytes(byteArrayOf(0x1f, 0x8b.toByte(), 8))
        File(rig.directory, "dumps/dump_000002_audio.txt.gz.tmp").writeText("half")

        val export = saved(rig.recorder().export())

        val zip = entries(export.path)
        assertEquals(
            setOf("header.txt", "segments/segment_000001.txt", "dumps/dump_000001_audio.txt.gz"),
            zip.keys,
        )
        assertEquals("older line\n", zip.timeline())
    }
}
