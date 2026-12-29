package com.tinydevkit.tinykit.rendering

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.tinydevkit.tinykit.TinyAssetProvider
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLDecoder

/**
 * One native WebView render surface: a standalone `android.webkit.WebView` for a single page.
 *
 * Mirrors iOS `NativeRenderSurface.swift`:
 * - Serves `https://tinyapp.local/www/...` and `https://tinyapp.local/apps/<id>/...` via `shouldInterceptRequest`.
 * - Transfers Bridge v1 JSON frames via `@JavascriptInterface` (`TinyAndroidRender.postMessage`)
 *   and `evaluateJavascript("window.__tinyRenderReceive(...)")`.
 */
@SuppressLint("SetJavaScriptEnabled")
class WebViewRenderSurface(
    context: Context,
    override val pageId: String,
    private val appId: String,
    private val assetProvider: TinyAssetProvider,
) : TinyRenderSurface {

    companion object {
        private const val TAG = "TinyWebView"
        private const val HOST = "tinyapp.local"
    }

    override val rendererKind: String = "webview"
    override val view: FrameLayout = FrameLayout(context).apply {
        setBackgroundColor(Color.WHITE)
    }

    override var onReady: (() -> Unit)? = null
    override var onFrame: ((String) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onRequestNavigateBack: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val webView: WebView
    private var ready = false
    private var destroyed = false
    private val pendingFrames = ArrayDeque<String>()
    private val pendingHostEvents = ArrayDeque<String>()

    init {
        val wv = WebView(context).apply {
            setBackgroundColor(Color.WHITE)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            addJavascriptInterface(RenderBridge(), "TinyAndroidRender")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    val text = "[page=$pageId] ${msg.message()} (${msg.sourceId()}:${msg.lineNumber()})"
                    when (msg.messageLevel()) {
                        ConsoleMessage.MessageLevel.ERROR -> Log.e(TAG, text)
                        ConsoleMessage.MessageLevel.WARNING -> Log.w(TAG, text)
                        else -> Log.d(TAG, text)
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    val uri = request.url ?: return null
                    if (uri.host != HOST) return null
                    return interceptLocalAsset(uri)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (request.isForMainFrame && !destroyed) {
                        onError?.invoke("WebView render load failed: ${error.description}")
                    }
                }
            }
        }
        webView = wv
        view.addView(
            wv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val url = Uri.Builder()
            .scheme("https")
            .authority(HOST)
            .path("/www/render.html")
            .appendQueryParameter("app", appId)
            .appendQueryParameter("pageId", pageId)
            .build()
            .toString()
        Log.d(TAG, "load $url")
        wv.loadUrl(url)
    }

    override fun receive(frame: String) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            if (!ready) {
                pendingFrames.addLast(frame)
                return@post
            }
            val quoted = JSONObject.quote(frame)
            webView.evaluateJavascript(
                "window.__tinyRenderReceive && window.__tinyRenderReceive($quoted);",
                null,
            )
        }
    }

    override fun receiveCanvas(payload: String) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            val quoted = JSONObject.quote(payload)
            webView.evaluateJavascript(
                "window.__tinyNativeCanvasCommand && window.__tinyNativeCanvasCommand($quoted);",
                null,
            )
        }
    }

    override fun sendHostEvent(name: String, payload: JSONObject) {
        if (destroyed) return
        val eventJson = JSONObject().apply {
            put("name", name)
            put("payload", payload)
        }.toString()
        mainHandler.post {
            if (destroyed) return@post
            if (!ready) {
                pendingHostEvents.addLast(eventJson)
                return@post
            }
            deliverHostEvent(eventJson)
        }
    }

    override fun setVisible(visible: Boolean) {
        mainHandler.post {
            if (destroyed) return@post
            view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            view.alpha = if (visible) 1f else 0f
            if (visible) {
                webView.onResume()
            } else {
                webView.onPause()
            }
        }
    }

    override fun dismissKeyboard() {
        mainHandler.post {
            if (destroyed) return@post
            webView.clearFocus()
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(webView.windowToken, 0)
        }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        ready = false
        pendingFrames.clear()
        pendingHostEvents.clear()
        onReady = null
        onFrame = null
        onError = null
        onRequestNavigateBack = null
        mainHandler.post {
            webView.removeJavascriptInterface("TinyAndroidRender")
            webView.stopLoading()
            webView.loadUrl("about:blank")
            view.removeAllViews()
            webView.destroy()
        }
    }

    private fun deliverHostEvent(eventJson: String) {
        val quoted = JSONObject.quote(eventJson)
        webView.evaluateJavascript(
            "window.__tinyRenderHostEvent && window.__tinyRenderHostEvent($quoted);",
            null,
        )
    }

    private fun interceptLocalAsset(uri: Uri): WebResourceResponse {
        val rawPath = (uri.encodedPath ?: "").trimStart('/')
        val decodedPath = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
        val stream = when {
            decodedPath.startsWith("www/") -> assetProvider.openRuntimeStream(decodedPath)
            decodedPath.startsWith("apps/") -> {
                val remainder = decodedPath.removePrefix("apps/")
                val slash = remainder.indexOf('/')
                if (slash > 0) {
                    val targetAppId = remainder.substring(0, slash)
                    val rel = remainder.substring(slash + 1)
                    assetProvider.openAppStream(targetAppId, rel)
                } else {
                    null
                }
            }
            else -> null
        }

        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store",
        )
        if (stream == null) {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                headers,
                ByteArrayInputStream(ByteArray(0)),
            )
        }
        val mime = guessMimeType(decodedPath)
        val encoding = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg")) {
            "utf-8"
        } else {
            null
        }
        return WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
    }

    private fun guessMimeType(path: String): String {
        return when (path.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            else -> "application/octet-stream"
        }
    }

    private inner class RenderBridge {
        @JavascriptInterface
        fun postMessage(rawJson: String) {
            if (destroyed) return
            mainHandler.post {
                if (destroyed) return@post
                val msg = runCatching { JSONObject(rawJson) }.getOrNull() ?: return@post
                when (msg.optString("type")) {
                    "ready" -> {
                        ready = true
                        while (pendingFrames.isNotEmpty()) {
                            receive(pendingFrames.removeFirst())
                        }
                        while (pendingHostEvents.isNotEmpty()) {
                            deliverHostEvent(pendingHostEvents.removeFirst())
                        }
                        onReady?.invoke()
                    }
                    "frame" -> {
                        val frame = msg.optString("frame")
                        if (frame.isNotEmpty()) onFrame?.invoke(frame)
                    }
                    "error" -> {
                        onError?.invoke(msg.optString("message", "WebView render error"))
                    }
                }
            }
        }
    }
}
