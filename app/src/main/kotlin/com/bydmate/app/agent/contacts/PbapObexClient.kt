package com.bydmate.app.agent.contacts

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/** One parsed OBEX header (ID as received, payload with any length prefix removed). */
data class ObexHeader(val id: Int, val value: ByteArray)

/**
 * Minimal PBAP PullPhoneBook client over a raw RFCOMM OBEX byte stream.
 *
 * The client speaks OBEX 1.0 directly over an already-connected stream pair: CONNECT with the
 * PBAP Target UUID, GET [path] (default [PBAP_PATH], `telecom/pb.vcf`; call-history listings use
 * the `PBAP_CALL_*_PATH` constants), continuation GETs for every `0x90 Continue`, and DISCONNECT
 * on success. Packet reads are framed strictly by the 2-byte OBEX length because RFCOMM
 * `InputStream.read` may return partial data. Malformed/oversized frames fail closed and never
 * expose payload bytes in logs.
 */
@Suppress("TooManyFunctions") // packet builders/readers kept together as one wire codec
class PbapObexClient(
    private val maxPacketSize: Int = DEFAULT_MAX_PACKET_SIZE,
) {

    /**
     * True once the phone answered Unauthorized or Forbidden, which means it does not (or no
     * longer) share its contacts; a broken or timed-out exchange leaves it false.
     */
    var accessRefused: Boolean = false
        private set

    /** Builds the CONNECT request carrying the PBAP Target header. */
    fun connectPacket(maxPacket: Int = maxPacketSize): ByteArray {
        val bounded = maxPacket.coerceIn(MIN_PACKET_SIZE, MAX_PACKET_SIZE)
        val target = byteHeader(TARGET_HEADER, PBAP_TARGET_BYTES)
        val body = ByteArrayOutputStream()
        body.write(VERSION_1_0)
        body.write(0x00)
        writeUInt16(body, bounded)
        body.write(target)
        return frame(OPCODE_CONNECT, body.toByteArray())
    }

    /** Builds a final GET request for [path] with the session [connectionId], if any. */
    fun getPacket(
        connectionId: Int?,
        path: String = PBAP_PATH,
        type: String = PBAP_TYPE,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(connectionIdHeader(connectionId))
        body.write(unicodeHeader(NAME_HEADER, path))
        body.write(byteHeader(TYPE_HEADER, type.toByteArray(StandardCharsets.US_ASCII) + 0))
        return frame(OPCODE_GET_FINAL, body.toByteArray())
    }

    /** Builds a continuation GET for the next chunk of the current object. */
    fun continuationGetPacket(connectionId: Int?): ByteArray =
        frame(OPCODE_GET_FINAL, connectionIdHeader(connectionId))

    /** Builds a directed DISCONNECT request. */
    fun disconnectPacket(connectionId: Int?): ByteArray =
        frame(OPCODE_DISCONNECT, connectionIdHeader(connectionId))

    /** Builds a directed ABORT request used when a server rejects the transfer. */
    fun abortPacket(connectionId: Int?): ByteArray =
        frame(OPCODE_ABORT, connectionIdHeader(connectionId))

    /**
     * Performs CONNECT → GET [path] → continuation loop → DISCONNECT on [input]/[output] and
     * returns the concatenated listing bytes, or null when the server rejects/breaks the exchange.
     * [path] defaults to the phonebook (`telecom/pb.vcf`); pass one of [PBAP_CALL_INCOMING_PATH],
     * [PBAP_CALL_OUTGOING_PATH] or [PBAP_CALL_MISSED_PATH] for a call listing.
     */
    fun fetchPhonebook(
        input: InputStream,
        output: OutputStream,
        path: String = PBAP_PATH,
    ): ByteArray? = try {
        val connection = connect(input, output) ?: return null
        val connectionId = connection.connectionId
        output.write(getPacket(connectionId, path = path))
        output.flush()
        val bytes = readAll(input, output, connectionId) ?: return null
        runCatching { output.write(disconnectPacket(connectionId)); output.flush() }
        bytes
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun connect(input: InputStream, output: OutputStream): ConnectResult? {
        output.write(connectPacket())
        output.flush()
        val response = readPacket(input) ?: return null
        noteRefusal(response.code)
        if (response.code != RESPONSE_SUCCESS || response.body.size < 4) return null
        val headers = parseHeaders(response.body, CONNECT_FIXED_HEADER_LENGTH)
        val header = headers.firstOrNull { it.id == CONNECTION_ID_HEADER }?.value
        if (header == null) return ConnectResult(null)
        return ConnectResult(readInt32(header))
    }

    private fun readAll(input: InputStream, output: OutputStream, connectionId: Int?): ByteArray? {
        val collected = ByteArrayOutputStream()
        var rounds = 0
        while (rounds++ < MAX_GET_ROUNDS) {
            val response = readPacket(input) ?: return null
            val headers = parseHeaders(response.body, 0)
            appendPayloads(headers, collected)
            if (collected.size() > MAX_PHONEBOOK_BYTES) return null
            if (response.code == RESPONSE_SUCCESS) return collected.toByteArray()
            if (response.code != RESPONSE_CONTINUE) {
                noteRefusal(response.code)
                runCatching { output.write(abortPacket(connectionId)); output.flush() }
                return null
            }
            output.write(continuationGetPacket(connectionId))
            output.flush()
        }
        return null
    }

    private fun noteRefusal(code: Int) {
        if (code == RESPONSE_UNAUTHORIZED || code == RESPONSE_FORBIDDEN) accessRefused = true
    }

    private fun appendPayloads(headers: List<ObexHeader>, out: ByteArrayOutputStream) {
        for (header in headers) {
            if (header.id == BODY_HEADER || header.id == END_OF_BODY_HEADER) out.write(header.value)
        }
    }

    private fun readPacket(input: InputStream): ObexResponse? {
        val head = readExactly(input, 3, allowEofAtStart = true) ?: return null
        // The 16-bit OBEX length field already bounds frames at MAX_FRAME_BYTES.
        val length = ((head[1].toInt() and 0xFF) shl 8) or (head[2].toInt() and 0xFF)
        if (length < 3) throw IOException("invalid obex frame length")
        val body = readExactly(input, length - 3, allowEofAtStart = false)
            ?: throw EOFException("short obex frame")
        return ObexResponse(head[0].toInt() and 0xFF, body)
    }

    private fun readExactly(input: InputStream, count: Int, allowEofAtStart: Boolean): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) {
                if (offset == 0 && allowEofAtStart) return null
                throw EOFException("short obex frame")
            }
            offset += read
        }
        return buffer
    }

    private fun frame(opcode: Int, body: ByteArray): ByteArray {
        val total = 3 + body.size
        check(total <= MAX_FRAME_BYTES) { "obex packet too large" }
        val out = ByteArray(total)
        out[0] = opcode.toByte()
        out[1] = (total ushr 8).toByte()
        out[2] = total.toByte()
        body.copyInto(out, destinationOffset = 3)
        return out
    }

    private fun unicodeHeader(headerId: Int, text: String): ByteArray {
        val utf16 = text.toByteArray(StandardCharsets.UTF_16BE)
        val value = utf16 + byteArrayOf(0, 0)
        return lengthHeader(headerId, value)
    }

    private fun byteHeader(headerId: Int, value: ByteArray): ByteArray = lengthHeader(headerId, value)

    private fun lengthHeader(headerId: Int, value: ByteArray): ByteArray {
        val length = 3 + value.size
        check(length <= 0xFFFF) { "obex header too large" }
        val out = ByteArray(length)
        out[0] = headerId.toByte()
        out[1] = (length ushr 8).toByte()
        out[2] = length.toByte()
        value.copyInto(out, destinationOffset = 3)
        return out
    }

    private fun connectionIdHeader(connectionId: Int?): ByteArray {
        if (connectionId == null) return ByteArray(0)
        return byteArrayOf(
            CONNECTION_ID_HEADER.toByte(),
            (connectionId ushr 24).toByte(),
            (connectionId ushr 16).toByte(),
            (connectionId ushr 8).toByte(),
            connectionId.toByte(),
        )
    }

    private fun writeUInt16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private data class ObexResponse(val code: Int, val body: ByteArray)

    private data class ConnectResult(val connectionId: Int?)

    companion object {
        const val PBAP_PSE_UUID = "0000112f-0000-1000-8000-00805f9b34fb"
        const val PBAP_PROFILE_UUID = "00001130-0000-1000-8000-00805f9b34fb"
        const val PBAP_TARGET_UUID = "796135f0-f0c5-11d8-0966-0800200c9a66"
        const val PBAP_PATH = "telecom/pb.vcf"
        const val PBAP_TYPE = "x-bt/phonebook"

        /** PBAP call-history listings (LP calls history; plan Section 4.7.1). */
        const val PBAP_CALL_INCOMING_PATH = "telecom/ich.vcf"
        const val PBAP_CALL_OUTGOING_PATH = "telecom/och.vcf"
        const val PBAP_CALL_MISSED_PATH = "telecom/mch.vcf"

        const val OPCODE_CONNECT = 0x80
        const val OPCODE_DISCONNECT = 0x81
        const val OPCODE_GET_FINAL = 0x83
        const val OPCODE_ABORT = 0xFF
        const val RESPONSE_CONTINUE = 0x90
        const val RESPONSE_SUCCESS = 0xA0
        private const val RESPONSE_UNAUTHORIZED = 0xC1
        private const val RESPONSE_FORBIDDEN = 0xC3
        const val VERSION_1_0 = 0x10

        const val NAME_HEADER = 0x01
        const val TYPE_HEADER = 0x42
        const val TARGET_HEADER = 0x46
        const val BODY_HEADER = 0x48
        const val END_OF_BODY_HEADER = 0x49
        const val CONNECTION_ID_HEADER = 0xCB

        const val DEFAULT_MAX_PACKET_SIZE = 0x4000
        const val MIN_PACKET_SIZE = 0x100
        const val MAX_PACKET_SIZE = 0xFFFF
        /** OBEX's 16-bit length field bounds one frame to 65535 bytes. */
        private const val MAX_FRAME_BYTES = 0xFFFF
        private const val MAX_GET_ROUNDS = 10_000
        private const val MAX_PHONEBOOK_BYTES = 16 * 1024 * 1024
        private const val CONNECT_FIXED_HEADER_LENGTH = 4

        /** PBAP Target UUID bytes used in the OBEX CONNECT Target header. */
        val PBAP_TARGET_BYTES: ByteArray = uuidBytes(PBAP_TARGET_UUID)

        /** Service UUIDs tried in order when opening the RFCOMM socket. */
        val SERVICE_UUIDS: List<UUID> = listOf(UUID.fromString(PBAP_PSE_UUID), UUID.fromString(PBAP_PROFILE_UUID))

        /** Parses OBEX headers starting at [start]; malformed/truncated headers throw. */
        fun parseHeaders(bytes: ByteArray, start: Int = 0): List<ObexHeader> {
            val headers = ArrayList<ObexHeader>()
            var offset = start
            while (offset < bytes.size) {
                val id = bytes[offset].toInt() and 0xFF
                when (id and 0xC0) {
                    0x00, 0x40 -> {
                        if (offset + 3 > bytes.size) malformed("truncated header length")
                        val length = ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                            (bytes[offset + 2].toInt() and 0xFF)
                        if (length < 3 || offset + length > bytes.size) malformed("invalid header length")
                        headers += ObexHeader(id, bytes.copyOfRange(offset + 3, offset + length))
                        offset += length
                    }
                    0x80 -> {
                        if (offset + 2 > bytes.size) malformed("truncated 1-byte header")
                        headers += ObexHeader(id, byteArrayOf(bytes[offset + 1]))
                        offset += 2
                    }
                    else -> {
                        if (offset + 5 > bytes.size) malformed("truncated 4-byte header")
                        headers += ObexHeader(id, bytes.copyOfRange(offset + 1, offset + 5))
                        offset += 5
                    }
                }
            }
            return headers
        }

        private fun malformed(message: String): Nothing = throw IOException(message)

        private fun readInt32(bytes: ByteArray): Int =
            ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)

        private fun uuidBytes(uuid: String): ByteArray {
            val parsed = UUID.fromString(uuid)
            val out = ByteArray(16)
            var msb = parsed.mostSignificantBits
            var lsb = parsed.leastSignificantBits
            for (i in 15 downTo 8) {
                out[i] = (lsb and 0xFF).toByte()
                lsb = lsb ushr 8
            }
            for (i in 7 downTo 0) {
                out[i] = (msb and 0xFF).toByte()
                msb = msb ushr 8
            }
            return out
        }
    }
}
