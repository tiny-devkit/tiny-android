package com.tinydevkit.tinykit.skyline

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.tinydevkit.tinykit.service.SkylineServiceBridgeHandler
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngineGroup
import io.flutter.embedding.engine.dart.DartExecutor
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared `FlutterEngineGroup` pool and page router for Android Skyline pages (ADR-0036).
 *
 * - Consecutive Skyline pages share ONE `SkylineWindowSession` (one `FlutterEngine`
 *   running `skylineLiveMain` with an internal Dart `SkylinePageStack`).
 * - Service thread direct Skyline FFI calls (`applyOperationsBinary`, Worklet shared values)
 *   route through this pool into `libtiny_host_core_ffi.so`.
 */
object SkylineEnginePool {
    data class PageRoute(val windowId: Int, val numericPageId: Int)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var engineGroup: FlutterEngineGroup? = null
    @Volatile
    private var warmUpStarted = false
    private var tracingEnabled = false
    private val drainedSpans = mutableListOf<Any>()
    private val pageRoutes = ConcurrentHashMap<String, PageRoute>()
    private val queuedOps = ConcurrentHashMap<String, MutableList<ByteArray>>()

    /**
     * Asynchronously warm up `FlutterLoader` and `FlutterEngineGroup` on app idle so
     * the first Skyline page opens without stalling the main UI thread.
     */
    fun warmUp(context: Context) {
        if (warmUpStarted || engineGroup != null) return
        warmUpStarted = true
        val appContext = context.applicationContext
        mainHandler.post {
            Looper.myQueue().addIdleHandler {
                runCatching {
                    val loader = FlutterInjector.instance().flutterLoader()
                    loader.startInitialization(appContext)
                    loader.ensureInitializationCompleteAsync(appContext, null, mainHandler) {
                        runCatching {
                            if (engineGroup == null) {
                                engineGroup = FlutterEngineGroup(appContext)
                            }
                        }
                    }
                }
                false
            }
        }
    }

    @Synchronized
    private fun ensureEngineGroup(context: Context): FlutterEngineGroup {
        val loader = FlutterInjector.instance().flutterLoader()
        loader.startInitialization(context.applicationContext)
        loader.ensureInitializationComplete(context.applicationContext, null)
        val existing = engineGroup
        if (existing != null) return existing
        return FlutterEngineGroup(context.applicationContext).also { engineGroup = it }
    }

    fun createWindowSession(
        context: Context,
        widthDp: Float,
        heightDp: Float,
        scale: Float,
        appRoot: File,
        appId: String,
    ): SkylineWindowSession {
        val winId = TinySkylineNative.lib.tiny_skyline_window_create(widthDp, heightDp, scale)
        check(winId != 0) { "tiny_skyline_window_create failed" }

        if (tracingEnabled) {
            TinySkylineNative.lib.tiny_skyline_trace_set_enabled(winId, 1.toByte())
        }

        val group = ensureEngineGroup(context)
        val bundlePath = FlutterInjector.instance().flutterLoader().findAppBundlePath()
        val route = Uri.Builder()
            .path("/window/$winId")
            .appendQueryParameter("appRoot", appRoot.absolutePath)
            .appendQueryParameter("appId", appId)
            .build()
            .toString()

        val options = FlutterEngineGroup.Options(context)
            .setDartEntrypoint(DartExecutor.DartEntrypoint(bundlePath, "skylineLiveMain"))
            .setInitialRoute(route)

        val engine = group.createAndRunEngine(options)
        return SkylineWindowSession(
            context = context,
            windowId = winId,
            engine = engine,
            onWillDestroy = {
                if (tracingEnabled) {
                    val spans = drainWindowSpans(winId)
                    synchronized(drainedSpans) {
                        for (i in 0 until spans.length()) {
                            drainedSpans.add(spans.get(i))
                        }
                    }
                }
            },
        )
    }

    fun registerPageRoute(pageId: String, windowId: Int, numericPageId: Int) {
        pageRoutes[pageId] = PageRoute(windowId, numericPageId)
        val queued = queuedOps.remove(pageId) ?: return
        for (batch in queued) {
            TinySkylineNative.lib.tiny_skyline_page_apply_ops_binary(
                windowId,
                numericPageId,
                batch,
                batch.size.toLong(),
            )
        }
    }

