package com.tinydevkit.tinykit.service

/**
 * Pure-Kotlin RFC 4648 Base64 codec that works identically on Android API 24+
 * and plain JVM unit tests (without requiring Android API 26 `java.util.Base64`).
 */
object TinyBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
    }

    fun decode(input: String): ByteArray {
        val clean = input.filter { !it.isWhitespace() && it != '=' }
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArray((clean.length * 3) / 4)
        var outIndex = 0
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val code = ch.code
            val value = if (code < 128) DECODE_TABLE[code] else -1
            if (value < 0) continue
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                if (outIndex < out.size) {
                    out[outIndex++] = ((buffer ushr bits) and 0xFF).toByte()
                }
            }
        }
        return if (outIndex == out.size) out else out.copyOf(outIndex)
    }

    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val a = bytes[i].toInt() and 0xFF
            val hasB = i + 1 < bytes.size
            val hasC = i + 2 < bytes.size
            val b = if (hasB) bytes[i + 1].toInt() and 0xFF else 0
            val c = if (hasC) bytes[i + 2].toInt() and 0xFF else 0
            val n = (a shl 16) or (b shl 8) or c
            sb.append(ALPHABET[(n ushr 18) and 63])
            sb.append(ALPHABET[(n ushr 12) and 63])
            sb.append(if (hasB) ALPHABET[(n ushr 6) and 63] else '=')
            sb.append(if (hasC) ALPHABET[n and 63] else '=')
            i += 3
        }
        return sb.toString()
    }
}
