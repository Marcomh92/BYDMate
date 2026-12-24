package com.bydmate.app.phonelink.protocol

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Thrown when a frame has a length outside the LP.3 range or the stream ends inside a frame. */
class LinkFrameException(message: String) : Exception(message)

/**
 * Reads framed bodies from one byte stream (LP.3): `u32be length ‖ body`.
 *
 * [readPlainFrame] and [readSecureFrame] enforce the one range each frame kind allows: a length
 * outside it is a violation and the caller closes the connection without replying. A stream that
 * ends cleanly at a frame boundary returns null; ending inside a frame throws
 * [LinkFrameException].
 *
 * The reader blocks on [input]; deadlines belong to the transport (socket timeout or a
 * [LinkClock] tick in the connection loop). It is not thread-safe: one reader consumes one
 * stream.
 */
class FrameReader(private val input: InputStream) {
    /** The next plain-frame body (2–4096 bytes), or null when the stream ended at a boundary. */
    fun readPlainFrame(): ByteArray? =
        readFrame(Limits.PLAIN_FRAME_MIN_BYTES, Limits.PLAIN_FRAME_MAX_BYTES)

    /** The next secure-frame body (17–262,160 bytes), or null when the stream ended at a boundary. */
    fun readSecureFrame(): ByteArray? =
        readFrame(Limits.SECURE_FRAME_MIN_BYTES, Limits.SECURE_FRAME_MAX_BYTES)

    private fun readFrame(minBytes: Int, maxBytes: Int): ByteArray? {
        val header = readFully(HEADER_BYTES, allowCleanEndOfStream = true) ?: return null
        val length = ((header[0].toLong() and 0xFF) shl 24) or
            ((header[1].toLong() and 0xFF) shl 16) or
            ((header[2].toLong() and 0xFF) shl 8) or
            (header[3].toLong() and 0xFF)
        if (length < minBytes || length > maxBytes) {
            throw LinkFrameException("frame length outside $minBytes..$maxBytes")
        }
        return readFully(length.toInt(), allowCleanEndOfStream = false)
            ?: throw LinkFrameException("stream ended inside a frame")
    }

    private fun readFully(count: Int, allowCleanEndOfStream: Boolean): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        var zeroReads = 0
        while (offset < count) {
            val read = try {
                input.read(buffer, offset, count - offset)
            } catch (_: IOException) {
                failRead("read failed")
            }
            if (read < 0) {
                if (offset == 0 && allowCleanEndOfStream) return null
                failRead("stream ended inside a frame")
            }
            if (read == 0) {
                // A blocking stream should not return 0 for a non-empty request; do not spin forever.
                zeroReads += 1
                if (zeroReads >= MAX_ZERO_READS) failRead("read stalled")
                continue
            }
            zeroReads = 0
            offset += read
        }
        return buffer
    }

    private fun failRead(message: String): Nothing = throw LinkFrameException(message)

    private companion object {
        const val HEADER_BYTES = 4
        const val MAX_ZERO_READS = 1024
    }
}

/**
 * Writes framed bodies to one byte stream (LP.3): `u32be length ‖ body`.
 *
 * Each frame goes out whole, in one write, and frames never interleave: [writePlainFrame] and
 * [writeSecureFrame] are synchronized on this writer. A body outside the range of its frame kind
 * is rejected before anything is written. The caller must not write to the same stream by any
 * other path.
 */
class FrameWriter(private val output: OutputStream) {
    /** Writes one plain frame (body 2–4096 bytes). */
    @Synchronized
    fun writePlainFrame(body: ByteArray) {
        writeFrame(body, Limits.PLAIN_FRAME_MIN_BYTES, Limits.PLAIN_FRAME_MAX_BYTES)
    }

    /** Writes one secure frame (body 17–262,160 bytes, `ciphertext ‖ tag`). */
    @Synchronized
    fun writeSecureFrame(body: ByteArray) {
        writeFrame(body, Limits.SECURE_FRAME_MIN_BYTES, Limits.SECURE_FRAME_MAX_BYTES)
    }

    private fun writeFrame(body: ByteArray, minBytes: Int, maxBytes: Int) {
        if (body.size < minBytes || body.size > maxBytes) {
            throw LinkFrameException("frame body outside $minBytes..$maxBytes")
        }
        val frame = ByteArray(HEADER_BYTES + body.size)
        frame[0] = (body.size ushr 24).toByte()
        frame[1] = (body.size ushr 16).toByte()
        frame[2] = (body.size ushr 8).toByte()
        frame[3] = body.size.toByte()
        System.arraycopy(body, 0, frame, HEADER_BYTES, body.size)
        try {
            output.write(frame)
            output.flush()
        } catch (_: IOException) {
            throw LinkFrameException("write failed")
        }
    }

    private companion object {
        const val HEADER_BYTES = 4
    }
}
