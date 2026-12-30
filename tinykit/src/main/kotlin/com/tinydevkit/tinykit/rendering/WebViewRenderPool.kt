package com.tinydevkit.tinykit.rendering

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tinydevkit.tinykit.TinyAssetProvider
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLDecoder

/**
 * Single-slot idle `WebView` prewarm pool for instant `navigateTo` page transitions.
 *
 * Preloads `https://tinyapp.local/www/render.html?prewarm=1` on main-thread idle so that
 * WebView construction, HTML parsing, 1.1 MB `render.js` evaluation, and built-in stylesheet
 * injection happen *before* the user taps to push a new page.
 *
 * Also serves hashed `/www/assets/` bundles with immutable `Cache-Control` + `WebSettings.LOAD_DEFAULT`
 * so Android WebView activates V8 bytecode code caching across pages.
 */
object WebViewRenderPool {
    private const val TAG = "TinyWebViewPool"
    internal const val HOST = "tinyapp.local"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleSlot: PooledWebView? = null
    private var warmUpScheduled = false

    internal interface Delegate {
        val pageId: String
        val assetProvider: TinyAssetProvider
        fun onMessage(rawJson: String)
        fun onMainFrameError(description: String)
    }

    internal class PooledWebView(
        val contextWrapper: MutableContextWrapper,
        val webView: WebView,
        initialAssetProvider: TinyAssetProvider,
    ) {
        @Volatile
        var delegate: Delegate? = null

        @Volatile
        var fallbackAssetProvider: TinyAssetProvider = initialAssetProvider

        @Volatile
        var prewarmed: Boolean = false

        @Volatile
        var onPrewarmedCallback: (() -> Unit)? = null

        fun notifyPrewarmed() {
            prewarmed = true
            val cb = onPrewarmedCallback
            onPrewarmedCallback = null
            cb?.invoke()
        }
    }

    /**
     * Schedule prewarming 1 idle WebView once the main thread has no pending frames/animations.
     */
    fun warmUp(context: Context, assetProvider: TinyAssetProvider) {
        val appContext = context.applicationContext
        mainHandler.post {
            if (idleSlot != null || warmUpScheduled) return@post
            warmUpScheduled = true
            Looper.myQueue().addIdleHandler {
                warmUpScheduled = false
                if (idleSlot == null) {
                    runCatching {
                        idleSlot = createPrewarmedWebView(appContext, assetProvider)
                    }.onFailure {
                        Log.w(TAG, "WebView prewarm failed: ${it.message}")
                    }
                }
                false
            }
        }
    }

    /**
     * Take the prewarmed WebView (if ready or in-flight) and rebind its context & asset provider,
     * then schedule an idle replenish for the next page transition.
     */
    internal fun acquire(context: Context, assetProvider: TinyAssetProvider): PooledWebView {
        val pooled = idleSlot
        idleSlot = null
        val acquired = if (pooled != null) {
            pooled.contextWrapper.baseContext = context
            pooled.fallbackAssetProvider = assetProvider
            Log.d(TAG, "acquired prewarmed WebView (prewarmed=${pooled.prewarmed})")
            pooled
        } else {
            Log.d(TAG, "pool empty; creating WebView on demand")
            createPrewarmedWebView(context, assetProvider)
        }
        // Replenish on next main-thread idle so we never steal frames from the active push animation
        warmUp(context, assetProvider)
        return acquired
    }

    fun clear() {
        mainHandler.post {
            val slot = idleSlot
            idleSlot = null
            slot?.let {
                it.delegate = null
                it.onPrewarmedCallback = null
                runCatching {
                    it.webView.removeJavascriptInterface("TinyAndroidRender")
                    it.webView.stopLoading()
                    it.webView.loadUrl("about:blank")
                    it.webView.destroy()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createPrewarmedWebView(
        context: Context,
        assetProvider: TinyAssetProvider,
    ): PooledWebView {
        val wrapper = MutableContextWrapper(context)
        var holderRef: PooledWebView? = null

        val wv = WebView(wrapper).apply {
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
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun postMessage(rawJson: String) {
                        val h = holderRef ?: return
                        mainHandler.post {
                            val d = h.delegate
                            if (d != null) {
                                d.onMessage(rawJson)
                            } else {
                                val msg = runCatching { JSONObject(rawJson) }.getOrNull()
                                if (msg?.optString("type") == "prewarmed") {
                                    h.notifyPrewarmed()
                                    Log.d(TAG, "idle WebView prewarmed and ready")
                                }
                            }
                        }
                    }
                },
                "TinyAndroidRender",
            )
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    val pageTag = holderRef?.delegate?.pageId ?: "prewarm"
                    val text = "[page=$pageTag] ${msg.message()} (${msg.sourceId()}:${msg.lineNumber()})"
                    when (msg.messageLevel()) {
                        ConsoleMessage.MessageLevel.ERROR -> Log.e("TinyWebView", text)
                        ConsoleMessage.MessageLevel.WARNING -> Log.w("TinyWebView", text)
                        else -> Log.d("TinyWebView", text)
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
                    if (uri.host != HOST && uri.scheme != "tinyapp") return null
                    val provider = holderRef?.delegate?.assetProvider
                        ?: holderRef?.fallbackAssetProvider
                        ?: assetProvider
                    return interceptLocalAsset(uri, provider)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (request.isForMainFrame) {
                        holderRef?.delegate?.onMainFrameError(error.description.toString())
                    }
                }
            }
        }

        val holder = PooledWebView(wrapper, wv, assetProvider)
        holderRef = holder

        val prewarmUrl = Uri.Builder()
            .scheme("https")
            .authority(HOST)
            .path("/www/render.html")
            .appendQueryParameter("prewarm", "1")
            .build()
            .toString()
        wv.loadUrl(prewarmUrl)
        return holder
    }

    internal fun interceptLocalAsset(uri: Uri, assetProvider: TinyAssetProvider): WebResourceResponse {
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

        // Content-hashed runtime bundles under www/assets/ are immutable -> enables V8 bytecode cache.
        val cacheControl = if (decodedPath.startsWith("www/assets/")) {
            "public, max-age=31536000, immutable"
        } else {
            "no-cache"
        }
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to cacheControl,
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
}
