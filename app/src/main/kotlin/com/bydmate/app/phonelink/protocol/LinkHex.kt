package com.bydmate.app.phonelink.protocol

/** Hex encoding for contract test vectors and diagnostics; never for secrets on the wire. */
object LinkHex {
    private const val DIGITS = "0123456789abcdef"

    /** Lowercase hex of [bytes]. */
    fun encode(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(DIGITS[value ushr 4]).append(DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    /** Decodes [text] (even length, hex digits), or returns null when it is not valid hex. */
    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (index in out.indices) {
            val high = hexDigit(text[index * 2])
            val low = hexDigit(text[index * 2 + 1])
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    /** Decodes [text], throwing [IllegalArgumentException] when it is not valid hex. */
    fun decodeRequired(text: String): ByteArray =
        decode(text) ?: throw IllegalArgumentException("invalid hex string")

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
