package com.bydmate.app.diagnostics

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TAG = "AudioMonitor"

/**
 * Size caps of the audio monitor's storage; tests shrink them. The text files hold at most
 * [segmentBytes] times both segment counts together.
 */
internal data class AudioMonitorLimits(
    val segmentBytes: Int = 2 * 1024 * 1024,
    val maxSegments: Int = 6,
    val dumpBytes: Long = 24L * 1024 * 1024,
    val maxSpeakerSegments: Int = 2,
)

/**
 * A part of the dump cap with its own rotation, so that one kind of dump never pushes out
 * another; [share] is in 24ths of [AudioMonitorLimits.dumpBytes]. The order is by importance.
 */
internal enum class AudioDumpPool(val share: Int) {
    /** Around calls and reverse gear. */
    CALL(7),

    /** Around a failure of the assistant's sound. */
    FAULT(6),

    /** While the assistant speaks. */
    SPEECH(4),

    /** Everything else that asks for a series. */
    ROUTINE(2),

    /** The audio log lines read all the time. */
    LOG(5),
}

/**
 * The files of the audio monitor under [directory]: a rolling text timeline in `segments/`, the
 * per-frame speaker evidence in `speaker/` and the gzipped system dumps in `dumps/`, each oldest
 * first out once its cap is reached. Every line goes to the file system at once, so it survives a
 * process kill; [sync] puts it on the disk.
 *
 * Thread-safe. A failing write (full disk, missing storage) is logged and the line or dump is
 * lost; nothing is thrown, except by [zipInto].
 */
@Suppress("TooManyFunctions") // one lock over the three file sets and their readers
internal class AudioMonitorStore(directory: File, private val limits: AudioMonitorLimits) {

    private val segments = AudioMonitorFiles(File(directory, "segments"), "segment", "txt")
    private val speakerSegments = AudioMonitorFiles(File(directory, "speaker"), "speaker", "txt")
    private val dumps = AudioMonitorFiles(File(directory, "dumps"), "dump", "txt.gz")
    private val timeline = AudioMonitorTimeline(segments, limits.segmentBytes, limits.maxSegments)
    private val speakerTimeline =
        AudioMonitorTimeline(speakerSegments, limits.segmentBytes, limits.maxSpeakerSegments)

    /** Appends [line] to the timeline, or to the speaker evidence with its own cap. */
    @Synchronized
    fun append(line: String, isSpeakerEvidence: Boolean = false) {
        if (isSpeakerEvidence) speakerTimeline.append(line) else timeline.append(line)
    }

    /**
     * Saves [text] gzipped as a dump file named after [pool] and [label]; the pool's cap counts
     * the compressed bytes. The file appears complete or not at all. Returns its name, or null
     * when it could not be written or is larger than the cap by itself.
     */
    @Synchronized
    fun writeDump(label: String, text: String, pool: AudioDumpPool = AudioDumpPool.ROUTINE): String? = runCatching {
        val bytes = gzip(text)
        val cap = limits.dumpBytes * pool.share / AudioDumpPool.values().sumOf { it.share }
        check(bytes.size <= cap) { "dump over the cap" }
        val tag = pool.name.lowercase()
        while (dumps.bytesOf(tag) > 0 && dumps.bytesOf(tag) + bytes.size > cap) dumps.removeOldest(tag)
        val target = dumps.nextFile("${tag}_$label")
        val temporary = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temporary).use {
            it.write(bytes)
            it.fd.sync()
        }
        check(temporary.renameTo(target)) { "rename failed" }
        dumps.add(target, bytes.size.toLong())
        target.name
    }.onFailure {
        Log.w(TAG, "monitor dump not saved: ${it.javaClass.simpleName}")
        dumps.reload()
    }.getOrNull()

    /** Puts the appended lines on the disk, so they also survive a head unit restart. */
    @Synchronized
    fun sync() {
        timeline.sync()
        speakerTimeline.sync()
    }

    @Synchronized
    fun close() {
        timeline.close()
        speakerTimeline.close()
    }

    /** Bytes currently held on disk. */
    @Synchronized
    fun storedBytes(): Long = runCatching {
        segments.totalBytes + speakerSegments.totalBytes + dumps.totalBytes
    }.getOrDefault(0L)

    /**
     * Adds every segment and dump to [zip], the dumps still gzipped, as far as they were written
     * when called. Recording goes on meanwhile: a file that rotation removes before it is read is
     * left out. Throws when the zip cannot be written.
     */
    fun zipInto(zip: ZipOutputStream) {
        for ((entry, file, size) in snapshot()) {
            // Read whole first, so a failing read cannot leave half an entry in the zip.
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            zip.putNextEntry(ZipEntry(entry))
            zip.write(bytes, 0, minOf(bytes.size.toLong(), size).toInt())
            zip.closeEntry()
        }
    }

    /** Every file as zip entry name, file and length, as of now. */
    @Synchronized
    private fun snapshot(): List<Triple<String, File, Long>> =
        listOf("segments" to segments, "speaker" to speakerSegments, "dumps" to dumps).flatMap { (folder, files) ->
            files.sized().map { (file, size) -> Triple("$folder/${file.name}", file, size) }
        }

    private fun gzip(text: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return bytes.toByteArray()
    }
}

