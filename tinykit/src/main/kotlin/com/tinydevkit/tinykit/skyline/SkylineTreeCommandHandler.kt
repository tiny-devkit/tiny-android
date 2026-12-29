package com.tinydevkit.tinykit.skyline

import com.tinydevkit.tinykit.service.TinyBase64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dispatches incoming Tiny Bridge v1 control/event messages (`runtime.*`, `tree.*`)
 * onto a `SkylinePageCommandGateway` and emits replies/acks via `SkylineBridgeCodec`.
 */
class SkylineTreeCommandHandler(
    private val pageId: String,
    private val gateway: SkylinePageCommandGateway,
    private val codec: SkylineBridgeCodec,
    private val bincodeLoader: (bincodePath: String) -> ByteArray?,
    private val viewportProvider: () -> Triple<Float, Float, Float>,
) {
    private var pagePath = ""

    fun receive(frame: String) {
        val parsed = runCatching { JSONObject(frame) }.getOrNull() ?: return
        val messages = parsed.optJSONArray("messages") ?: return
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            handleMessage(message)
        }
    }

    fun handleMessage(message: JSONObject) {
        val kind = message.optString("kind")
        val domain = message.optString("domain")
        val method = message.optString("method")
        val messageId = message.optString("messageId")
        val payload = message.optJSONObject("payload") ?: JSONObject()

        if (domain == "runtime" && method == "hello") {
            codec.sendMessage(
                kind = "control",
                domain = "runtime",
                method = "ready",
                payload = JSONObject().apply {
                    put("protocolVersion", 1)
                    put("role", "render")
                    put(
                        "capabilities",
                        JSONObject().put("role", "render").put("mode", "skyline"),
                    )
                },
            )
            return
        }

        if (domain == "runtime" && method == "bootstrap" && kind == "control") {
            val initial = payload.optString("initialPath")
            if (initial.isNotEmpty()) pagePath = initial
            codec.sendReply(
                replyTo = messageId,
                domain = domain,
                method = method,
                result = JSONObject().apply {
                    put("status", "ready")
                    put("currentPath", pagePath)
                    put("pageId", pageId)
                    put("components", JSONArray())
                },
            )
            return
        }

        if (domain == "tree") {
            when (method) {
                "flow" -> {
                    handleTreeFlow(payload)
                    return
                }
                "patch" -> {
                    handleTreePatch(payload)
                    return
                }
                "animate" -> {
                    gateway.playAnimation(payload.toString())
                    return
                }
                "clearAnimate" -> {
                    gateway.clearAnimation(payload.toString())
                    return
                }
                "measure" -> if (kind == "control") {
                    val idsArr = payload.optJSONArray("ids") ?: JSONArray()
                    val ids = buildList {
                        for (i in 0 until idsArr.length()) {
                            add(idsArr.optString(i))
                        }
                    }
                    codec.sendReply(messageId, domain, method, gateway.measure(ids))
                    return
                }
                "inspectTree" -> if (kind == "control") {
                    codec.sendReply(messageId, domain, method, gateway.inspectTree() ?: JSONObject.NULL)
                    return
                }
            }
        }

        if (kind == "control" && messageId.isNotEmpty()) {
            codec.sendReply(messageId, domain, method, JSONObject())
        }
    }

    private fun handleTreeFlow(payload: JSONObject) {
        val path = payload.optString("pagePath")
        if (path.isNotEmpty()) pagePath = path

        payload.opt("skylineOptions")?.let { opts ->
            if (opts != JSONObject.NULL) {
                gateway.setFeatureFlags(opts.toString())
            }
        }

        val sheets = payload.optJSONArray("skylineStyles")
        if (sheets != null && sheets.length() > 0) {
            gateway.clearStyleSheets()
            for (i in 0 until sheets.length()) {
                val sheet = sheets.optJSONObject(i) ?: continue
                val sheetPath = sheet.optString("path")
                val content = sheet.optString("content")
                val scope = sheet.optInt("scopeId", 0).coerceAtLeast(0)
                val bincodePath = sheet.optString("bincodeOutputPath").ifEmpty { "styles/$sheetPath.fpcssb" }
                val bincodeData = bincodeLoader(bincodePath)
                if (bincodeData != null && bincodeData.isNotEmpty()) {
                    gateway.appendBincodeStylesheet(sheetPath, bincodeData, scope)
                } else {
                    gateway.appendSourceStylesheet(sheetPath, content, scope)
                }
            }
        }

        val (vw, vh, scale) = viewportProvider()
        if (vw > 0f && vh > 0f) {
            gateway.setViewport(vw, vh, scale)
        }

        applyTsnoPayload(payload)

        codec.sendMessage(
            kind = "event",
            domain = "tree",
            method = "pageReady",
            payload = JSONObject().put("pageId", pageId),
        )
        codec.acknowledgeTokens(extractAckTokens(payload))
    }

    private fun handleTreePatch(payload: JSONObject) {
        applyTsnoPayload(payload)
        codec.acknowledgeTokens(extractAckTokens(payload))
    }

    private fun applyTsnoPayload(payload: JSONObject) {
        val b64List = payload.optJSONArray("_tsnoB64") ?: return
        val idx = payload.optInt("nodeOpsAttachment", -1)
        if (idx < 0 || idx >= b64List.length()) return
        val b64 = b64List.optString(idx)
        if (b64.isEmpty()) return
        val bytes = TinyBase64.decode(b64)
        if (bytes.isNotEmpty()) {
            gateway.applyOpsBinary(bytes)
        }
    }

    private fun extractAckTokens(payload: JSONObject): List<String> {
        val arr = payload.optJSONArray("ack") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val token = arr.optString(i)
                if (token.isNotEmpty()) add(token)
            }
        }
    }
}
