package com.bydmate.app.diagnostics

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The line format of the audio monitor, `time elapsed area event key=value ...`, and the one
 * privacy gate everything textual passes before it reaches a file.
 */
internal object AudioMonitorFormat {

    private const val MAX_VALUE_CHARS = 1_000
    private const val MAX_LINE_CHARS = 8_000
    private const val ASCII_LAST = 0x7E
    private const val MIN_NAME_CHARS = 3
    // How far back from a digit run the name that marks it as a counter is looked for.
    private const val COUNTER_NAME_CHARS = 32

    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private val BLANK = Regex("""[\s\p{Cntrl}]+""")
    private val MAC = Regex("""(?i)\b(?:[0-9a-fx]{2}:){5}[0-9a-f]{2}\b""")
    private val PHONE_INTERNATIONAL = Regex("""\+\d(?:[ ()-]{0,2}\d){6,14}""")
    private val PHONE_GROUPED = Regex("""\b0\d(?:[ -]\d{2}){4}\b|\b0\d{1,3}[ -]\d{6,8}\b""")
    private val PHONE_NATIONAL = Regex("""(?<![A-Za-z0-9])0[1-9]\d{8}(?![A-Za-z0-9])""")
    private val DIGIT_RUN = Regex("""(?<![A-Za-z0-9])\d{7,15}(?![A-Za-z0-9])""")
    // Narrower for dumps and log lines, whose columns of 8 digit hex words must stay readable.
    private val LONG_DIGIT_RUN = Regex("""(?<![A-Za-z0-9])\d{11,12}(?![A-Za-z0-9])""")

    // The audio dumps are full of long counters that diagnose a stalled output; a run named as
    // one of these cannot be a phone number.
    private val COUNTER_NAME =
        Regex("""(?i)(?:frames|bytes|written|position|presented|timestamp|\bns|\bus|\bms)[a-z ()]{0,12}[:=]\s*$""")

    /** One monitor line, without the line break. */
    fun line(
        wallMs: Long,
        elapsedMs: Long,
        area: String,
        what: String,
        fields: List<Pair<String, Any?>>,
    ): String {
        val line = StringBuilder(time(wallMs))
        line.append(' ').append(elapsedMs).append(' ').append(value(area)).append(' ').append(value(what))
        for ((key, fieldValue) in fields) {
            line.append(' ').append(key(key)).append('=').append(value(fieldValue))
        }
        return line.take(MAX_LINE_CHARS).toString()
    }

    /** [wallMs] as the local date and time with milliseconds. */
    fun time(wallMs: Long): String = TIME.format(Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()))

    /**
     * Replaces every whole-word occurrence of the [names], ignoring case. Names shorter than
     * [MIN_NAME_CHARS] are left: they would blank out ordinary words of a dump.
     */
    fun hideNames(text: String, names: Collection<String>): String = names
        .map { it.trim() }
        .filter { it.length >= MIN_NAME_CHARS }
        // Longest first, so a name that contains another one goes as a whole.
        .sortedByDescending { it.length }
        .fold(text) { hidden, name ->
            val whole = Regex("""(?<![\p{L}\p{N}])${Regex.escape(name)}(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
            whole.replace(hidden, "<name>")
        }

    /** Replaces hardware addresses and digit runs that can be phone numbers; keeps the rest. */
    fun mask(text: String): String = maskRuns(maskWritten(text), DIGIT_RUN)

    /**
     * [mask] for dump and log text, which the daemon has masked already: hardware addresses,
     * numbers written as phone numbers and bare 11 to 12 digit runs, so that other long digit
     * columns survive.
     */
    fun maskDump(text: String): String =
        maskRuns(PHONE_NATIONAL.replace(maskWritten(text), "<phone>"), LONG_DIGIT_RUN)

    private fun maskWritten(text: String): String {
        var masked = MAC.replace(text, "<mac>")
        masked = PHONE_INTERNATIONAL.replace(masked, "<phone>")
        return PHONE_GROUPED.replace(masked, "<phone>")
    }

    private fun maskRuns(text: String, runs: Regex): String = runs.replace(text) { match ->
        val before = text.substring(maxOf(0, match.range.first - COUNTER_NAME_CHARS), match.range.first)
        if (COUNTER_NAME.containsMatchIn(before)) match.value else "<phone>"
    }

    private fun key(key: String): String =
        key.filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }.ifEmpty { "k" }

    private fun value(raw: Any?): String = when (raw) {
        null -> "-"
        is Number, is Boolean -> raw.toString()
        is Enum<*> -> raw.name.lowercase()
        is ShortArray -> raw.joinToString(",")
        is IntArray -> raw.joinToString(",")
        is LongArray -> raw.joinToString(",")
        is FloatArray -> raw.joinToString(",")
        is DoubleArray -> raw.joinToString(",")
        is Iterable<*> -> raw.joinToString(",") { value(it) }.ifEmpty { "-" }
        else -> text(raw.toString())
    }

    // Every string the audio code legitimately writes is ASCII: any other script means something
    // somebody said or a name.
    private fun text(raw: String): String {
        if (raw.any { it.code > ASCII_LAST }) return "<text>"
        return BLANK.replace(mask(raw), "_").take(MAX_VALUE_CHARS).ifEmpty { "-" }
    }
}
