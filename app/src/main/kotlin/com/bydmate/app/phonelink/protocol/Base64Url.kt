package com.bydmate.app.phonelink.protocol

/**
 * Strict base64url without padding (RFC 4648 §5), the only binary encoding inside contract JSON
 * (LP.3 Conventions).
 *
 * [decode] rejects padding, white space, characters outside the alphabet, a length with a
 * remainder of 1, and a last character whose unused bits are not zero. Each field checks its
 * fixed decoded length: ids 16 bytes, nonces 32, public keys 65, commitments and MACs 32.
 */
object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** Base64url of [bytes] without padding. */
    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var index = 0
        while (index + 3 <= bytes.size) {
            val value = ((bytes[index].toInt() and 0xFF) shl 16) or
                ((bytes[index + 1].toInt() and 0xFF) shl 8) or
                (bytes[index + 2].toInt() and 0xFF)
            out.append(ALPHABET[value ushr 18])
            out.append(ALPHABET[(value ushr 12) and 0x3F])
            out.append(ALPHABET[(value ushr 6) and 0x3F])
            out.append(ALPHABET[value and 0x3F])
            index += 3
        }
        when (bytes.size - index) {
            1 -> {
                val value = (bytes[index].toInt() and 0xFF) shl 16
                out.append(ALPHABET[value ushr 18])
                out.append(ALPHABET[(value ushr 12) and 0x3F])
            }
            2 -> {
                val value = ((bytes[index].toInt() and 0xFF) shl 16) or
                    ((bytes[index + 1].toInt() and 0xFF) shl 8)
                out.append(ALPHABET[value ushr 18])
                out.append(ALPHABET[(value ushr 12) and 0x3F])
                out.append(ALPHABET[(value ushr 6) and 0x3F])
            }
        }
        return out.toString()
    }

    /** Strictly decodes [text], or null when it is not valid unpadded base64url. */
    fun decode(text: String): ByteArray? {
        val length = text.length
        if (length % 4 == 1) return null
        val digits = IntArray(length) { digit(text[it]) }
        if (digits.any { it < 0 }) return null
        val remainder = length % 4
        val output = ByteArray(length / 4 * 3 + when (remainder) {
            2 -> 1
            3 -> 2
            else -> 0
        })
        var outPos = 0
        var pos = 0
        while (pos + 4 <= length) {
            val value = (digits[pos] shl 18) or (digits[pos + 1] shl 12) or
                (digits[pos + 2] shl 6) or digits[pos + 3]
            output[outPos++] = (value ushr 16).toByte()
            output[outPos++] = (value ushr 8).toByte()
            output[outPos++] = value.toByte()
            pos += 4
        }
        when (remainder) {
            2 -> {
                // Unused low 4 bits of the last character must be zero.
                if ((digits[pos + 1] and 0x0F) != 0) return null
                output[outPos] = ((digits[pos] shl 2) or (digits[pos + 1] ushr 4)).toByte()
            }
            3 -> {
                // Unused low 2 bits of the last character must be zero.
                if ((digits[pos + 2] and 0x03) != 0) return null
                val value = (digits[pos] shl 12) or (digits[pos + 1] shl 6) or digits[pos + 2]
                output[outPos++] = (value ushr 10).toByte()
                output[outPos] = (value ushr 2).toByte()
            }
        }
        return output
    }

    /** Strictly decodes [text] and requires exactly [expectedLength] bytes. */
    fun decodeExact(text: String, expectedLength: Int): ByteArray? =
        decode(text)?.takeIf { it.size == expectedLength }

    private fun digit(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '-' -> 62
        '_' -> 63
        else -> -1
    }
}
