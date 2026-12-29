package com.tinydevkit.tinykit

import com.tinydevkit.tinykit.explorer.ExplorerTarget
import com.tinydevkit.tinykit.service.QuickJsServiceEngine
import com.tinydevkit.tinykit.service.TinyBase64
import com.tinydevkit.tinykit.skyline.SkylineBridgeCodec
import com.tinydevkit.tinykit.skyline.SkylinePageCommandGateway
import com.tinydevkit.tinykit.skyline.SkylineTreeCommandHandler
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tiny_host_core_ffi.RustHostCoreInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TinyKitUnitTest {

    @Test
    fun base64RoundTrip() {
        val raw = "TSNO\u0000\u0001\u0002hello-android".toByteArray(Charsets.UTF_8)
        val encoded = TinyBase64.encode(raw)
        val decoded = TinyBase64.decode(encoded)
        assertArrayEquals(raw, decoded)
    }

    @Test
    fun sessionPoolLruReuseAndEviction() {
        val evicted = mutableListOf<String>()
        val pool = TinySessionPool<String>(maxCapacity = 3) { evicted.add(it) }

        val (a1, reusedA1) = pool.acquire("demo") { "prog-demo" }
        assertEquals("prog-demo", a1)
        assertFalse(reusedA1)

        pool.acquire("todo") { "prog-todo" }
        pool.acquire("parity-demo") { "prog-parity" }

        // Touch demo so todo becomes least recently used
        val (a2, reusedA2) = pool.acquire("demo") { "should-not-create" }
        assertEquals("prog-demo", a2)
        assertTrue(reusedA2)

        // Adding 4th app must evict todo
        pool.acquire("wechat-demo") { "prog-wechat" }
        assertEquals(listOf("prog-todo"), evicted)
        assertEquals(3, pool.size)
        assertFalse(pool.contains("todo"))
        assertTrue(pool.contains("demo"))
        assertTrue(pool.contains("parity-demo"))
        assertTrue(pool.contains("wechat-demo"))
    }

    @Test
    fun hostCoreSessionDispatchesActions() {
        val actionsJson = JSONArray().apply {
            put(JSONObject().put("type", "createPage").put("pageId", "page-1").put("path", "pages/index/index").put("renderer", "skyline"))
            put(JSONObject().put("type", "activatePage").put("pageId", "page-1"))
            put(
                JSONObject()
                    .put("type", "updateUIState")
                    .put(
                        "state",
                        JSONObject()
                            .put("title", "Home")
                            .put("path", "pages/index/index")
                            .put("canBack", false)
                            .put(
                                "nav",
                                JSONObject()
                                    .put("custom", true)
                                    .put("backgroundColor", "#000000")
                                    .put("textStyle", "white"),
                            ),
                    ),
            )
        }.toString()

        val fakeCore = object : RustHostCoreInterface {
            override fun diagnosticsJson(): String = "[]"
            override fun exportTraceJson(): String = """{"traceEvents":[]}"""
            override fun handleEvent(eventJson: String, nowMs: ULong): String = "[]"
            override fun pageStackJson(): String = """["page-1"]"""
            override fun setAppVisible(visible: Boolean): String = "[]"
            override fun start(nowMs: ULong): String = actionsJson
        }

        val created = mutableListOf<Triple<String, String, String>>()
        val activated = mutableListOf<String>()
        var latestUi: HostUIState? = null

        val session = HostCoreSession(
            core = fakeCore,
            sink = object : HostCoreActionSink {
                override fun sendServiceFrame(frame: String) {}
                override fun sendRenderFrame(pageId: String, frame: String) {}
                override fun createPage(pageId: String, path: String, renderer: String) {
                    created.add(Triple(pageId, path, renderer))
                }
                override fun activatePage(pageId: String) {
                    activated.add(pageId)
                }
                override fun destroyPage(pageId: String) {}
                override fun setAppVisible(visible: Boolean) {}
                override fun updateUIState(state: JSONObject) {
                    latestUi = HostUIState.fromJson(state)
                }
                override fun platformCall(requestId: String, method: String, params: JSONObject, pageId: String?) {}
                override fun renderHostRequest(requestId: String, pageId: String, method: String, payload: JSONObject) {}
                override fun commandResult(command: String, result: Any?) {}
                override fun hostDiagnostic(level: String, payload: JSONObject) {}
            },
        )

        val count = session.start(1000L)
        assertEquals(3, count)
        assertEquals(listOf(Triple("page-1", "pages/index/index", "skyline")), created)
        assertEquals(listOf("page-1"), activated)
        assertEquals("Home", latestUi?.title)
        assertTrue(latestUi?.isCustomNavigation == true)
        assertEquals("white", latestUi?.navigationBarTextStyle)
        assertEquals(listOf("page-1"), session.pageStack())
    }

    @Test
    fun skylineCommandHandlerHandlesHelloFlowAndBinaryOps() {
        val appliedOps = mutableListOf<ByteArray>()
        val sourceSheets = mutableListOf<String>()
        val emittedFrames = mutableListOf<JSONObject>()

        val fakeGateway = object : SkylinePageCommandGateway {
            override val windowId: Int = 1
            override val numericPageId: Int = 1
            override fun setFeatureFlags(json: String) {}
            override fun clearStyleSheets() {}
            override fun appendBincodeStylesheet(path: String, data: ByteArray, scopeId: Int) {}
            override fun appendSourceStylesheet(path: String, content: String, scopeId: Int) {
                sourceSheets.add("$path:$scopeId")
            }
            override fun setViewport(width: Float, height: Float, scale: Float) {}
            override fun applyOpsBinary(data: ByteArray) {
                appliedOps.add(data)
            }
            override fun playAnimation(json: String) {}
            override fun clearAnimation(json: String) {}
            override fun setTextureId(nodeId: String, textureId: Long) {}
            override fun setInputFocused(numericNodeId: Int) {}
            override fun setHoverActive(nodeId: String, active: Boolean) {}
            override fun hoverConfig(nodeId: String): JSONObject? = null
            override fun hitTest(x: Double, y: Double): JSONObject? = null
            override fun measure(ids: List<String>): JSONObject = JSONObject()
            override fun inspectTree(): Any? = null
            override fun nodeStringId(numericNodeId: Int): String? = null
        }

        val codec = SkylineBridgeCodec("page-1").apply {
            onFrame = { emittedFrames.add(JSONObject(it)) }
        }
        val handler = SkylineTreeCommandHandler(
            pageId = "page-1",
            gateway = fakeGateway,
            codec = codec,
            bincodeLoader = { null },
            viewportProvider = { Triple(360f, 720f, 3f) },
        )

        // 1. runtime.hello -> runtime.ready with mode=skyline
        handler.handleMessage(
            JSONObject()
                .put("kind", "control")
                .put("domain", "runtime")
                .put("method", "hello"),
        )
        assertEquals(1, emittedFrames.size)
        val readyMsg = emittedFrames[0].getJSONArray("messages").getJSONObject(0)
        assertEquals("ready", readyMsg.getString("method"))
        assertEquals("skyline", readyMsg.getJSONObject("payload").getJSONObject("capabilities").getString("mode"))

        // 2. tree.flow with stylesheet + binary TSNO attachment
        val tsnoBytes = byteArrayOf(0x54, 0x53, 0x4E, 0x4F, 0x01)
        handler.handleMessage(
            JSONObject()
                .put("kind", "event")
                .put("domain", "tree")
                .put("method", "flow")
                .put(
                    "payload",
                    JSONObject()
                        .put("pagePath", "pages/sky/index")
                        .put(
                            "skylineStyles",
                            JSONArray().put(
                                JSONObject()
                                    .put("path", "app.wxss")
                                    .put("content", ".a { color: red; }")
                                    .put("scopeId", 0),
                            ),
                        )
                        .put("nodeOpsAttachment", 0)
                        .put("_tsnoB64", JSONArray().put(TinyBase64.encode(tsnoBytes)))
                        .put("ack", JSONArray().put("tok-1")),
                ),
        )

        assertEquals(listOf("app.wxss:0"), sourceSheets)
        assertEquals(1, appliedOps.size)
        assertArrayEquals(tsnoBytes, appliedOps[0])
        assertTrue(emittedFrames.any {
            it.getJSONArray("messages").getJSONObject(0).getString("method") == "pageReady"
        })
        assertTrue(emittedFrames.any {
            it.getJSONArray("messages").getJSONObject(0).getString("method") == "ack"
        })
    }

    @Test
    fun quickJsServiceEngineRunsSyncHostCallAndFrameRoundTrip() {
        val latch = CountDownLatch(1)
        val receivedFrame = AtomicReference<String?>()
        val errorRef = AtomicReference<String?>()

        val engine = QuickJsServiceEngine(
            textMeasurer = { _, text -> """{"width":${text.length * 8}}""" },
        )
        engine.onFrame = { frame ->
            receivedFrame.set(frame)
            latch.countDown()
        }
        engine.onError = { err ->
            errorRef.set(err)
            latch.countDown()
        }

        val miniEngineSource = """
            const info = JSON.parse(__tinySyncHostCall('system.info', '{}'));
            globalThis.__tinyReceiveFrame = (raw) => {
                __tinySend(JSON.stringify({ echo: raw, platform: info.platform, appId: __TINY_ANDROID_APP__.appId }));
            };
        """.trimIndent()

        engine.start(
            engineSource = miniEngineSource,
            appDataJson = """{"appId":"unit-test-app"}""",
            hostInfoJson = """{"system":{"platform":"android"}}""",
            syncHostCall = { method, _ ->
                if (method == "system.info") """{"platform":"android","pixelRatio":3}""" else "{}"
            },
        )
        engine.receiveFrame("hello-quickjs")

        assertTrue("Timed out waiting for QuickJS frame", latch.await(10, TimeUnit.SECONDS))
        engine.stop()

        assertEquals(null, errorRef.get())
        val frameStr = receivedFrame.get()
        assertNotNull(frameStr)
        val parsed = JSONObject(frameStr!!)
        assertEquals("hello-quickjs", parsed.getString("echo"))
        assertEquals("android", parsed.getString("platform"))
        assertEquals("unit-test-app", parsed.getString("appId"))
    }

    @Test
    fun explorerTargetParsesCompactAndFullUrls() {
        val compact = ExplorerTarget.parse("tiny://e/192.168.1.5:5189")
        assertNotNull(compact)
        assertEquals("http://192.168.1.5:5189/runtime/apps/local/generated/manifest.json", compact!!.manifestUrl)
        assertEquals("ws://192.168.1.5:5189/__tiny_dev/ws", compact.webSocketUrl)

        val compactCustom = ExplorerTarget.parse("tiny://e/192.168.1.5:5189/demo")
        assertNotNull(compactCustom)
        assertEquals("http://192.168.1.5:5189/runtime/apps/demo/generated/manifest.json", compactCustom!!.manifestUrl)

        val full = ExplorerTarget.parse("tiny://explorer?manifest=http%3A%2F%2F10.0.0.2%3A5189%2Fmanifest.json&ws=ws%3A%2F%2F10.0.0.2%3A5189%2Fws")
        assertNotNull(full)
        assertEquals("http://10.0.0.2:5189/manifest.json", full!!.manifestUrl)
        assertEquals("ws://10.0.0.2:5189/ws", full.webSocketUrl)

        val plainHttp = ExplorerTarget.parse("http://192.168.1.5:5189")
        assertNotNull(plainHttp)
        assertEquals("http://192.168.1.5:5189/runtime/apps/local/generated/manifest.json", plainHttp!!.manifestUrl)
        assertEquals("ws://192.168.1.5:5189/__tiny_dev/ws", plainHttp.webSocketUrl)
    }
}
