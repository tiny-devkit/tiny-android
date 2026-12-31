package com.tinydevkit.tinykit.rendering

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.FrameLayout
import com.tinydevkit.tinykit.TinyAssetProvider
import org.json.JSONObject

/**
 * One native WebView render surface: a standalone `android.webkit.WebView` for a single page,
 * acquired from [WebViewRenderPool] to eliminate cold WebView creation and JS parsing during
 * page push transitions.
 */
class WebViewRenderSurface(
    context: Context,
    override val pageId: String,
    private val appId: String,
    override val assetProvider: TinyAssetProvider,
) : TinyRenderSurface, WebViewRenderPool.Delegate {

    companion object {
        private const val TAG = "TinyWebView"
    }

    override val rendererKind: String = "webview"
    private val refreshLayout: PullDownRefreshLayout = PullDownRefreshLayout(context)
    override val view: FrameLayout = refreshLayout

    override var onReady: (() -> Unit)? = null
    override var onFrame: ((String) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onRequestNavigateBack: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pooled: WebViewRenderPool.PooledWebView
    private val webView: WebView
    private var ready = false
    private var bindSent = false
    private var destroyed = false
    private var pullDownEventSeq = 0
    private val pendingFrames = ArrayDeque<String>()
    private val pendingHostEvents = ArrayDeque<String>()

    init {
        pooled = WebViewRenderPool.acquire(context, assetProvider)
        webView = pooled.webView
        pooled.delegate = this

        (webView.parent as? ViewGroup)?.removeView(webView)
        refreshLayout.attachWebView(webView)
        refreshLayout.onRefreshTriggered = {
            emitPullDownRefreshFrame()
        }

        if (pooled.prewarmed) {
            bindPageNow()
        } else {
            pooled.onPrewarmedCallback = {
                if (!destroyed) bindPageNow()
            }
        }
    }

    private fun bindPageNow() {
        if (destroyed || bindSent) return
        bindSent = true
        val quotedApp = JSONObject.quote(appId)
        val quotedPage = JSONObject.quote(pageId)
        Log.d(TAG, "bind prewarmed WebView app=$appId pageId=$pageId")
        webView.evaluateJavascript(
            "window.__tinyRenderBindPage && window.__tinyRenderBindPage($quotedApp, $quotedPage);",
            null,
        )
    }

    override fun onMessage(rawJson: String) {
        if (destroyed) return
        val msg = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "prewarmed" -> {
                pooled.prewarmed = true
                bindPageNow()
            }
            "ready" -> {
                ready = true
                while (pendingFrames.isNotEmpty()) {
                    deliverFrame(pendingFrames.removeFirst())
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

    override fun onMainFrameError(description: String) {
        if (!destroyed) {
            onError?.invoke("WebView render load failed: $description")
        }
    }

    override fun receive(frame: String) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            if (!ready) {
                pendingFrames.addLast(frame)
                return@post
            }
            deliverFrame(frame)
        }
    }

    private fun deliverFrame(frame: String) {
        val quoted = JSONObject.quote(frame)
        webView.evaluateJavascript(
            "window.__tinyRenderReceive && window.__tinyRenderReceive($quoted);",
            null,
        )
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

    override fun applyPageConfig(config: PageShellConfig) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            refreshLayout.configure(config)
        }
        sendHostEvent(
            "pageBehavior",
            JSONObject().apply {
                put("enablePullDownRefresh", config.enablePullDownRefresh)
                put("onReachBottomDistance", config.onReachBottomDistance.toDouble())
                put("disableScroll", config.disableScroll)
                put("backgroundColor", config.backgroundColor)
                put("nativePullDownRefresh", true)
            },
        )
        sendHostEvent(
            "pageBackground",
            JSONObject().apply {
                put("backgroundColor", config.backgroundColor)
                put("backgroundColorTop", config.backgroundColorTop)
                put("backgroundColorBottom", config.backgroundColorBottom)
                put("backgroundTextStyle", config.backgroundTextStyle)
            },
        )
    }

    override fun setPullDownRefreshing(active: Boolean) {
        if (destroyed) return
        mainHandler.post {
            if (destroyed) return@post
            refreshLayout.setRefreshing(active)
        }
    }

    override fun scrollTo(scrollTop: Double?, durationMs: Int, selector: String?, offsetTop: Double) {
        if (destroyed) return
        val payload = JSONObject().apply {
            put("duration", maxOf(0, durationMs))
            put("offsetTop", offsetTop)
            if (scrollTop != null) put("scrollTop", scrollTop)
            if (!selector.isNullOrEmpty()) put("selector", selector)
        }
        sendHostEvent("pageScrollTo", payload)
    }

    private fun emitPullDownRefreshFrame() {
        if (destroyed) return
        pullDownEventSeq += 1
        val message = JSONObject().apply {
            put("protocolVersion", 1)
            put("messageId", "and-pdr-$pageId-$pullDownEventSeq")
            put("kind", "event")
            put("domain", "page")
            put("method", "pullDownRefresh")
            put("source", "render")
            put("target", "host")
            put("pageId", pageId)
            put("payload", JSONObject())
            put("timestamp", System.currentTimeMillis())
        }
        val frame = JSONObject().apply {
            put("protocolVersion", 1)
            put("messages", org.json.JSONArray().put(message))
        }
        onFrame?.invoke(frame.toString())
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
        pooled.delegate = null
        pooled.onPrewarmedCallback = null
        mainHandler.post {
            refreshLayout.release()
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
}
