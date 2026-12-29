package com.tinydevkit.tinykit.explorer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.tinydevkit.tinykit.AppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Parsed `tiny://e/<host:port>[/<appId>]`, `tiny://explorer?manifest=...&ws=...`,
 * or `http(s)://<host:port>` deep link scanned from `tiny dev --lan`.
 * Mirrors iOS `ExplorerTarget` in `RemoteProgramLoader.swift`.
 */
data class ExplorerTarget(
    val manifestUrl: String,
    val webSocketUrl: String?,
) {
    val hostDisplay: String
        get() {
            val uri = runCatching { Uri.parse(manifestUrl) }.getOrNull() ?: return manifestUrl
            val host = uri.host ?: return manifestUrl
            val port = uri.port
            return if (port > 0) "$host:$port" else host
        }

    companion object {
        fun parse(raw: String): ExplorerTarget? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            // 1. Compact QR format: `tiny://e/192.168.1.5:5189` or `tiny://e/192.168.1.5:5189/local`
            if (trimmed.startsWith("tiny://e/", ignoreCase = true)) {
                val remainder = trimmed.substring("tiny://e/".length).trimStart('/')
                val parts = remainder.split('/').filter { it.isNotEmpty() }
                val hostPort = parts.firstOrNull() ?: return null
                val appId = parts.getOrNull(1)?.ifEmpty { null } ?: "local"
                return ExplorerTarget(
                    manifestUrl = "http://$hostPort/runtime/apps/$appId/generated/manifest.json",
                    webSocketUrl = "ws://$hostPort/__tiny_dev/ws",
                )
            }

            // 2. Explicit query format: `tiny://explorer?manifest=...&ws=...`
            if (trimmed.startsWith("tiny://explorer", ignoreCase = true)) {
                val query = trimmed.substringAfter('?', "")
                val params = parseQueryParams(query)
                val manifestStr = params["manifest"]?.takeIf { it.isNotEmpty() } ?: return null
                val wsStr = params["ws"]?.takeIf { it.isNotEmpty() }
                return ExplorerTarget(manifestUrl = manifestStr, webSocketUrl = wsStr)
            }

            // 3. Plain http(s) URL
            if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                val isHttps = trimmed.startsWith("https://", ignoreCase = true)
                val withoutTrailing = trimmed.trimEnd('/')
                val manifestUrl = if (withoutTrailing.endsWith("/manifest.json")) {
                    withoutTrailing
                } else {
                    "$withoutTrailing/runtime/apps/local/generated/manifest.json"
                }
                val schemePrefix = if (isHttps) "https://" else "http://"
                val authority = withoutTrailing.removePrefix(schemePrefix).substringBefore('/')
                val wsScheme = if (isHttps) "wss" else "ws"
                val wsUrl = if (authority.isNotEmpty()) "$wsScheme://$authority/__tiny_dev/ws" else null
                return ExplorerTarget(manifestUrl = manifestUrl, webSocketUrl = wsUrl)
            }

            // 4. Bare host:port convenience (e.g. `192.168.1.5:5189`)
            if (Regex("""^[0-9a-zA-Z.\-]+:\d+$""").matches(trimmed)) {
                return ExplorerTarget(
                    manifestUrl = "http://$trimmed/runtime/apps/local/generated/manifest.json",
                    webSocketUrl = "ws://$trimmed/__tiny_dev/ws",
                )
            }

            return null
        }

        private fun parseQueryParams(query: String): Map<String, String> {
            if (query.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val key = if (eq >= 0) part.substring(0, eq) else part
                val value = if (eq >= 0) part.substring(eq + 1) else ""
                out[java.net.URLDecoder.decode(key, "UTF-8")] =
                    java.net.URLDecoder.decode(value, "UTF-8")
            }
            return out
        }
    }
}

/**
 * Downloads compiled artifacts from `tiny dev --lan` into `cacheDir/TinyExplorer/`
 * and synthesizes the `apps/<id>/app-data.json` layout expected by `TinyProgram`.
 * Mirrors iOS `RemoteProgramLoader.swift`.
 */
