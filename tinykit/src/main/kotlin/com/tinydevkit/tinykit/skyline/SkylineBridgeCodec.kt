package com.tinydevkit.tinykit.skyline

import org.json.JSONArray
import org.json.JSONObject

/**
 * Encodes outgoing Tiny Bridge v1 frames for one Skyline page.
 * Mirrors iOS `SkylineBridgeCodec.swift`.
 */
class SkylineBridgeCodec(val pageId: String) {
    var onFrame: ((String) -> Unit)? = null
    private var messageCounter = 0

    fun sendMessage(
        kind: String,
        domain: String,
        method: String,
        payload: JSONObject,
        replyTo: String? = null,
    ) {
        messageCounter += 1
        val message = JSONObject().apply {
            put("protocolVersion", 1)
            put("messageId", "sky-$pageId-$messageCounter")
            put("kind", kind)
            put("domain", domain)
            put("method", method)
            put("source", "render")
            put("target", "host")
            put("pageId", pageId)
            put("payload", payload)
            put("timestamp", System.currentTimeMillis())
            if (replyTo != null) put("replyTo", replyTo)
        }
        val frame = JSONObject().apply {
            put("protocolVersion", 1)
            put("messages", JSONArray().put(message))
        }
        onFrame?.invoke(frame.toString())
    }

    fun sendReply(replyTo: String, domain: String, method: String, result: Any) {
        sendMessage(
            kind = "reply",
            domain = domain,
            method = method,
            payload = JSONObject().apply {
                put("ok", true)
                put("result", result)
            },
            replyTo = replyTo,
        )
    }

    fun acknowledgeTokens(tokens: List<String>) {
        if (tokens.isEmpty()) return
        sendMessage(
            kind = "event",
            domain = "tree",
            method = "ack",
            payload = JSONObject().apply {
                put("pageId", pageId)
                put("tokens", JSONArray(tokens))
            },
        )
    }

    fun emitTreeEvent(name: String, nodeId: String, detail: JSONObject) {
        sendMessage(
            kind = "event",
            domain = "tree",
            method = "event",
            payload = JSONObject().apply {
                put("id", nodeId)
                put("targetId", nodeId)
                put("name", name)
                put("pageId", pageId)
                put("detail", detail)
            },
        )
    }

    fun emitPageEvent(method: String, payload: JSONObject) {
        sendMessage(
            kind = "event",
            domain = "page",
            method = method,
            payload = payload,
        )
    }

    fun emitPointerEvent(name: String, hit: JSONObject, x: Double, y: Double, touchId: Int) {
        val targetId = hit.optString("targetId")
        if (targetId.isEmpty()) return
        val rect = hit.optJSONObject("rect") ?: JSONObject()
        val touchPoint = JSONObject().apply {
            put("identifier", touchId)
            put("pageX", x)
            put("pageY", y)
            put("clientX", x)
            put("clientY", y)
            put("x", x)
            put("y", y)
        }
        val geometry = JSONObject().apply {
            put("viewId", targetId)
            put("id", hit.optString("domId", ""))
            put("offsetLeft", rect.optDouble("left", 0.0))
            put("offsetTop", rect.optDouble("top", 0.0))
            put("offsetWidth", rect.optDouble("width", 0.0))
            put("offsetHeight", rect.optDouble("height", 0.0))
        }
        val isEnd = name == "touchend" || name == "touchcancel"
        sendMessage(
            kind = "event",
            domain = "tree",
            method = "event",
            payload = JSONObject().apply {
                put("id", targetId)
                put("targetId", targetId)
                put("name", name)
                put("pageId", pageId)
                put("detail", JSONObject().put("x", x).put("y", y))
                put("touches", if (isEnd) JSONArray() else JSONArray().put(touchPoint))
                put("changedTouches", JSONArray().put(touchPoint))
                put("target", geometry)
                put("currentTarget", geometry)
            },
        )
    }

    fun emitGestureEvent(
        nodeId: String,
        state: Int,
        x: Double,
        y: Double,
        startX: Double,
        startY: Double,
        deltaX: Double,
        deltaY: Double,
        velocityX: Double,
        velocityY: Double,
        tag: String,
        scale: Double = 1.0,
        pointers: Int = 1,
    ) {
        emitTreeEvent(
            name = "ongesture",
            nodeId = nodeId,
            detail = JSONObject().apply {
                put("state", state)
                put("absoluteX", x)
                put("absoluteY", y)
                put("translationX", x - startX)
                put("translationY", y - startY)
                put("deltaX", deltaX)
                put("deltaY", deltaY)
                put("velocityX", velocityX)
                put("velocityY", velocityY)
                put("scale", scale)
                put("focalX", x)
                put("focalY", y)
                put("numberOfPointers", pointers)
                put("tag", tag)
            },
        )
    }
}
