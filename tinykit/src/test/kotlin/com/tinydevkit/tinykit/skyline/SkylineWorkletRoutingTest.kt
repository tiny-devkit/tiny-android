package com.tinydevkit.tinykit.skyline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SkylineWorkletRoutingTest {

    @Test
    fun parsesWorkletHashesAcross53BitAndUnsigned64BitRanges() {
        assertEquals(0L, SkylineEnginePool.parseWorkletHash("0"))
        assertEquals(123456789012345L, SkylineEnginePool.parseWorkletHash("123456789012345"))
        // 53-bit max safe JS integer emitted by @tiny-devkit/compiler
        assertEquals(9007199254740991L, SkylineEnginePool.parseWorkletHash("9007199254740991"))
        // Unsigned 64-bit value above Long.MAX_VALUE preserves exact bit pattern
        assertEquals((-1L), SkylineEnginePool.parseWorkletHash("18446744073709551615"))
        assertEquals(42L, SkylineEnginePool.parseWorkletHash("42.0"))
        assertEquals(0L, SkylineEnginePool.parseWorkletHash("invalid"))
    }

    @Test
    fun resolvesExactWindowAndNumericPageIdForMixedWebViewSkylineStack() {
        // Simulates opening WebView home ("page-1") then navigating to Skyline ("page-2")
        // whose SkylineWindowSession assigns numericPageId = 1 inside windowId = 7.
        SkylineEnginePool.registerPageRoute("page-2", windowId = 7, numericPageId = 1)
        try {
            val route = SkylineEnginePool.resolveWorkletRoute("page-2")
            assertEquals(SkylineEnginePool.PageRoute(windowId = 7, numericPageId = 1), route)
            assertNull(SkylineEnginePool.resolveWorkletRoute("page-99"))
        } finally {
            SkylineEnginePool.unregisterPageRoute("page-2")
        }
    }
}