class RemoteProgramLoader(
    private val context: Context,
) {
    data class LoadedBundle(
        val app: AppInfo,
        val appRoot: File,
        val target: ExplorerTarget,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null

    var onHmrUpdate: ((JSONObject) -> Unit)? = null
    var onReloadRequested: (() -> Unit)? = null

    suspend fun load(rawUrl: String): LoadedBundle = withContext(Dispatchers.IO) {
        val target = ExplorerTarget.parse(rawUrl)
            ?: throw IllegalArgumentException("无效的 Tiny Explorer 链接：$rawUrl")

        val manifestBytes = fetchBytes(target.manifestUrl)
        val manifestText = manifestBytes.toString(Charsets.UTF_8)
        val manifest = runCatching { JSONObject(manifestText) }.getOrNull()
            ?: throw IllegalStateException("远程 manifest.json 解析失败")

        val baseUrl = target.manifestUrl.substringBeforeLast('/') + "/"
        val hashHex = sha256Hex(manifestBytes).take(16)
        val appId = "explorer-$hashHex"

        val cacheRoot = File(context.cacheDir, "TinyExplorer/$appId")
        val appDir = File(cacheRoot, "apps/$appId")
        appDir.mkdirs()

        val entries = manifest.optJSONObject("entries") ?: JSONObject()
        val servicePath = entries.optString("serviceBundle").ifEmpty {
            entries.optString("service").ifEmpty { "service.js" }
        }
        val templatesPath = entries.optString("templates").ifEmpty { "templates.js" }

        val serviceBytes = fetchBytes(resolveUrl(baseUrl, servicePath))
        val templatesBytes = fetchBytes(resolveUrl(baseUrl, templatesPath))
        val serviceSource = serviceBytes.toString(Charsets.UTF_8)
        val templatesSource = templatesBytes.toString(Charsets.UTF_8)

        writeFile(File(appDir, "assets/templates.js"), templatesBytes)

        val stylesMap = JSONObject()
        val styleArtifacts = manifest.optJSONArray("styles") ?: JSONArray()
        for (i in 0 until styleArtifacts.length()) {
            val style = styleArtifacts.optJSONObject(i) ?: continue
            for (key in listOf("outputPath", "lowPriorityPath", "rawOutputPath")) {
                val relPath = style.optString(key)
                if (relPath.isNotEmpty() && !stylesMap.has(relPath)) {
                    runCatching { fetchBytes(resolveUrl(baseUrl, relPath)) }.getOrNull()?.let { bytes ->
                        stylesMap.put(relPath, bytes.toString(Charsets.UTF_8))
                    }
                }
            }
            val binPath = style.optString("bincodeOutputPath")
            if (binPath.isNotEmpty()) {
                runCatching { fetchBytes(resolveUrl(baseUrl, binPath)) }.getOrNull()?.let { bytes ->
                    writeFile(File(appDir, binPath), bytes)
                    writeFile(File(appDir, "assets/$binPath"), bytes)
                }
            }
        }

        val assets = manifest.optJSONArray("assets") ?: JSONArray()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val relPath = asset.optString("path").ifEmpty { asset.optString("outputPath") }
            if (relPath.isNotEmpty()) {
                runCatching { fetchBytes(resolveUrl(baseUrl, relPath)) }.getOrNull()?.let { bytes ->
                    writeFile(File(appDir, "assets/$relPath"), bytes)
                }
            }
        }

        val pages = manifest.optJSONArray("pages") ?: JSONArray()
        var firstPage = ""
        for (i in 0 until pages.length()) {
            val page = pages.optJSONObject(i) ?: continue
            if (page.optString("bodyType") != "component") {
                firstPage = page.optString("path")
                break
            }
        }
        if (firstPage.isEmpty() && pages.length() > 0) {
            firstPage = pages.optJSONObject(0)?.optString("path").orEmpty()
        }

        val title = manifest
            .optJSONObject("app")
            ?.optJSONObject("configuration")
            ?.optJSONObject("effective")
            ?.optJSONObject("window")
            ?.optString("navigationBarTitleText")
            ?.ifEmpty { null }
            ?: "Tiny Explorer"

        val appData = JSONObject().apply {
            put("appId", appId)
            put("label", title)
            put("manifest", manifest)
            put("templatesSource", templatesSource)
            put("serviceSource", serviceSource)
            put("subPackageSources", JSONObject())
            put("styles", stylesMap)
            put("assetsBase", "https://tinyapp.local/apps/$appId/assets/")
        }
        writeFile(File(appDir, "app-data.json"), appData.toString().toByteArray(Charsets.UTF_8))

        val meta = JSONObject().apply {
            put("id", appId)
            put("label", title)
            put("title", title)
            put("pages", pages.length())
            put("firstPage", firstPage)
            put("manifest", manifest)
        }
        writeFile(File(appDir, "meta.json"), meta.toString().toByteArray(Charsets.UTF_8))

        val appInfo = AppInfo(
            id = appId,
            label = title,
            title = title,
            pages = pages.length(),
            firstPage = firstPage,
        )

        target.webSocketUrl?.let { wsUrl ->
            mainHandler.post { connectWebSocket(wsUrl) }
        }

        LoadedBundle(app = appInfo, appRoot = cacheRoot, target = target)
    }

    fun sendTraceExport(traceJson: String): Boolean {
        val ws = webSocket ?: return false
        val traceObj = runCatching { JSONObject(traceJson) }.getOrNull() ?: return false
        val envelope = JSONObject().apply {
            put("type", "traceExport")
            put("trace", traceObj)
        }
        return ws.send(envelope.toString())
    }

    fun disconnect() {
        webSocket?.close(1000, "closed")
        webSocket = null
    }

    private fun connectWebSocket(wsUrl: String) {
        disconnect()
        val req = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"hello","client":"tiny-explorer-android"}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (json.optString("type")) {
                        "hmr" -> {
                            val update = json.optJSONObject("update") ?: return
                            mainHandler.post { onHmrUpdate?.invoke(update) }
                        }
                        "reload" -> {
                            mainHandler.post { onReloadRequested?.invoke() }
                        }
                    }
                }
            },
        )
    }

    private fun fetchBytes(url: String): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} (${url.substringAfterLast('/')})")
            }
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun resolveUrl(baseUrl: String, relativePath: String): String {
        val clean = relativePath.trimStart('/')
        return baseUrl + clean
    }

    private fun writeFile(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        dest.writeBytes(bytes)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
