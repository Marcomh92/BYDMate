package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/** Call direction recorded on a PBAP call-history vCard (Section 4.7.1). */
enum class PbapCallType { MISSED, INCOMING, OUTGOING, REJECTED, UNKNOWN }

/**
 * One call-history entry parsed from a PBAP call listing (`telecom/ich.vcf`, `och.vcf`, `mch.vcf`).
 * [calledAtMs] is the epoch-ms time from `X-IRMC-CALL-DATETIME`: local time unless the value ends
 * in `Z` or carries an explicit offset. Entries without a valid timestamp, or with neither a
 * number nor a caller name, are skipped by [PbapVCardParser.parseCallHistory].
 */
data class PbapCallEntry(
    val number: String?,
    val name: String?,
    val calledAtMs: Long,
    val type: PbapCallType,
)

/**
 * Parser for the vCard 2.1/3.0 stream returned by a PBAP PullPhoneBook request.
 *
 * Handles CRLF/CR line endings, folded continuation lines, quoted-printable soft breaks with
 * decoded charset, base64 (ignored for photos), escaped values, multiple TEL/EMAIL/ADR/NOTE
 * properties and the owner-card-first convention of `telecom/pb.vcf` when [parse] is called with
 * `skipFirstOwner = true`. Output [Contact]s use placeholder id 0; the composite provider assigns
 * stable synthetic ids. Contact data stays on-device and is never logged.
 *
 * Call-history listings (`telecom/ich.vcf`, `och.vcf`, `mch.vcf`) carry one call per card with
 * `X-IRMC-CALL-DATETIME` (date, time and a `TYPE` parameter such as `MISSED`) and no owner card:
 * [parseCallHistory] keeps every card and reads that property. Contact parsing is unchanged.
 */
@Suppress("TooManyFunctions") // one cohesive vCard decoder: line unfolding, params, QP, fields
object PbapVCardParser {

    private val MOBILE_TYPES = setOf("CELL", "MOBILE")
    private val WORK_TYPES = setOf("WORK")
    private val HOME_TYPES = setOf("HOME")
    private val FAX_TYPES = setOf("FAX")
    private val PAGER_TYPES = setOf("PAGER")

    /** Parses concatenated vCard text into contacts. [skipFirstOwner] drops the PBAP owner card. */
    fun parse(raw: String, skipFirstOwner: Boolean = false): List<Contact> {
        val text = raw.removePrefix("\uFEFF")
        val contacts = ArrayList<Contact>()
        var cardLines: MutableList<String>? = null
        var cardIndex = 0
        for (line in unfoldLines(text)) {
            when (line.trim().uppercase(Locale.ROOT)) {
                "BEGIN:VCARD" -> cardLines = ArrayList()
                "END:VCARD" -> {
                    cardIndex = appendCard(cardLines, skipFirstOwner, cardIndex, contacts)
                    cardLines = null
                }
                else -> cardLines?.add(line)
            }
        }
        return contacts
    }

    private fun appendCard(
        lines: MutableList<String>?,
        skipFirstOwner: Boolean,
        cardIndex: Int,
        contacts: MutableList<Contact>,
    ): Int {
        if (lines == null) return cardIndex
        if (!skipFirstOwner || cardIndex > 0) {
            parseCard(lines)?.let { contacts += it }
        }
        return cardIndex + 1
    }

    /** Parses raw UTF-8 phonebook bytes from the OBEX stream. */
    fun parseBytes(bytes: ByteArray, skipFirstOwner: Boolean = false): List<Contact> {
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        return parse(text, skipFirstOwner)
    }

    /**
     * Parses a PBAP call listing into [PbapCallEntry] items. Unlike [parse] it never drops the
     * first card: call listings have no owner card, so dropping it would lose the newest call.
     */
    fun parseCallHistory(raw: String): List<PbapCallEntry> {
        val text = raw.removePrefix("\uFEFF")
        val entries = ArrayList<PbapCallEntry>()
        var cardLines: MutableList<String>? = null
        for (line in unfoldLines(text)) {
            when (line.trim().uppercase(Locale.ROOT)) {
                "BEGIN:VCARD" -> cardLines = ArrayList()
                "END:VCARD" -> {
                    finishCallCard(cardLines, entries)
                    cardLines = null
                }
                else -> cardLines?.add(line)
            }
        }
        return entries
    }

    /** Adds the card collected in [cardLines] to [entries] when it yields a call entry. */
    private fun finishCallCard(cardLines: List<String>?, entries: MutableList<PbapCallEntry>) {
        val lines = cardLines ?: return
        val entry = parseCallCard(lines) ?: return
        entries += entry
    }

