package com.tinydevkit.tinykit.skyline

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device arm64 instrumented tests verifying `SkylineWorkletV8Engine` (`libtiny_v8_jni.so` +
 * `libv8android.so`) and its pure-C ABI round-trip with Rust `libtiny_host_core_ffi.so`.
 */
@RunWith(AndroidJUnit4::class)
class SkylineWorkletV8EngineInstrumentedTest {

    @Test
    fun evaluatesStyleMapperEventClosureZeroHashAndCrossThreadLocker() {
        val engine = SkylineWorkletV8Engine()
        assertTrue("SkylineWorkletV8Engine must initialize cleanly", engine.isReady)
        try {
            // 1. Style mapper using `this._closure` (mirrors iOS SkylineModulesTests)
            val styleOut = engine.evaluate(
                hash = 1001L,
                code = "function() { return { opacity: this._closure.sv.value }; }",
                closureJson = """{"sv":{"__tinySharedId":1,"value":0.5}}""",
            )
            assertNotNull(styleOut)
            assertEquals(0.5, JSONObject(styleOut!!).getDouble("opacity"), 1e-6)

            // 2. Style mapper matching `@tiny-devkit/compiler` output (`jsThis._closure`)
            val compiledStyleOut = engine.evaluate(
                hash = 9001L,
                code = "function _f() { const { offset } = jsThis._closure; { return { transform: `translateX(${'$'}{offset.value}px)`, opacity: offset.value / 100 }; } }",
                closureJson = """{"offset":{"__tinySharedId":2,"value":40}}""",
            )
            assertNotNull(compiledStyleOut)
            val compiledJson = JSONObject(compiledStyleOut!!)
            assertEquals("translateX(40px)", compiledJson.getString("transform"))
            assertEquals(0.4, compiledJson.getDouble("opacity"), 1e-6)

            // 3. Event closure returning `{ sharedUpdates }` for both `evt.scrollTop` & `evt.detail.scrollTop`
            val evtOut = engine.evaluate(
                hash = 1002L,
                code = "function(evt) { this._closure.sv.value = evt.scrollTop + evt.detail.scrollTop; }",
                closureJson = """{"event":{"scrollTop":48},"closure":{"sv":{"__tinySharedId":1,"value":0}}}""",
            )
            assertNotNull(evtOut)
            assertEquals(96.0, JSONObject(evtOut!!).getJSONObject("sharedUpdates").getDouble("1"), 1e-6)

            // 4. `hash == 0` must never collide across distinct functions
            val zeroA = engine.evaluate(
                hash = 0L,
                code = "function() { return { opacity: 0.25 }; }",
                closureJson = "{}",
            )
            val zeroB = engine.evaluate(
                hash = 0L,
                code = "function() { return { opacity: 0.75 }; }",
                closureJson = "{}",
            )
            assertEquals(0.25, JSONObject(zeroA!!).getDouble("opacity"), 1e-6)
            assertEquals(0.75, JSONObject(zeroB!!).getDouble("opacity"), 1e-6)

            // 5. Exception safety: invalid worklet returns null without poisoning subsequent evals
            val bad = engine.evaluate(
                hash = 1003L,
                code = "function() { throw new Error('boom'); }",
                closureJson = "{}",
            )
            assertNull(bad)
            val afterBad = engine.evaluate(
                hash = 1001L,
                code = "function() { return { opacity: this._closure.sv.value }; }",
                closureJson = """{"sv":{"__tinySharedId":1,"value":0.9}}""",
            )
            assertEquals(0.9, JSONObject(afterBad!!).getDouble("opacity"), 1e-6)

            // 6. Cross-thread `v8::Locker` evaluation simulating Flutter `1.ui` thread
            val workerResult = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)
            Thread({
                workerResult.set(
                    engine.evaluate(
                        hash = 9001L,
                        code = "function _f() { const { offset } = jsThis._closure; { return { transform: `translateX(${'$'}{offset.value}px)`, opacity: offset.value / 100 }; } }",
                        closureJson = """{"offset":{"__tinySharedId":2,"value":85}}""",
                    ),
                )
                latch.countDown()
            }, "fake-flutter-ui-thread").start()
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            val crossJson = JSONObject(workerResult.get()!!)
            assertEquals("translateX(85px)", crossJson.getString("transform"))
            assertEquals(0.85, crossJson.getDouble("opacity"), 1e-6)
        } finally {
            engine.dispose()
        }
    }

    @Test
    fun pureCTrampolineExecutesWorkletEventAndMapperInsideRustSkylineOnUiThread() {
        val lib = TinySkylineNative.lib
        val winId = lib.tiny_skyline_window_create(390f, 844f, 3f)
        assertTrue("window created", winId > 0)

        val engine = SkylineWorkletV8Engine()
        assertTrue("engine attached to Rust window", engine.attachToWindow(winId))

        try {
            assertEquals(TinySkylineNative.OK, lib.tiny_skyline_page_create(winId, 1, 390f, 844f, 3f))

            // Create node "sv-1" in Rust Skyline page via minimal TSNO v1 batch (`CreateElement` + `SetRoot`)
            val tsno = buildMinimalTsnoCreateNode("sv-1", "scroll-view")
            assertEquals(
                TinySkylineNative.OK,
                lib.tiny_skyline_page_apply_ops_binary(winId, 1, tsno, tsno.size.toLong()),
            )

            // Create SharedValue initialized to 0
            val initBytes = TinySkylineNative.utf8("0")
            val sharedId = lib.tiny_skyline_worklet_create_shared(winId, initBytes, initBytes.size.toLong())
            assertTrue("sharedId > 0", sharedId > 0)

            // Register `worklet:onscrollupdate` handler on node "sv-1"
            val nodeBytes = TinySkylineNative.utf8("sv-1")
            val evtBytes = TinySkylineNative.utf8("onscrollupdate")
            val codeBytes = TinySkylineNative.utf8(
                "function handleScroll(evt) { const { scrollY } = jsThis._closure; { scrollY.value = evt.scrollTop; } }",
            )
            val closureBytes = TinySkylineNative.utf8("""{"scrollY":{"__tinySharedId":$sharedId}}""")
            assertEquals(
                TinySkylineNative.OK,
                lib.tiny_skyline_worklet_register_event_binding(
                    winId,
                    1,
                    nodeBytes,
                    nodeBytes.size.toLong(),
                    evtBytes,
                    evtBytes.size.toLong(),
                    7777L,
                    codeBytes,
                    codeBytes.size.toLong(),
                    closureBytes,
                    closureBytes.size.toLong(),
                ),
            )

            // Register a compiled style mapper on "sv-1" reading `scrollY`
            val mapperCode = TinySkylineNative.utf8(
                "function _f() { const { scrollY } = jsThis._closure; { return { opacity: Math.min(1, scrollY.value / 200) }; } }",
            )
            val mapperId = lib.tiny_skyline_worklet_register_mapper(
                winId,
                1,
                nodeBytes,
                nodeBytes.size.toLong(),
                intArrayOf(sharedId),
                1L,
                8888L,
                mapperCode,
                mapperCode.size.toLong(),
                closureBytes,
                closureBytes.size.toLong(),
            )
            assertTrue("mapperId > 0", mapperId > 0)

            // Resolve numeric nodeId of "sv-1" (first created node after page root is numericId 1)
            val numericId = (1..8).firstOrNull { candidate ->
                TinySkylineNative.readOwnedRustString { outPtr, outLen ->
                    lib.tiny_skyline_page_node_string_id(winId, 1, candidate, outPtr, outLen)
                } == "sv-1"
            }
            assertNotNull("node 'sv-1' must exist in Rust page", numericId)

            // Dispatch EVT_SCROLL from a separate thread (simulating Flutter `1.ui`), executing pure C++ V8 trampoline!
            val latch = CountDownLatch(1)
            val errRef = AtomicReference<Throwable?>(null)
            Thread({
                try {
                    val payload = TinySkylineNative.utf8("""{"scrollTop":148.5,"scrollLeft":0}""")
                    val rc = lib.tiny_skyline_dispatch_event(
                        winId,
                        1,
                        numericId!!,
                        TinySkylineNative.EVT_SCROLL,
                        payload,
                        payload.size.toLong(),
                    )
                    assertEquals(TinySkylineNative.OK, rc)
                    assertEquals(TinySkylineNative.OK, lib.tiny_skyline_begin_frame(winId, 16_666L))
                } catch (t: Throwable) {
                    errRef.set(t)
                } finally {
                    latch.countDown()
                }
            }, "fake-flutter-ui-thread").start()

            assertTrue(latch.await(5, TimeUnit.SECONDS))
            errRef.get()?.let { throw it }

            // Verify SharedValue was updated synchronously on the UI thread by V8 Worklet!
            val updatedJson = TinySkylineNative.readOwnedRustString { outPtr, outLen ->
                lib.tiny_skyline_worklet_get_shared_json(winId, sharedId, outPtr, outLen)
            }
            assertNotNull(updatedJson)
            assertEquals(148.5, updatedJson!!.toDouble(), 1e-4)
        } finally {
            engine.detachFromWindow(winId)
            lib.tiny_skyline_window_destroy(winId)
            engine.dispose()
        }
    }

    /** Encode a bit-exact TSNO v1 binary batch: `CreateElement(id, tag)` + `SetRoot(id)`. */
    private fun buildMinimalTsnoCreateNode(id: String, tag: String): ByteArray {
        val ops = ByteArrayOutputStream()
        fun ByteArrayOutputStream.writeU16(v: Int) {
            write(v and 0xff)
            write((v ushr 8) and 0xff)
        }
        fun ByteArrayOutputStream.writeU32(v: Int) {
            val bb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v)
            write(bb.array())
        }
        // Op 0: OP_CREATE_ELEMENT (0x01): id=0, tag=1, stylingName=NONE, scopes=[], scopeChain=[]
        ops.write(0x01)
        ops.writeU32(0)
        ops.writeU32(1)
        ops.writeU32(-1) // u32::MAX (TSNO_NONE_STR)
        ops.writeU32(0)
        ops.writeU32(0)
        // Op 1: OP_SET_ROOT (0x06): id=0
        ops.write(0x06)
        ops.writeU32(0)
        val opBytes = ops.toByteArray()

        val out = ByteArrayOutputStream()
        // Header (16 bytes): magic "TSNO", version=1, flags=1 (COMPOSED), op_count=2, string_table_off
        out.write(byteArrayOf('T'.code.toByte(), 'S'.code.toByte(), 'N'.code.toByte(), 'O'.code.toByte()))
        out.writeU16(1)
        out.writeU16(1)
        out.writeU32(2)
        out.writeU32(16 + opBytes.size)
        out.write(opBytes)

        // String table
        val strings = listOf(id, tag)
        out.writeU32(strings.size)
        for (s in strings) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            out.writeU32(bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }
}
