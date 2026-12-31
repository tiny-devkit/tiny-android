package com.tinydevkit.tinykit.skyline

import android.util.Log
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Translates `TINY_SKYLINE_EVT_*` events arriving from Flutter `dart:ffi` into
 * touch/gesture actions, navigate-back requests, or Bridge v1 tree events.
 */
class SkylineNativeEventTranslator(
    private val pageId: String,
    private val gateway: SkylinePageCommandGateway,
    private val codec: SkylineBridgeCodec,
    private val touchController: SkylineTouchGestureController,
) {
    companion object {
        private const val TAG = "TinySkylineEvt"
    }

    var onRequestNavigateBack: (() -> Unit)? = null
    var onPageScroll: ((Double) -> Unit)? = null

    fun translate(
        windowId: Int,
        numericNodeId: Int,
        eventKind: Int,
        payloadBytes: ByteArray,
    ) {
        when (eventKind) {
            TinySkylineNative.EVT_ENGINE_READY -> {
                Log.d(TAG, "skyline flutter dart:ffi engine ready page=$pageId window=$windowId")
                return
            }
            TinySkylineNative.EVT_NAVIGATE_BACK -> {
                onRequestNavigateBack?.invoke()
                return
            }
            TinySkylineNative.EVT_SLIVER_MOUNT, TinySkylineNative.EVT_SLIVER_UNMOUNT -> {
                if (payloadBytes.size >= 4) {
                    val nodeStr = gateway.nodeStringId(numericNodeId) ?: return
                    val index = ByteBuffer.wrap(payloadBytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val evtName = if (eventKind == TinySkylineNative.EVT_SLIVER_MOUNT) {
                        "slivermount"
                    } else {
                        "sliverunmount"
                    }
                    codec.emitTreeEvent(evtName, nodeStr, JSONObject().put("index", index))
                }
                return
            }
        }

        val jsonObj = if (payloadBytes.isEmpty()) {
            JSONObject()
        } else {
            runCatching {
                JSONObject(String(payloadBytes, StandardCharsets.UTF_8))
            }.getOrElse { JSONObject() }
        }

        when (eventKind) {
            TinySkylineNative.EVT_POINTER_DOWN -> touchController.handleTouchBegan(
                x = jsonObj.optDouble("x", 0.0),
                y = jsonObj.optDouble("y", 0.0),
                touchId = jsonObj.optInt("id", 1),
            )
            TinySkylineNative.EVT_POINTER_MOVE -> touchController.handleTouchMoved(
                x = jsonObj.optDouble("x", 0.0),
                y = jsonObj.optDouble("y", 0.0),
                touchId = jsonObj.optInt("id", 1),
                scale = jsonObj.optDouble("scale", 1.0),
                pointers = jsonObj.optInt("pointers", 1),
            )
            TinySkylineNative.EVT_POINTER_UP -> touchController.handleTouchEnded(
                x = jsonObj.optDouble("x", 0.0),
                y = jsonObj.optDouble("y", 0.0),
                touchId = jsonObj.optInt("id", 1),
                doubleTap = jsonObj.optBoolean("doubleTap", false),
            )
            TinySkylineNative.EVT_POINTER_CANCEL -> touchController.handleTouchCancelled(
                x = jsonObj.optDouble("x", 0.0),
                y = jsonObj.optDouble("y", 0.0),
                touchId = jsonObj.optInt("id", 1),
            )
            TinySkylineNative.EVT_SCROLL -> {
                val id = jsonObj.optString("id")
                if (id.isNotEmpty()) {
                    codec.emitTreeEvent(
                        "scroll",
                        id,
                        JSONObject().apply {
                            put("scrollLeft", jsonObj.optDouble("scrollLeft", 0.0))
                            put("scrollTop", jsonObj.optDouble("scrollTop", 0.0))
                            put("scrollWidth", jsonObj.optDouble("scrollWidth", 0.0))
                            put("scrollHeight", jsonObj.optDouble("scrollHeight", 0.0))
                            put("deltaX", jsonObj.optDouble("deltaX", 0.0))
                            put("deltaY", jsonObj.optDouble("deltaY", 0.0))
                        },
                    )
                    if (jsonObj.optBoolean("hitUpper", false)) {
                        codec.emitTreeEvent(
                            "scrolltoupper",
                            id,
                            JSONObject().put("direction", jsonObj.optString("upperDirection", "top")),
                        )
                    }
                    if (jsonObj.optBoolean("hitLower", false)) {
                        codec.emitTreeEvent(
                            "scrolltolower",
                            id,
                            JSONObject().put("direction", jsonObj.optString("lowerDirection", "bottom")),
                        )
                    }
                }
            }
            TinySkylineNative.EVT_INPUT_CHANGE -> {
                val nodeStr = gateway.nodeStringId(numericNodeId) ?: return
                val value = jsonObj.optString("value", "")
                codec.emitTreeEvent("input", nodeStr, JSONObject().put("value", value).put("cursor", value.length))
                val lineCount = maxOf(1, value.split('\n').size)
                val lineH = 22 * lineCount
                codec.emitTreeEvent(
                    "linechange",
                    nodeStr,
                    JSONObject().put("height", lineH).put("heightRpx", lineH * 2).put("lineCount", lineCount),
                )
            }
            TinySkylineNative.EVT_INPUT_CONFIRM -> emitSimple(
                numericNodeId,
                "confirm",
                JSONObject().put("value", jsonObj.optString("value", "")),
            )
            TinySkylineNative.EVT_INPUT_FOCUS -> emitSimple(
                numericNodeId,
                "focus",
                JSONObject().put("value", jsonObj.optString("value", "")),
            )
            TinySkylineNative.EVT_INPUT_BLUR -> emitSimple(
                numericNodeId,
                "blur",
                JSONObject().put("value", jsonObj.optString("value", "")),
            )
            TinySkylineNative.EVT_IMAGE_LOAD -> emitSimple(
                numericNodeId,
                "load",
                JSONObject().put("width", jsonObj.optDouble("width", 0.0))
                    .put("height", jsonObj.optDouble("height", 0.0)),
            )
            TinySkylineNative.EVT_IMAGE_ERROR -> emitSimple(
                numericNodeId,
                "error",
                JSONObject().put("errMsg", jsonObj.optString("errMsg", "load failed")),
            )
            TinySkylineNative.EVT_SWIPER_CHANGE -> {
                val nodeStr = gateway.nodeStringId(numericNodeId) ?: return
                val detail = JSONObject().apply {
                    put("current", jsonObj.optInt("current", 0))
                    put("currentItemId", "")
                    put("source", jsonObj.optString("source", "touch"))
                }
                codec.emitTreeEvent("change", nodeStr, detail)
                codec.emitTreeEvent("animationfinish", nodeStr, detail)
            }
            TinySkylineNative.EVT_SHEET_SIZE_CHANGE -> emitSimple(
                numericNodeId,
                "sizeupdate",
                JSONObject().put("size", jsonObj.optDouble("size", 0.5)),
            )
            TinySkylineNative.EVT_REFRESHER_PULLING -> emitSimple(
                numericNodeId,
                "refresherpulling",
                JSONObject().put("dy", jsonObj.optDouble("dy", 0.0)),
            )
            TinySkylineNative.EVT_REFRESHER_REFRESH -> emitSimple(
                numericNodeId,
                "refresherrefresh",
                JSONObject().put("dy", jsonObj.optDouble("dy", 0.0)),
            )
            TinySkylineNative.EVT_REFRESHER_RESTORE -> emitSimple(
                numericNodeId,
                "refresherrestore",
                JSONObject().put("dy", jsonObj.optDouble("dy", 0.0)),
            )
            TinySkylineNative.EVT_REFRESHER_ABORT -> emitSimple(
                numericNodeId,
                "refresherabort",
                JSONObject().put("dy", jsonObj.optDouble("dy", 0.0)),
            )
            TinySkylineNative.EVT_SCROLL_START -> emitScrollLifecycle(numericNodeId, "scrollstart", jsonObj)
            TinySkylineNative.EVT_SCROLL_END -> emitScrollLifecycle(numericNodeId, "scrollend", jsonObj)
            TinySkylineNative.EVT_DRAG_START -> emitScrollLifecycle(numericNodeId, "dragstart", jsonObj)
            TinySkylineNative.EVT_DRAGGING -> emitSimple(
                numericNodeId,
                "dragging",
                JSONObject().apply {
                    put("scrollLeft", jsonObj.optDouble("scrollLeft", 0.0))
                    put("scrollTop", jsonObj.optDouble("scrollTop", 0.0))
                    put("deltaX", jsonObj.optDouble("deltaX", 0.0))
                    put("deltaY", jsonObj.optDouble("deltaY", 0.0))
                },
            )
            TinySkylineNative.EVT_DRAG_END -> emitScrollLifecycle(numericNodeId, "dragend", jsonObj)
            TinySkylineNative.EVT_SNAPSHOT_READY -> emitSimple(
                numericNodeId,
                "snapshotready",
                JSONObject().put("requestId", jsonObj.optLong("requestId", 0L))
                    .put("pngBase64", jsonObj.optString("pngBase64", "")),
            )
            TinySkylineNative.EVT_PAGE_SCROLL -> {
                val scrollTop = jsonObj.optDouble("scrollTop", 0.0)
                val scrollLeft = jsonObj.optDouble("scrollLeft", 0.0)
                onPageScroll?.invoke(scrollTop)
                codec.emitPageEvent(
                    "scroll",
                    JSONObject().put("scrollTop", scrollTop).put("scrollLeft", scrollLeft),
                )
            }
            TinySkylineNative.EVT_PAGE_REACH_BOTTOM -> codec.emitPageEvent(
                "reachBottom",
                JSONObject()
                    .put("scrollTop", jsonObj.optDouble("scrollTop", 0.0))
                    .put("scrollHeight", jsonObj.optDouble("scrollHeight", 0.0)),
            )
            TinySkylineNative.EVT_PAGE_PULL_DOWN_REFRESH -> codec.emitPageEvent(
                "pullDownRefresh",
                JSONObject().put("distance", jsonObj.optDouble("dy", 0.0)),
            )
            TinySkylineNative.EVT_PAGE_SCROLL_DONE -> Unit
        }
    }

    private fun emitSimple(numericNodeId: Int, name: String, detail: JSONObject) {
        val nodeStr = gateway.nodeStringId(numericNodeId) ?: return
        codec.emitTreeEvent(name, nodeStr, detail)
    }

    private fun emitScrollLifecycle(numericNodeId: Int, name: String, jsonObj: JSONObject) {
        emitSimple(
            numericNodeId,
            name,
            JSONObject()
                .put("scrollLeft", jsonObj.optDouble("scrollLeft", 0.0))
                .put("scrollTop", jsonObj.optDouble("scrollTop", 0.0)),
        )
    }
}
