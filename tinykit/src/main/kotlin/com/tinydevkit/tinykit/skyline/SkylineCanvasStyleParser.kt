package com.tinydevkit.tinykit.skyline

import android.graphics.Color
import java.util.Locale

/**
 * Pure CSS font & color parser for Android Skyline `<canvas>` 2D command streams.
 * Mirrors iOS `SkylineCanvasStyleParser.swift`.
 */
internal object SkylineCanvasStyleParser {
    private val FONT_SIZE_RE = Regex("""(\d+(?:\.\d+)?)px""", RegexOption.IGNORE_CASE)

    fun parseFontSize(font: String): Float {
        val match = FONT_SIZE_RE.find(font) ?: return 14f
        val value = match.groupValues[1].toFloatOrNull() ?: return 14f
        return if (value > 0f) value else 14f
    }

    fun isBoldFont(font: String): Boolean {
        val lower = font.lowercase(Locale.US)
        if ("bold" in lower) return true
        return Regex("""\b([6-9]00)\b""").containsMatchIn(lower)
    }

    fun isItalicFont(font: String): Boolean {
        val lower = font.lowercase(Locale.US)
        return "italic" in lower || "oblique" in lower
    }

    fun parseColor(raw: String): Int {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return Color.BLACK
        when (s) {
            "transparent" -> return Color.TRANSPARENT
            "black" -> return Color.BLACK
            "white" -> return Color.WHITE
            "red" -> return Color.RED
            "green" -> return Color.rgb(0, 128, 0)
            "blue" -> return Color.BLUE
            "yellow" -> return Color.YELLOW
            "gray", "grey" -> return Color.GRAY
        }
        if (s.startsWith("#")) {
            val hex = s.substring(1)
            when (hex.length) {
                3 -> {
                    val v = hex.toIntOrNull(16) ?: return Color.BLACK
                    val r = ((v shr 8) and 0xf) * 17
                    val g = ((v shr 4) and 0xf) * 17
                    val b = (v and 0xf) * 17
                    return Color.rgb(r, g, b)
                }
                4 -> {
                    val v = hex.toIntOrNull(16) ?: return Color.BLACK
                    val r = ((v shr 12) and 0xf) * 17
                    val g = ((v shr 8) and 0xf) * 17
                    val b = ((v shr 4) and 0xf) * 17
                    val a = (v and 0xf) * 17
                    return Color.argb(a, r, g, b)
                }
                6 -> {
                    val v = hex.toIntOrNull(16) ?: return Color.BLACK
                    return Color.rgb((v shr 16) and 0xff, (v shr 8) and 0xff, v and 0xff)
                }
                8 -> {
                    val v = hex.toLongOrNull(16) ?: return Color.BLACK
                    val r = ((v shr 24) and 0xff).toInt()
                    val g = ((v shr 16) and 0xff).toInt()
                    val b = ((v shr 8) and 0xff).toInt()
                    val a = (v and 0xff).toInt()
                    return Color.argb(a, r, g, b)
                }
            }
        }
        if ((s.startsWith("rgb(") || s.startsWith("rgba(")) && s.endsWith(")")) {
            val open = s.indexOf('(')
            val body = s.substring(open + 1, s.length - 1)
            val parts = body.split(',').mapNotNull { it.trim().toDoubleOrNull() }
            if (parts.size >= 3) {
                val r = parts[0].toInt().coerceIn(0, 255)
                val g = parts[1].toInt().coerceIn(0, 255)
                val b = parts[2].toInt().coerceIn(0, 255)
                val a = if (parts.size >= 4) {
                    (parts[3].coerceIn(0.0, 1.0) * 255.0 + 0.5).toInt()
                } else {
                    255
                }
                return Color.argb(a, r, g, b)
            }
        }
        return Color.BLACK
    }
}
