package com.tinydevkit.tinykit.skyline

import org.json.JSONArray
import org.json.JSONObject

/**
 * Page-scoped command/query boundary to Rust `native/skyline-ffi`.
 * Abstracted behind an interface so Bridge, Hover, and Touch/Gesture logic
 * can be unit-tested on JVM without booting a live Flutter engine.
 */
interface SkylinePageCommandGateway {
    val windowId: Int
    val numericPageId: Int

    fun setFeatureFlags(json: String)
    fun clearStyleSheets()
    fun appendBincodeStylesheet(path: String, data: ByteArray, scopeId: Int)
    fun appendSourceStylesheet(path: String, content: String, scopeId: Int)
    fun setViewport(width: Float, height: Float, scale: Float)
    fun applyOpsBinary(data: ByteArray)
    fun enqueueRenderOps(data: ByteArray)
    fun playAnimation(json: String)
    fun clearAnimation(json: String)
    fun setTextureId(nodeId: String, textureId: Long)
    fun setInputFocused(numericNodeId: Int)
    fun setHoverActive(nodeId: String, active: Boolean)
    fun hoverConfig(nodeId: String): JSONObject?
    fun hitTest(x: Double, y: Double): JSONObject?
    fun measure(ids: List<String>): JSONObject
    fun inspectTree(): Any?
    fun nodeStringId(numericNodeId: Int): String?
}

class RustSkylinePageGateway(
    override val windowId: Int,
    override val numericPageId: Int,
) : SkylinePageCommandGateway {

    private val lib get() = TinySkylineNative.lib

    override fun setFeatureFlags(json: String) {
        val bytes = TinySkylineNative.utf8(json)
        lib.tiny_skyline_page_set_feature_flags_json(windowId, numericPageId, bytes, bytes.size.toLong())
    }

    override fun clearStyleSheets() {
        lib.tiny_skyline_page_clear_style_sheets(windowId, numericPageId)
    }

    override fun appendBincodeStylesheet(path: String, data: ByteArray, scopeId: Int) {
        val pathBytes = TinySkylineNative.utf8(path)
        lib.tiny_skyline_page_append_bincode_stylesheet(
            windowId,
            numericPageId,
            pathBytes,
            pathBytes.size.toLong(),
            data,
            data.size.toLong(),
            scopeId,
        )
    }

    override fun appendSourceStylesheet(path: String, content: String, scopeId: Int) {
        val pathBytes = TinySkylineNative.utf8(path)
        val contentBytes = TinySkylineNative.utf8(content)
        lib.tiny_skyline_page_append_source_stylesheet(
            windowId,
            numericPageId,
            pathBytes,
            pathBytes.size.toLong(),
            contentBytes,
            contentBytes.size.toLong(),
            scopeId,
        )
    }

    override fun setViewport(width: Float, height: Float, scale: Float) {
        lib.tiny_skyline_page_set_viewport(windowId, numericPageId, width, height, scale)
    }

    override fun applyOpsBinary(data: ByteArray) {
        if (data.isEmpty()) return
        lib.tiny_skyline_page_apply_ops_binary(windowId, numericPageId, data, data.size.toLong())
    }

    override fun enqueueRenderOps(data: ByteArray) {
        if (data.isEmpty()) return
        lib.tiny_skyline_page_enqueue_render_ops(windowId, numericPageId, data, data.size.toLong())
    }

    override fun playAnimation(json: String) {
        val bytes = TinySkylineNative.utf8(json)
        lib.tiny_skyline_page_play_animation_json(windowId, numericPageId, bytes, bytes.size.toLong())
    }

    override fun clearAnimation(json: String) {
        val bytes = TinySkylineNative.utf8(json)
        lib.tiny_skyline_page_clear_animation_json(windowId, numericPageId, bytes, bytes.size.toLong())
    }

    override fun setTextureId(nodeId: String, textureId: Long) {
        val bytes = TinySkylineNative.utf8(nodeId)
        lib.tiny_skyline_page_set_texture_id(windowId, numericPageId, bytes, bytes.size.toLong(), textureId)
    }

    override fun setInputFocused(numericNodeId: Int) {
        lib.tiny_skyline_page_set_input_focused(windowId, numericPageId, numericNodeId)
    }

    override fun setHoverActive(nodeId: String, active: Boolean) {
        val bytes = TinySkylineNative.utf8(nodeId)
        lib.tiny_skyline_page_set_hover_active(
            windowId,
            numericPageId,
            bytes,
            bytes.size.toLong(),
            if (active) 1.toByte() else 0.toByte(),
        )
    }

    override fun hoverConfig(nodeId: String): JSONObject? {
        val bytes = TinySkylineNative.utf8(nodeId)
        val raw = TinySkylineNative.readOwnedRustString { outPtr, outLen ->
            lib.tiny_skyline_page_hover_config_json(windowId, numericPageId, bytes, bytes.size.toLong(), outPtr, outLen)
        } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    override fun hitTest(x: Double, y: Double): JSONObject? {
        val raw = TinySkylineNative.readOwnedRustString { outPtr, outLen ->
            lib.tiny_skyline_page_hit_test_json(windowId, numericPageId, x.toFloat(), y.toFloat(), outPtr, outLen)
        } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    override fun measure(ids: List<String>): JSONObject {
        val idsBytes = TinySkylineNative.utf8(JSONArray(ids).toString())
        val raw = TinySkylineNative.readOwnedRustString { outPtr, outLen ->
            lib.tiny_skyline_page_measure_json(windowId, numericPageId, idsBytes, idsBytes.size.toLong(), outPtr, outLen)
        } ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    override fun inspectTree(): Any? {
        val raw = TinySkylineNative.readOwnedRustString { outPtr, outLen ->
            lib.tiny_skyline_page_inspect_tree_json(windowId, numericPageId, outPtr, outLen)
        } ?: return null
        if (raw == "null") return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    override fun nodeStringId(numericNodeId: Int): String? {
        if (numericNodeId == 0) return null
        return TinySkylineNative.readOwnedRustString { outPtr, outLen ->
            lib.tiny_skyline_page_node_string_id(windowId, numericPageId, numericNodeId, outPtr, outLen)
        }
    }
}