/**
 * Appends lines to the newest of [files], starting a new one of at most [segmentBytes] when it is
 * full and keeping [maxSegments]. Not thread-safe: [AudioMonitorStore] guards it.
 */
private class AudioMonitorTimeline(
    private val files: AudioMonitorFiles,
    private val segmentBytes: Int,
    private val maxSegments: Int,
) {
    private var stream: FileOutputStream? = null

    fun append(line: String) {
        runCatching {
            var bytes = (line + "\n").toByteArray(Charsets.UTF_8)
            if (bytes.size > segmentBytes) {
                bytes = bytes.copyOf(segmentBytes)
                bytes[bytes.lastIndex] = '\n'.code.toByte()
            }
            streamFor(bytes.size).write(bytes)
            files.grow(bytes.size)
        }.onFailure {
            Log.w(TAG, "monitor line not saved: ${it.javaClass.simpleName}")
            close()
            // A partial write leaves the counted size wrong: read the directory again.
            files.reload()
        }
    }

    fun sync() {
        runCatching { stream?.fd?.sync() }
            .onFailure { Log.w(TAG, "monitor sync failed: ${it.javaClass.simpleName}") }
    }

    fun close() {
        runCatching { stream?.close() }
        stream = null
    }

    private fun streamFor(incoming: Int): FileOutputStream {
        val newest = files.newest()
        val fits = newest != null && files.newestBytes() + incoming <= segmentBytes
        val open = stream
        if (fits && open != null) return open
        close()
        // A segment torn by a kill or a full disk is left as it is: appending would glue two lines.
        if (fits && newest != null && endsWithLineBreak(newest)) {
            return FileOutputStream(newest, true).also { stream = it }
        }
        while (files.count >= maxSegments) files.removeOldest()
        val file = files.nextFile(label = null)
        return FileOutputStream(file, true).also {
            stream = it
            files.add(file, 0L)
        }
    }

    private fun endsWithLineBreak(file: File): Boolean = RandomAccessFile(file, "r").use {
        if (it.length() == 0L) return@use true
        it.seek(it.length() - 1)
        it.read() == '\n'.code
    }
}

/**
 * The numbered files `<prefix>_<number>[_<label>].<extension>` of one directory, oldest first,
 * with their sizes kept in memory. Read from disk on first use; leftover temporary files are
 * removed then. Not thread-safe: [AudioMonitorStore] guards it.
 */
@Suppress("TooManyFunctions") // one list of files and everything asked of it
internal class AudioMonitorFiles(
    private val directory: File,
    private val prefix: String,
    private val extension: String,
) {

    private class Entry(val number: Long, val file: File, var bytes: Long)

    private val name = Regex("""${prefix}_(\d{1,18})(?:_[a-z_]+)?\.${Regex.escape(extension)}""")
    private var loaded: ArrayDeque<Entry>? = null

    val count: Int
        get() = entries().size

    val totalBytes: Long
        get() = entries().sumOf { it.bytes }

    /** Every file with the bytes written to it so far. */
    fun sized(): List<Pair<File, Long>> = entries().map { it.file to it.bytes }

    /** The bytes of the files whose label starts with [tag]. */
    fun bytesOf(tag: String): Long = entries().filter { tagOf(it) == tag }.sumOf { it.bytes }

    fun newest(): File? = entries().lastOrNull()?.file

    fun newestBytes(): Long = entries().lastOrNull()?.bytes ?: 0L

    /** The file that follows the newest one; creates the directory, not the file. */
    fun nextFile(label: String?): File {
        directory.mkdirs()
        val number = (entries().lastOrNull()?.number ?: 0L) + 1
        val suffix = if (label == null) "" else "_$label"
        return File(directory, "${prefix}_${number.toString().padStart(NUMBER_WIDTH, '0')}$suffix.$extension")
    }

    fun add(file: File, bytes: Long) {
        val number = name.matchEntire(file.name)?.groupValues?.get(1)?.toLong() ?: return
        val entries = entries()
        // A reload between creating the file and adding it may have listed it already.
        if (entries.lastOrNull()?.number == number) return
        entries.addLast(Entry(number, file, bytes))
    }

    fun grow(bytes: Int) {
        entries().lastOrNull()?.let { it.bytes += bytes }
    }

    /** Deletes the oldest file, or the oldest whose label starts with [tag]. */
    fun removeOldest(tag: String? = null) {
        val entries = entries()
        val index = entries.indexOfFirst { tag == null || tagOf(it) == tag }
        if (index >= 0) entries.removeAt(index).file.delete()
    }

    /** Forgets what is in memory, so the next use reads the directory again. */
    fun reload() {
        loaded = null
    }

    private fun tagOf(entry: Entry): String? = entry.file.name.split('_').getOrNull(2)

    private fun entries(): ArrayDeque<Entry> = loaded ?: read().also { loaded = it }

    private fun read(): ArrayDeque<Entry> {
        val found = directory.listFiles().orEmpty().mapNotNull { file ->
            if (file.name.endsWith(".tmp")) {
                file.delete()
                return@mapNotNull null
            }
            val number = name.matchEntire(file.name)?.groupValues?.get(1)?.toLong() ?: return@mapNotNull null
            Entry(number, file, file.length())
        }
        return ArrayDeque(found.sortedBy { it.number })
    }

    private companion object {
        const val NUMBER_WIDTH = 6
    }
}
