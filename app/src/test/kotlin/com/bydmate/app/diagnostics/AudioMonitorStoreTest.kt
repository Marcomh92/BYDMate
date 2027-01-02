package com.bydmate.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.util.Random
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** The dump pools (compressed bytes, oldest first out) and zipping while recording goes on. */
class AudioMonitorStoreTest {

    @get:Rule val folder = TemporaryFolder()

    // The default pool, ROUTINE, has 2 of the 24 shares: 10,000 bytes.
    private val limits = AudioMonitorLimits(dumpBytes = 120_000)
    private val routineCap = 10_000L
    private val random = Random(7)

    // Printable noise: gzip hardly shrinks it.
    private fun noise(chars: Int) = String(CharArray(chars) { (33 + random.nextInt(90)).toChar() })

    private fun dumpFiles() = File(folder.root, "dumps").listFiles().orEmpty().sortedBy { it.name }

    @Test
    fun `the cap counts compressed bytes`() {
        val store = AudioMonitorStore(folder.root, limits)

        repeat(10) { store.writeDump("audio", "a".repeat(100_000)) }

        assertEquals(10, dumpFiles().size)
        assertEquals(dumpFiles().sumOf { it.length() }, store.storedBytes())
    }

    @Test
    fun `over the cap the oldest dumps go, also those of an earlier run`() {
        val earlier = AudioMonitorStore(folder.root, limits)
        val oldest = earlier.writeDump("audio", noise(4_000))!!
        earlier.writeDump("audio", noise(4_000))
        val leftover = File(folder.root, "dumps/dump_000009_routine_audio.txt.gz.tmp").apply { writeText("half") }

        val store = AudioMonitorStore(folder.root, limits)
        val newest = (1..3).map { store.writeDump("audio", noise(4_000))!! }.last()

        val names = dumpFiles().map { it.name }
        assertTrue("$names", store.storedBytes() <= routineCap)
        assertTrue("$names", newest in names)
        assertFalse("$names", oldest in names)
        assertFalse(leftover.exists())
    }

    @Test
    fun `a dump larger than its pool is refused and costs no older one`() {
        val store = AudioMonitorStore(folder.root, limits)
        val kept = store.writeDump("audio", noise(2_000))!!

        assertNull(store.writeDump("audio", noise(20_000)))

        assertEquals(listOf(kept), dumpFiles().map { it.name })
    }

    @Test
    fun `a full routine pool never removes a dump of a call or a fault`() {
        val store = AudioMonitorStore(folder.root, limits)
        val call = store.writeDump("audio", noise(4_000), AudioDumpPool.CALL)!!
        val fault = store.writeDump("audio", noise(4_000), AudioDumpPool.FAULT)!!

        repeat(20) { store.writeDump("audio", noise(4_000)) }

        val names = dumpFiles().map { it.name }
        assertTrue("$names", call in names && fault in names)
        assertTrue("the routine pool did rotate: $names", names.size < 22)
    }

    @Test
    fun `segments rotating away during a zip still leave a readable one`() {
        val store = AudioMonitorStore(folder.root, AudioMonitorLimits(segmentBytes = 100, maxSegments = 3))
        fun line(tag: String) = tag + "x".repeat(80)
        listOf("old1", "old2", "old3").forEach { store.append(line(it)) }
        val bytes = ByteArrayOutputStream()
        var rotated = false
        // The first byte of the zip is written after the first file was read.
        val whileZipping = object : FilterOutputStream(bytes) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (!rotated) {
                    rotated = true
                    listOf("new1", "new2", "new3").forEach { store.append(line(it)) }
                }
                out.write(b, off, len)
            }
        }

        ZipOutputStream(whileZipping).use { store.zipInto(it) }

        val entries = ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name to zip.readBytes().decodeToString() }.toList()
        }
        assertEquals(listOf("segments/segment_000001.txt" to line("old1") + "\n"), entries)
    }
}
