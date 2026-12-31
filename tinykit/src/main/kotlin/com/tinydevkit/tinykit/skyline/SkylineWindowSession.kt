package com.tinydevkit.tinykit.skyline

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.sun.jna.Pointer
import io.flutter.embedding.android.FlutterTextureView
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import java.lang.ref.WeakReference

interface SkylineNativeEventSink {
    fun handleNativeEvent(
        windowId: Int,
        numericPageId: Int,
        numericNodeId: Int,
        eventKind: Int,
        payloadBytes: ByteArray,
    )
}

/**
 * One shared Android `FlutterEngine` + `FlutterView(FlutterTextureView)` + Rust `windowId`
 * hosting 1..N consecutive Skyline pages.
 */
class SkylineWindowSession(
    context: Context,
    val windowId: Int,
    private var engine: FlutterEngine?,
    private val onWillDestroy: (() -> Unit)? = null,
    private val onDestroy: (() -> Unit)? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var nextNumericPageId = 1
    private val pages = LinkedHashMap<Int, WeakReference<SkylineNativeEventSink>>()
    private val pageStackOrder = ArrayList<Int>()
    private val visiblePageIds = HashSet<Int>()
    private var disposed = false

    val isDisposed: Boolean get() = disposed
    val pageCount: Int get() = pageStackOrder.size
    val textureHost: SkylineTextureHost = SkylineTextureHost(engine?.renderer)
    val workletEngine: SkylineWorkletV8Engine = SkylineWorkletV8Engine()

    private val flutterView: FlutterView = FlutterView(context, FlutterTextureView(context))

    val hostView: FrameLayout = object : FrameLayout(context) {
        private var lastW = 0
        private var lastH = 0
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
                lastW = w
                lastH = h
                val dpr = resources.displayMetrics.density.coerceAtLeast(1f)
                val widthDp = w / dpr
                val heightDp = h / dpr
                if (!disposed) {
                    for (pid in pageStackOrder) {
                        TinySkylineNative.lib.tiny_skyline_page_set_viewport(
                            this@SkylineWindowSession.windowId,
                            pid,
                            widthDp,
                            heightDp,
                            dpr,
                        )
                    }
                }
            }
        }
    }.apply {
        setBackgroundColor(Color.WHITE)
        clipChildren = true
        addView(
            flutterView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    // Keep strong reference to JNA callback for the entire session lifetime.
    private val hostEventCallback = object : TinySkylineNativeLib.HostEventCallback {
        override fun invoke(
            windowId: Int,
            pageId: Int,
            nodeId: Int,
            eventKind: Int,
            payloadPtr: Pointer?,
            payloadLen: Long,
            userData: Pointer?,
        ) {
            val data = if (payloadPtr != null && payloadLen > 0L) {
                payloadPtr.getByteArray(0, payloadLen.toInt())
            } else {
                ByteArray(0)
            }
            mainHandler.post {
                dispatchNativeEvent(windowId, pageId, nodeId, eventKind, data)
            }
        }
    }

    init {
        engine?.let { eng ->
            flutterView.attachToFlutterEngine(eng)
            eng.lifecycleChannel.appIsResumed()
        }
        TinySkylineNative.lib.tiny_skyline_register_host_event_callback(windowId, hostEventCallback, null)
        workletEngine.attachToWindow(windowId)
    }

    fun viewportDp(): Triple<Float, Float, Float> {
        val dpr = hostView.resources.displayMetrics.density.coerceAtLeast(1f)
        val w = if (hostView.width > 0) hostView.width / dpr else hostView.resources.displayMetrics.widthPixels / dpr
        val h = if (hostView.height > 0) hostView.height / dpr else hostView.resources.displayMetrics.heightPixels / dpr
        return Triple(w, h, dpr)
    }

    fun attachPage(
        sink: SkylineNativeEventSink,
        widthDp: Float,
        heightDp: Float,
        scale: Float,
        routeConfigJson: String? = null,
    ): Int {
        val numericId = nextNumericPageId++
        val rc = TinySkylineNative.lib.tiny_skyline_page_create(windowId, numericId, widthDp, heightDp, scale)
        check(rc == TinySkylineNative.OK) { "tiny_skyline_page_create failed ($rc)" }
        val isSubsequentPage = pageStackOrder.isNotEmpty()
        pages[numericId] = WeakReference(sink)
        pageStackOrder.add(numericId)

        if (isSubsequentPage) {
            val cfg = TinySkylineNative.utf8(
                routeConfigJson ?: """{"transition":"cupertino","allowSwipeBack":true}""",
            )
            TinySkylineNative.lib.tiny_skyline_window_push_page_route(windowId, numericId, cfg, cfg.size.toLong())
        }
        return numericId
    }

    fun setPageVisible(numericPageId: Int, visible: Boolean) {
        if (disposed) return
        if (visible) {
            visiblePageIds.add(numericPageId)
        } else {
            visiblePageIds.remove(numericPageId)
        }
        val anyVisible = visiblePageIds.isNotEmpty()
        mainHandler.post {
            if (disposed) return@post
            hostView.visibility = if (anyVisible) View.VISIBLE else View.INVISIBLE
            hostView.alpha = if (anyVisible) 1f else 0f
            if (anyVisible) {
                engine?.lifecycleChannel?.appIsResumed()
            } else {
                engine?.lifecycleChannel?.appIsInactive()
            }
        }
    }

    fun detachPage(numericPageId: Int, animated: Boolean = true) {
        if (disposed) return
        val wasStackedAboveRoot = pageStackOrder.size > 1 && pageStackOrder.lastOrNull() == numericPageId
        pages.remove(numericPageId)
        visiblePageIds.remove(numericPageId)
        pageStackOrder.remove(numericPageId)
        if (wasStackedAboveRoot) {
            TinySkylineNative.lib.tiny_skyline_window_pop_page_route(
                windowId,
                1,
                if (animated) 1.toByte() else 0.toByte(),
            )
        }
        TinySkylineNative.lib.tiny_skyline_page_destroy(windowId, numericPageId)

        if (pageStackOrder.isEmpty()) {
            destroy()
        }
    }

    fun dispatchNativeEvent(
        windowId: Int,
        numericPageId: Int,
        numericNodeId: Int,
        eventKind: Int,
        payloadBytes: ByteArray,
    ) {
        if (disposed || windowId != this.windowId) return
        val sink = pages[numericPageId]?.get()
        if (sink != null) {
            sink.handleNativeEvent(windowId, numericPageId, numericNodeId, eventKind, payloadBytes)
        } else if (numericPageId == 0) {
            val topId = pageStackOrder.lastOrNull() ?: return
            pages[topId]?.get()?.handleNativeEvent(windowId, topId, numericNodeId, eventKind, payloadBytes)
        }
    }

    fun destroy() {
        if (disposed) return
        disposed = true
        onWillDestroy?.invoke()
        pages.clear()
        pageStackOrder.clear()
        visiblePageIds.clear()
        TinySkylineNative.lib.tiny_skyline_register_host_event_callback(windowId, null, null)
        workletEngine.detachFromWindow(windowId)
        TinySkylineNative.lib.tiny_skyline_window_destroy(windowId)
        workletEngine.dispose()
        textureHost.dispose()
        val eng = engine
        engine = null
        mainHandler.post {
            flutterView.detachFromFlutterEngine()
            eng?.destroy()
        }
        onDestroy?.invoke()
    }
}