    fun unregisterPageRoute(pageId: String) {
        pageRoutes.remove(pageId)
        queuedOps.remove(pageId)
    }

    fun resolvePageRoute(pageId: String): PageRoute? = pageRoutes[pageId]

    internal fun parseWorkletHash(raw: String): Long =
        raw.toULongOrNull()?.toLong() ?: raw.toDoubleOrNull()?.toLong() ?: 0L

    internal fun resolveWorkletRoute(pageId: String): PageRoute? {
        pageRoutes[pageId]?.let { return it }
        val numeric = pageId.toIntOrNull()
        if (numeric != null && numeric > 0) {
            val winId = activeWindowId()
            if (winId != 0) return PageRoute(winId, numeric)
        }
        return null
    }

    fun activeWindowId(): Int = pageRoutes.values.lastOrNull()?.windowId
        ?: TinySkylineNative.lib.tiny_skyline_latest_window_id()

    fun setTracingEnabled(enabled: Boolean) {
        tracingEnabled = enabled
        if (enabled) {
            synchronized(drainedSpans) { drainedSpans.clear() }
        }
        val flag = if (enabled) 1.toByte() else 0.toByte()
        for (winId in pageRoutes.values.map { it.windowId }.distinct()) {
            TinySkylineNative.lib.tiny_skyline_trace_set_enabled(winId, flag)
        }
    }

    fun drainTraceSpans(): JSONArray {
        val result = JSONArray()
        synchronized(drainedSpans) {
            for (item in drainedSpans) result.put(item)
            drainedSpans.clear()
        }
        for (winId in pageRoutes.values.map { it.windowId }.distinct()) {
            val spans = drainWindowSpans(winId)
            for (i in 0 until spans.length()) {
                result.put(spans.get(i))
            }
        }
        return result
    }

    private fun drainWindowSpans(winId: Int): JSONArray {
        val raw = TinySkylineNative.readOwnedRustString { outPtr, outLen ->
            TinySkylineNative.lib.tiny_skyline_trace_drain_json(winId, outPtr, outLen)
        } ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }

    fun createServiceBridgeHandler(): SkylineServiceBridgeHandler = object : SkylineServiceBridgeHandler {
        override fun clearStyleSheets(pageId: String) {
            val route = pageRoutes[pageId] ?: return
            TinySkylineNative.lib.tiny_skyline_page_clear_style_sheets(route.windowId, route.numericPageId)
        }

        override fun appendSourceStylesheet(pageId: String, stylePath: String, content: String, scopeId: Int) {
            val route = pageRoutes[pageId] ?: return
            val pathBytes = TinySkylineNative.utf8(stylePath)
            val contentBytes = TinySkylineNative.utf8(content)
            TinySkylineNative.lib.tiny_skyline_page_append_source_stylesheet(
                route.windowId,
                route.numericPageId,
                pathBytes,
                pathBytes.size.toLong(),
                contentBytes,
                contentBytes.size.toLong(),
                scopeId,
            )
        }

        override fun applyOperationsBinary(pageId: String, tsnoBytes: ByteArray) {
            if (tsnoBytes.isEmpty()) return
            val route = pageRoutes[pageId]
            if (route != null) {
                TinySkylineNative.lib.tiny_skyline_page_apply_ops_binary(
                    route.windowId,
                    route.numericPageId,
                    tsnoBytes,
                    tsnoBytes.size.toLong(),
                )
            } else {
                queuedOps.computeIfAbsent(pageId) { mutableListOf() }.add(tsnoBytes)
            }
        }

        override fun flush(pageId: String) {
            // Rust Skyline schedules VSync beginFrame via registered Dart schedule_frame callback.
        }

        override fun workletCreateShared(initialJson: String): Int {
            val winId = activeWindowId()
            if (winId == 0) return 0
            val bytes = TinySkylineNative.utf8(initialJson)
            return TinySkylineNative.lib.tiny_skyline_worklet_create_shared(winId, bytes, bytes.size.toLong())
        }

        override fun workletGetShared(sharedId: Int): String {
            val winId = activeWindowId()
            if (winId == 0) return "0"
            return TinySkylineNative.readOwnedRustString { outPtr, outLen ->
                TinySkylineNative.lib.tiny_skyline_worklet_get_shared_json(winId, sharedId, outPtr, outLen)
            } ?: "0"
        }

        override fun workletSetShared(sharedId: Int, valueJson: String) {
            val winId = activeWindowId()
            if (winId == 0) return
            val bytes = TinySkylineNative.utf8(valueJson)
            TinySkylineNative.lib.tiny_skyline_worklet_set_shared_json(winId, sharedId, bytes, bytes.size.toLong())
        }

        override fun workletStartAnimation(sharedId: Int, specJson: String) {
            val winId = activeWindowId()
            if (winId == 0) return
            val bytes = TinySkylineNative.utf8(specJson)
            TinySkylineNative.lib.tiny_skyline_worklet_start_animation_json(winId, sharedId, bytes, bytes.size.toLong())
        }

        override fun workletCancelAnimation(sharedId: Int) {
            val winId = activeWindowId()
            if (winId == 0) return
            TinySkylineNative.lib.tiny_skyline_worklet_cancel_animation(winId, sharedId)
        }

        override fun workletRegisterMapper(
            pageId: String,
            nodeId: String,
            depsJson: String,
            workletHash: String,
            asString: String,
            closureJson: String,
        ): Int {
            val route = resolveWorkletRoute(pageId) ?: return 0
            val depsArr = runCatching { JSONArray(depsJson) }.getOrElse { JSONArray() }
            val deps = IntArray(depsArr.length()) { depsArr.optInt(it) }
            val nodeBytes = TinySkylineNative.utf8(nodeId)
            val codeBytes = TinySkylineNative.utf8(asString)
            val closureBytes = TinySkylineNative.utf8(closureJson)
            val hashLong = parseWorkletHash(workletHash)
            return TinySkylineNative.lib.tiny_skyline_worklet_register_mapper(
                route.windowId,
                route.numericPageId,
                nodeBytes,
                nodeBytes.size.toLong(),
                deps,
                deps.size.toLong(),
                hashLong,
                codeBytes,
                codeBytes.size.toLong(),
                closureBytes,
                closureBytes.size.toLong(),
            )
        }

        override fun workletUnregisterMapper(mapperId: Int) {
            val winId = activeWindowId()
            if (winId == 0) return
            TinySkylineNative.lib.tiny_skyline_worklet_unregister_mapper(winId, mapperId)
        }

        override fun workletRegisterEventBinding(
            pageId: String,
            nodeId: String,
            eventName: String,
            workletHash: String,
            asString: String,
            closureJson: String,
        ) {
            val route = resolveWorkletRoute(pageId) ?: return
            val nodeBytes = TinySkylineNative.utf8(nodeId)
            val eventBytes = TinySkylineNative.utf8(eventName)
            val codeBytes = TinySkylineNative.utf8(asString)
            val closureBytes = TinySkylineNative.utf8(closureJson)
            val hashLong = parseWorkletHash(workletHash)
            TinySkylineNative.lib.tiny_skyline_worklet_register_event_binding(
                route.windowId,
                route.numericPageId,
                nodeBytes,
                nodeBytes.size.toLong(),
                eventBytes,
                eventBytes.size.toLong(),
                hashLong,
                codeBytes,
                codeBytes.size.toLong(),
                closureBytes,
                closureBytes.size.toLong(),
            )
        }

        override fun workletUnregisterEventBinding(pageId: String, nodeId: String, eventName: String) {
            val route = resolveWorkletRoute(pageId) ?: return
            val nodeBytes = TinySkylineNative.utf8(nodeId)
            val eventBytes = TinySkylineNative.utf8(eventName)
            TinySkylineNative.lib.tiny_skyline_worklet_unregister_event_binding(
                route.windowId,
                route.numericPageId,
                nodeBytes,
                nodeBytes.size.toLong(),
                eventBytes,
                eventBytes.size.toLong(),
            )
        }
    }
}