    /** Parses raw UTF-8 PBAP call-listing bytes; see [parseCallHistory]. */
    fun parseCallHistoryBytes(bytes: ByteArray): List<PbapCallEntry> =
        parseCallHistory(String(bytes, Charsets.UTF_8))

    private fun parseCallCard(lines: List<String>): PbapCallEntry? {
        val fields = CardFields()
        for (line in lines) {
            val parsed = parseLine(line) ?: continue
            applyProperty(fields, parsed)
        }
        return fields.toCallEntry()
    }

    private fun unfoldLines(raw: String): List<String> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val out = ArrayList<String>()
        var qpContinuing = false
        for (physical in normalized.split('\n')) {
            when {
                qpContinuing -> {
                    val base = out.removeAt(out.lastIndex).dropLast(1)
                    qpContinuing = physical.endsWith("=")
                    out += base + physical
                }
                out.isNotEmpty() && (physical.startsWith(" ") || physical.startsWith("\t")) -> {
                    val last = out.removeAt(out.lastIndex)
                    val joined = last + physical.substring(1)
                    out += joined
                    qpContinuing = isQuotedPrintedContinuation(joined)
                }
                else -> {
                    out += physical
                    qpContinuing = isQuotedPrintedContinuation(physical)
                }
            }
        }
        return out
    }

    private fun isQuotedPrintableLine(line: String): Boolean {
        val header = splitHeaderValue(line)?.first ?: line
        return header.uppercase(Locale.ROOT).contains("QUOTED-PRINTABLE")
    }

    private fun isQuotedPrintedContinuation(line: String): Boolean =
        isQuotedPrintableLine(line) && line.endsWith("=")

    private data class ParsedLine(
        val property: String,
        val rawValue: String,
        val decoded: String,
        val params: Map<String, List<String>>,
    )

    private class CardFields {
        var fullName = ""
        var structuredName = ""
        var orgName = ""
        val phones = ArrayList<ContactPhone>()
        val addresses = ArrayList<String>()
        val emails = ArrayList<String>()
        var note: String? = null
        var photoUri: String? = null
        var callDateTime: String? = null
        var callType: String? = null

        fun toContact(): Contact? {
            val name = fullName.ifBlank { structuredName }.ifBlank { orgName }.trim()
            if (name.isEmpty()) return null
            return Contact(
                id = 0L,
                name = name,
                phones = phones.distinctBy { it.normalized.ifEmpty { it.number } },
                address = addresses.firstOrNull(),
                addresses = addresses,
                emails = emails,
                note = note,
                photoUri = photoUri,
            )
        }

        fun toCallEntry(): PbapCallEntry? {
            val calledAtMs = PbapVCardParser.parseCallDateTime(callDateTime) ?: return null
            val number = phones.firstOrNull()?.number?.trim()?.takeIf { it.isNotEmpty() }
            val name = fullName.ifBlank { structuredName }.ifBlank { orgName }.trim().takeIf { it.isNotEmpty() }
            if (number == null && name == null) return null
            return PbapCallEntry(number = number, name = name, calledAtMs = calledAtMs, type = PbapVCardParser.callTypeOf(callType))
        }
    }

    private fun parseCard(lines: List<String>): Contact? {
        val fields = CardFields()
        for (line in lines) {
            val parsed = parseLine(line) ?: continue
            applyProperty(fields, parsed)
        }
        return fields.toContact()
    }

    private fun parseLine(line: String): ParsedLine? {
        val (head, value) = splitHeaderValue(line) ?: return null
        val parts = splitOutsideQuotes(head, ';')
        val property = parts.firstOrNull()?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (property.isEmpty()) return null
        val params = parseParams(parts.drop(1))
        val decoded = if (property == "PHOTO" && paramValue(params, "ENCODING").equals("BASE64", ignoreCase = true)) {
            ""
        } else {
            decodeRaw(value, params).trim()
        }
        return ParsedLine(property, value, decoded, params)
    }

    private fun applyProperty(fields: CardFields, line: ParsedLine) {
        when (line.property) {
            "FN" -> fields.fullName = fields.fullName.ifEmpty { unescape(line.decoded).trim() }
            "N" -> fields.structuredName = fields.structuredName.ifEmpty {
                displayNameFromN(line.decoded)
            }
            "ORG" -> fields.orgName = fields.orgName.ifEmpty {
                splitEscaped(line.decoded, ';').firstOrNull()?.let(::unescape)?.trim().orEmpty()
            }
            "TEL" -> addPhone(fields.phones, unescape(line.decoded), line.params)
            "EMAIL" -> addDistinct(fields.emails, cleanUriPrefix(unescape(line.decoded), "mailto:"))
            "ADR" -> addAddress(fields.addresses, line.decoded)
            "NOTE" -> fields.note = fields.note ?: unescape(line.decoded).trim().takeIf { it.isNotBlank() }
            "PHOTO" -> fields.photoUri = fields.photoUri ?: photoUriOf(line.rawValue, line.decoded, line.params)
            "X-IRMC-CALL-DATETIME" -> {
                fields.callDateTime = fields.callDateTime ?: line.decoded.trim().takeIf { it.isNotEmpty() }
                fields.callType = fields.callType ?: paramValue(line.params, "TYPE").takeIf { it.isNotEmpty() }
            }
        }
    }

    private val CALL_DATE_TIME_LOCAL: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.ROOT)
    private val CALL_DATE_TIME_ZONED: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssXX", Locale.ROOT)
    private val CALL_DATE_TIME_ZONED_COLON: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssXXX", Locale.ROOT)

    /**
     * Reads `yyyyMMdd'T'HHmmss` as local time (device zone) unless the value ends in `Z` or carries
     * an explicit offset (`+0200`, `+02:00`), which [X-IRMC-CALL-DATETIME] uses for UTC times.
     */
    private fun parseCallDateTime(raw: String?): Long? {
        val text = raw?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        val hasZone = text.last() == 'Z' || text.indexOf('+') > 0 || text.indexOf('-') > 0
        if (hasZone) {
            return runCatching { OffsetDateTime.parse(text, CALL_DATE_TIME_ZONED).toInstant().toEpochMilli() }
                .recoverCatching { OffsetDateTime.parse(text, CALL_DATE_TIME_ZONED_COLON).toInstant().toEpochMilli() }
                .getOrNull()
        }
        return runCatching {
            LocalDateTime.parse(text, CALL_DATE_TIME_LOCAL)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrNull()
    }

    private fun callTypeOf(raw: String?): PbapCallType = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        "MISSED" -> PbapCallType.MISSED
        "RECEIVED", "INCOMING" -> PbapCallType.INCOMING
        "DIALED", "OUTGOING", "SENT" -> PbapCallType.OUTGOING
        "REJECTED", "DECLINED" -> PbapCallType.REJECTED
        else -> PbapCallType.UNKNOWN
    }

    private fun displayNameFromN(decoded: String): String {
        val pieces = splitEscaped(decoded, ';').map { unescape(it).trim() }
        val given = pieces.getOrNull(1).orEmpty()
        val family = pieces.getOrNull(0).orEmpty()
        return listOf(given, family).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun addPhone(phones: MutableList<ContactPhone>, rawValue: String, params: Map<String, List<String>>) {
        val number = cleanUriPrefix(rawValue, "tel:").trim()
        if (number.isEmpty()) return
        phones += ContactPhone(
            number = number,
            normalized = ContactNormalizer.normalizeNumber(number),
            type = phoneTypeOf(params),
            typeLabel = null,
        )
    }

    private fun phoneTypeOf(params: Map<String, List<String>>): Int {
        val tokens = paramTokens(params)
        return when {
            tokens.any { it in MOBILE_TYPES } -> Phone.TYPE_MOBILE
            tokens.any { it in WORK_TYPES } -> Phone.TYPE_WORK
            tokens.any { it in HOME_TYPES } -> Phone.TYPE_HOME
            tokens.any { it in FAX_TYPES } -> Phone.TYPE_FAX_WORK
            tokens.any { it in PAGER_TYPES } -> Phone.TYPE_PAGER
            else -> Phone.TYPE_OTHER
        }
    }

    private fun paramTokens(params: Map<String, List<String>>): Set<String> = buildSet {
        for ((key, values) in params) {
            if (key == "TYPE" || key.startsWith("ITEM")) {
                for (value in values) {
                    for (piece in value.split(',')) {
                        val token = piece.trim().trim('"').uppercase(Locale.ROOT)
                        if (token.isNotEmpty()) add(token)
                    }
                }
            }
        }
    }

    private fun addAddress(addresses: MutableList<String>, decoded: String) {
        val parts = splitEscaped(decoded, ';').map { unescape(it).trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        val formatted = parts.joinToString(", ")
        if (formatted.isNotEmpty()) addDistinct(addresses, formatted)
    }

    private fun addDistinct(list: MutableList<String>, value: String) {
        val trimmed = value.trim()
        if (trimmed.isNotEmpty() && trimmed !in list) list += trimmed
    }

    private fun cleanUriPrefix(value: String, prefix: String): String =
        if (value.lowercase(Locale.ROOT).startsWith(prefix)) value.substring(prefix.length).trim() else value.trim()

    private fun photoUriOf(
        rawValue: String,
        decoded: String,
        params: Map<String, List<String>>,
    ): String? {
        val raw = rawValue.trim()
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        // Binary/base64 photos have no local URI; ignored rather than decoded or stored in logs.
        if (rawValue.isEmpty() || paramValue(params, "ENCODING").equals("BASE64", ignoreCase = true)) return null
        val value = decoded.trim()
        return value.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
    }

    private fun parseParams(tokens: List<String>): Map<String, List<String>> {
        val result = LinkedHashMap<String, MutableList<String>>()
        for (token in tokens) {
            val eq = token.indexOf('=')
            if (eq > 0) {
                val key = token.substring(0, eq).trim().uppercase(Locale.ROOT)
                val value = token.substring(eq + 1).trim()
                val values = splitOutsideQuotes(value, ',').map { it.trim().trim('"') }
                result.getOrPut(key) { ArrayList() }.addAll(values)
            } else {
                val bare = token.trim().trim('"').uppercase(Locale.ROOT)
                if (bare.isEmpty()) continue
                when (bare) {
                    "QUOTED-PRINTABLE" -> result.getOrPut("ENCODING") { ArrayList() } += "QUOTED-PRINTABLE"
                    "BASE64" -> result.getOrPut("ENCODING") { ArrayList() } += "BASE64"
                    else -> result.getOrPut("TYPE") { ArrayList() } += bare
                }
            }
        }
        return result
    }

    private fun decodeRaw(rawValue: String, params: Map<String, List<String>>): String {
        val encoding = paramValue(params, "ENCODING").uppercase(Locale.ROOT)
        val charset = paramValue(params, "CHARSET").ifBlank { "UTF-8" }
        return when {
            encoding == "QUOTED-PRINTABLE" -> decodeQuotedPrintable(rawValue, charset)
            encoding == "BASE64" -> runCatching {
                String(Base64.getMimeDecoder().decode(rawValue.replace(" ", "")), charsetOf(charset))
            }.getOrDefault(rawValue)
            else -> rawValue
        }
    }

    private fun paramValue(params: Map<String, List<String>>, key: String): String =
        params[key]?.firstOrNull()?.trim().orEmpty()

    private fun charsetOf(name: String): Charset =
        runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)

    private fun decodeQuotedPrintable(value: String, charsetName: String): String {
        val charset = charsetOf(charsetName)
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            val hi = if (ch == '=' && i + 2 < value.length) Character.digit(value[i + 1], 16) else -1
            val lo = if (ch == '=' && i + 2 < value.length) Character.digit(value[i + 2], 16) else -1
            when {
                hi >= 0 && lo >= 0 -> {
                    out.write((hi shl 4) or lo)
                    i += 3
                }
                ch == '=' && i + 2 >= value.length -> i++
                ch.code < 0x80 -> {
                    out.write(ch.code)
                    i++
                }
                else -> {
                    out.write(ch.toString().toByteArray(charset))
                    i++
                }
            }
        }
        return String(out.toByteArray(), charset)
    }

    private fun unescape(value: String): String {
        if (value.indexOf('\\') < 0) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (val next = value[i + 1]) {
                    'n', 'N' -> out.append('\n')
                    ',', ';', '\\', ':' -> out.append(next)
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun splitHeaderValue(line: String): Pair<String, String>? {
        var inQuotes = false
        for (i in line.indices) {
            val ch = line[i]
            if (ch == '"') inQuotes = !inQuotes
            else if (ch == ':' && !inQuotes) return line.substring(0, i) to line.substring(i + 1)
        }
        return null
    }

    private fun splitOutsideQuotes(value: String, delimiter: Char): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        for (ch in value) {
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                    current.append(ch)
                }
                ch == delimiter && !inQuotes -> {
                    result += current.toString()
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        result += current.toString()
        return result
    }

    private fun splitEscaped(value: String, delimiter: Char): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                current.append(ch).append(value[i + 1])
                i += 2
            } else if (ch == delimiter) {
                result += current.toString()
                current.clear()
                i++
            } else {
                current.append(ch)
                i++
            }
        }
        result += current.toString()
        return result
    }
}
