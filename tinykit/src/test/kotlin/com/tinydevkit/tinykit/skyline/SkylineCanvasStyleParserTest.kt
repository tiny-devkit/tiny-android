package com.tinydevkit.tinykit.skyline

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkylineCanvasStyleParserTest {

    @Test
    fun parsesHexRgbRgbaAndNamedColors() {
        assertEquals(Color.rgb(0xee, 0xf6, 0xff), SkylineCanvasStyleParser.parseColor("#eef6ff"))
        assertEquals(Color.rgb(0x07, 0xc1, 0x60), SkylineCanvasStyleParser.parseColor("#07c160"))
        assertEquals(Color.rgb(0xff, 0x88, 0x00), SkylineCanvasStyleParser.parseColor("#f80"))
        assertEquals(Color.argb(128, 10, 20, 30), SkylineCanvasStyleParser.parseColor("rgba(10, 20, 30, 0.5)"))
        assertEquals(Color.TRANSPARENT, SkylineCanvasStyleParser.parseColor("transparent"))
    }

    @Test
    fun parsesFontSizeAndWeight() {
        assertEquals(14f, SkylineCanvasStyleParser.parseFontSize("bold 14px sans-serif"), 0.01f)
        assertEquals(18.5f, SkylineCanvasStyleParser.parseFontSize("italic 700 18.5px PingFang SC"), 0.01f)
        assertTrue(SkylineCanvasStyleParser.isBoldFont("bold 14px sans-serif"))
        assertTrue(SkylineCanvasStyleParser.isBoldFont("600 14px sans-serif"))
        assertFalse(SkylineCanvasStyleParser.isBoldFont("400 14px sans-serif"))
        assertTrue(SkylineCanvasStyleParser.isItalicFont("italic 14px sans-serif"))
    }
}
