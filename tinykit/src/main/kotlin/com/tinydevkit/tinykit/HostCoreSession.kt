package com.tinydevkit.tinykit

import org.json.JSONArray
import org.json.JSONObject
import uniffi.tiny_host_core_ffi.RustHostCore
import uniffi.tiny_host_core_ffi.RustHostCoreInterface

/**
 * Native sink executed by the Kotlin host adapter for each Rust HostCore action.
 * Keeps HostCoreSession independent of WebView, QuickJS, and Flutter.
 */
interface HostCoreActionSink {
    fun sendServiceFrame(frame: String)
    fun sendRenderFrame(pageId: String, frame: String)
    fun createPage(pageId: String, path: String, renderer: String)
    fun activatePage(pageId: String)
    fun destroyPage(pageId: String)
    fun setAppVisible(visible: Boolean)
    fun updateUIState(state: JSONObject)
    fun platformCall(requestId: String, method: String, params: JSONObject, pageId: String?)
    fun renderHostRequest(requestId: String, pageId: String, method: String, payload: JSONObject)
    fun commandResult(command: String, result: Any?)
    fun hostDiagnostic(level: String, payload: JSONObject)
}

/**
 * Kotlin adapter around UniFFI `RustHostCore`.
 * Mirrors iOS `HostCoreSession.swift` so both mobile hosts share identical HostCore semantics.
 */
class HostCoreSession(
    private val core: RustHostCoreInterface,
    var sink: HostCoreActionSink? = null,
) : AutoCloseable {

    companion object {
        fun create(config: JSONObject, sink: HostCoreActionSink? = null): HostCoreSession {
            val core = RustHostCore(config.toString())
            return HostCoreSession(core, sink)
        }
    }

    fun start(nowMs: Long = System.currentTimeMillis()): Int =
        dispatch(core.start(nowMs.coerceAtLeast(0L).toULong()))

    fun receiveServiceFrame(frame: String, nowMs: Long = System.currentTimeMillis()): Int {
        val event = JSONObject().apply {
            put("type", "serviceFrame")
            put("frame", frame)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun receiveRenderFrame(pageId: String, frame: String, nowMs: Long = System.currentTimeMillis()): Int {
        val event = JSONObject().apply {
            put("type", "renderFrame")
            put("pageId", pageId)
            put("frame", frame)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun pageReady(pageId: String, nowMs: Long = System.currentTimeMillis()): Int {
        val event = JSONObject().apply {
            put("type", "pageReady")
            put("pageId", pageId)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun pageFailed(pageId: String, error: String, nowMs: Long = System.currentTimeMillis()): Int {
        val event = JSONObject().apply {
            put("type", "pageFailed")
            put("pageId", pageId)
            put("error", error)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun platformResult(
        requestId: String,
        result: Any? = null,
        error: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val event = JSONObject().apply {
            put("type", "platformResult")
            put("requestId", requestId)
            if (result != null) put("result", result)
            if (error != null) put("error", error)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun renderHostResult(
        requestId: String,
        result: Any? = null,
        error: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val event = JSONObject().apply {
            put("type", "renderHostResult")
            put("requestId", requestId)
            if (result != null) put("result", result)
            if (error != null) put("error", error)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun command(command: JSONObject, nowMs: Long = System.currentTimeMillis()): Int {
        val event = JSONObject().apply {
            put("type", "command")
            put("command", command)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun recordTraceSpans(
        lane: String,
        spans: JSONArray,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        if (spans.length() == 0) return 0
        val event = JSONObject().apply {
            put("type", "traceSpans")
            put("lane", lane)
            put("spans", spans)
        }
        return dispatch(core.handleEvent(event.toString(), nowMs.coerceAtLeast(0L).toULong()))
    }

    fun startTrace(
        categories: List<String>? = null,
        maxEvents: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val cmd = JSONObject().apply {
            put("type", "startTrace")
            if (categories != null) put("categories", JSONArray(categories))
            if (maxEvents != null) put("maxEvents", maxEvents)
        }
        return command(cmd, nowMs)
    }

    fun stopTrace(nowMs: Long = System.currentTimeMillis()): Int =
        command(JSONObject().put("type", "stopTrace"), nowMs)

    fun exportTrace(nowMs: Long = System.currentTimeMillis()): Int =
        command(JSONObject().put("type", "exportTrace"), nowMs)

    fun exportTraceJson(): String = core.exportTraceJson()

    fun setAppVisible(visible: Boolean): Int = dispatch(core.setAppVisible(visible))

    fun pageStack(): List<String> {
        val arr = runCatching { JSONArray(core.pageStackJson()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                add(arr.optString(i))
            }
        }
    }

    fun diagnosticsJson(): String = core.diagnosticsJson()

    override fun close() {
        sink = null
        (core as? AutoCloseable)?.close()
    }

    private fun dispatch(actionsJson: String): Int {
        val actions = JSONArray(actionsJson)
        val currentSink = sink ?: return actions.length()
        for (i in 0 until actions.length()) {
            val action = actions.optJSONObject(i) ?: continue
            when (action.optString("type")) {
                "sendServiceFrame" -> {
                    val frame = action.optJSONObject("frame") ?: continue
                    currentSink.sendServiceFrame(frame.toString())
                }
                "sendRenderFrame" -> {
                    val pageId = action.optString("pageId")
                    val frame = action.optJSONObject("frame") ?: continue
                    if (pageId.isNotEmpty()) {
                        currentSink.sendRenderFrame(pageId, frame.toString())
                    }
                }
                "createPage" -> {
                    val pageId = action.optString("pageId")
                    val path = action.optString("path")
                    val renderer = action.optString("renderer", "webview").ifEmpty { "webview" }
                    if (pageId.isNotEmpty()) {
                        currentSink.createPage(pageId, path, renderer)
                    }
                }
                "activatePage" -> {
                    val pageId = action.optString("pageId")
                    if (pageId.isNotEmpty()) currentSink.activatePage(pageId)
                }
                "destroyPage" -> {
                    val pageId = action.optString("pageId")
                    if (pageId.isNotEmpty()) currentSink.destroyPage(pageId)
                }
                "setAppVisible" -> {
                    currentSink.setAppVisible(action.optBoolean("visible", true))
                }
                "updateUIState" -> {
                    val state = action.optJSONObject("state") ?: continue
                    currentSink.updateUIState(state)
                }
                "platformCall" -> {
                    val requestId = action.optString("requestId")
                    val method = action.optString("method")
                    val params = action.optJSONObject("params") ?: JSONObject()
                    val pageId = action.optString("pageId").ifEmpty { null }
                    if (requestId.isNotEmpty() && method.isNotEmpty()) {
                        currentSink.platformCall(requestId, method, params, pageId)
                    }
                }
                "renderHostRequest" -> {
                    val requestId = action.optString("requestId")
                    val pageId = action.optString("pageId")
                    val method = action.optString("method")
                    val payload = action.optJSONObject("payload") ?: JSONObject()
                    if (requestId.isNotEmpty() && method.isNotEmpty()) {
                        currentSink.renderHostRequest(requestId, pageId, method, payload)
                    }
                }
                "commandResult" -> {
                    val command = action.optString("command")
                    if (command.isNotEmpty()) {
                        currentSink.commandResult(command, action.opt("result"))
                    }
                }
                "diagnostic" -> {
                    val level = action.optString("level", "log")
                    val payload = action.optJSONObject("payload") ?: JSONObject()
                    currentSink.hostDiagnostic(level, payload)
                }
            }
        }
        return actions.length()
    }
}
