package com.tinydevkit.tinykit.skyline

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import com.tinydevkit.tinykit.TinyAssetProvider
import com.tinydevkit.tinykit.rendering.PageShellConfig
import com.tinydevkit.tinykit.rendering.TinyColorUtils
import com.tinydevkit.tinykit.rendering.TinyRenderSurface
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Thin coordinator facade for one native Android Skyline page surface
 * (Persistent Flutter `RenderObject` tree driven directly by `native/skyline-ffi` via `dart:ffi`).
 *
 * Mirrors iOS `SkylineRenderSurface.swift`.
 */
class SkylineRenderSurface(
    context: Context,
    override val pageId: String,
    appId: String,
    assetProvider: TinyAssetProvider,
    sharedSession: SkylineWindowSession? = null,
) : TinyRenderSurface, SkylineNativeEventSink {

    companion object {
        private const val TAG = "TinySkylineSurface"
    }

    override val rendererKind: String = "skyline"

    override var onReady: (() -> Unit)? = null
    override var onFrame: ((String) -> Unit)? = null
        set(value) {
            field = value
            codec.onFrame = value
        }
    override var onError: ((String) -> Unit)? = null
    override var onRequestNavigateBack: (() -> Unit)? = null
        set(value) {
            field = value
            eventTranslator.onRequestNavigateBack = value
        }

    val session: SkylineWindowSession
    val ownsSessionView: Boolean
    override val view: View

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowId: Int
    private val numericPageId: Int
    private var destroyed = false
    private var pageConfig = PageShellConfig()
    private var currentPageScrollTop = 0.0
    private var pullDownRefreshing = false
    private var scrollToSeq = 0
    private var refreshSeq = 0
    private var lastScrollToTop = 0f
    private var lastScrollToDurationMs = 0

    private val codec = SkylineBridgeCodec(pageId)
    private val gateway: RustSkylinePageGateway
    private val commandHandler: SkylineTreeCommandHandler
    private val touchController: SkylineTouchGestureController
    private val eventTranslator: SkylineNativeEventTranslator
    private val canvasRenderer: SkylineCanvasRenderer

    init {
        val metrics = context.resources.displayMetrics
        val scale = metrics.density.coerceAtLeast(1f)
        val initW = metrics.widthPixels / scale
        val initH = metrics.heightPixels / scale

        if (sharedSession != null && !sharedSession.isDisposed) {
            session = sharedSession
            ownsSessionView = false
            view = View(context).apply {
                isClickable = false
                isFocusable = false
                visibility = View.GONE
            }
        } else {
            val extractedRoot = assetProvider.ensureExtractedAppRoot(appId)
            session = SkylineEnginePool.createWindowSession(
                context = context,
                widthDp = initW,
                heightDp = initH,
                scale = scale,
                appRoot = extractedRoot,
                appId = appId,
            )
            ownsSessionView = true
            view = session.hostView
        }
        windowId = session.windowId

        numericPageId = session.attachPage(
            sink = this,
            widthDp = initW,
            heightDp = initH,
            scale = scale,
        )

        gateway = RustSkylinePageGateway(windowId = windowId, numericPageId = numericPageId)
        commandHandler = SkylineTreeCommandHandler(
            pageId = pageId,
            gateway = gateway,
            codec = codec,
            bincodeLoader = { bincodePath -> assetProvider.readAppBytes(appId, bincodePath) },
            viewportProvider = { session.viewportDp() },
        )
        touchController = SkylineTouchGestureController(
            gateway = gateway,
            emitPointer = { name, hit, x, y, touchId ->
                codec.emitPointerEvent(name, hit, x, y, touchId)
            },
            emitGesture = { nodeId, state, x, y, sx, sy, dx, dy, vx, vy, tag, sc, ptrs ->
                codec.emitGestureEvent(nodeId, state, x, y, sx, sy, dx, dy, vx, vy, tag, sc, ptrs)
            },
        )
        eventTranslator = SkylineNativeEventTranslator(
            pageId = pageId,
            gateway = gateway,
            codec = codec,
            touchController = touchController,
        )
        eventTranslator.onPageScroll = { top ->
            currentPageScrollTop = top
        }
        canvasRenderer = SkylineCanvasRenderer(
            textureHost = session.textureHost,
            gateway = gateway,
            appId = appId,
            openAsset = { assetProvider.openAppStream(appId, it) },
            codec = codec,
        )

        SkylineEnginePool.registerPageRoute(pageId, windowId, numericPageId)
        Log.d(TAG, "attached page=$pageId window=$windowId pageNum=$numericPageId shared=${!ownsSessionView}")

        mainHandler.post {
            if (!destroyed) {
                onReady?.invoke()
            }
        }
    }

    override fun receive(frame: String) {
        if (destroyed) return
        mainHandler.post {
            if (!destroyed) {
                commandHandler.receive(frame)
            }
        }
    }

    override fun receiveCanvas(payload: String) {
        if (destroyed) return
        mainHandler.post {
            if (!destroyed) {
                canvasRenderer.receiveCanvas(payload)
            }
        }
    }

    fun webglSync(payload: JSONObject): JSONObject {
        if (destroyed) {
            return JSONObject().put("ok", false).put("consumed", true).put("value", JSONObject.NULL)
        }
        return canvasRenderer.webglSync(payload)
    }

    override fun sendHostEvent(name: String, payload: JSONObject) {
        // No-op for Skyline surface; host events route through service/Rust.
    }

    override fun dismissKeyboard() {
        if (destroyed) return
        gateway.setInputFocused(0)
    }

    override fun applyPageConfig(config: PageShellConfig) {
        if (destroyed) return
        pageConfig = config
        if (ownsSessionView) {
            mainHandler.post {
                if (!destroyed) {
                    session.hostView.setBackgroundColor(TinyColorUtils.parseHex(config.backgroundColor))
                }
            }
        }
        pushPagePropsToFlutter()
    }

    override fun setPullDownRefreshing(active: Boolean) {
        if (destroyed) return
        pullDownRefreshing = active
        refreshSeq += 1
        if (refreshSeq == 0) refreshSeq = 1
        pushPagePropsToFlutter()
    }

    override fun scrollTo(scrollTop: Double?, durationMs: Int, selector: String?, offsetTop: Double) {
        if (destroyed) return
        var targetTop = scrollTop ?: 0.0
        if (!selector.isNullOrBlank()) {
            val nodeId = findNodeId(selector)
            if (nodeId != null) {
                val measured = gateway.measure(listOf(nodeId))
                val rect = measured.optJSONObject(nodeId)
                if (rect != null && rect.has("top")) {
                    targetTop = maxOf(0.0, currentPageScrollTop + rect.optDouble("top", 0.0) + offsetTop)
                }
            }
        }
        lastScrollToTop = maxOf(0.0, targetTop).toFloat()
        lastScrollToDurationMs = maxOf(0, durationMs)
        scrollToSeq += 1
        if (scrollToSeq == 0) scrollToSeq = 1
        pushPagePropsToFlutter()
    }

    private fun pushPagePropsToFlutter() {
        val bgColor = TinyColorUtils.parseHex(pageConfig.backgroundColor)
        val bg = TinyColorUtils.rgbaBytes(pageConfig.backgroundColor)
        val bgTop = TinyColorUtils.rgbaBytes(pageConfig.backgroundColorTop, bgColor)
        val bgBottom = TinyColorUtils.rgbaBytes(pageConfig.backgroundColorBottom, bgColor)
        val textStyleByte: Byte = if (pageConfig.backgroundTextStyle.equals("light", ignoreCase = true)) 1 else 0
        var flags = 0
        if (pageConfig.disableScroll) flags = flags or 1
        if (pageConfig.enablePullDownRefresh) flags = flags or 2
        if (pullDownRefreshing) flags = flags or 4

        val buf = ByteBuffer.allocate(47).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x54).put(0x53).put(0x52).put(0x4F) // "TSRO"
        buf.putShort(1) // version = 1
        buf.putShort(0) // reserved
        buf.putInt(1) // op_count = 1
        buf.put(0x53) // SetPageProps
        buf.put(bg)
        buf.put(bgTop)
        buf.put(bgBottom)
        buf.put(textStyleByte)
        buf.put(flags.toByte())
        buf.putFloat(pageConfig.onReachBottomDistance)
        buf.putFloat(lastScrollToTop)
        buf.putInt(lastScrollToDurationMs)
        buf.putInt(scrollToSeq)
        buf.putInt(refreshSeq)
        gateway.enqueueRenderOps(buf.array())
    }

    private fun findNodeId(rawSelector: String): String? {
        val trimmed = rawSelector.trim()
        if (trimmed.isEmpty()) return null
        val root = gateway.inspectTree() as? JSONObject ?: return null
        val targetDomId = if (trimmed.startsWith("#")) trimmed.substring(1) else null
        val targetClass = if (trimmed.startsWith(".")) trimmed.substring(1) else null
        return searchTree(root, targetDomId, targetClass)
    }

    private fun searchTree(node: JSONObject, domId: String?, className: String?): String? {
        val id = node.optString("id")
        if (id.isNotEmpty()) {
            if (domId != null && node.optString("domId") == domId) return id
            if (className != null) {
                val classes = node.optJSONArray("classes")
                if (classes != null) {
                    for (i in 0 until classes.length()) {
                        if (classes.optString(i) == className) return id
                    }
                }
            }
        }
        val children = node.optJSONArray("children")
        if (children != null) {
            for (i in 0 until children.length()) {
                val child = children.optJSONObject(i) ?: continue
                val found = searchTree(child, domId, className)
                if (found != null) return found
            }
        }
        return null
    }

    override fun sharesRenderHost(other: TinyRenderSurface): Boolean =
        other is SkylineRenderSurface && session === other.session

    override fun presentSharedHost(container: ViewGroup) {
        mainHandler.post {
            if (destroyed) return@post
            val hostRoot = (session.hostView.parent as? View) ?: session.hostView
            hostRoot.visibility = View.VISIBLE
            hostRoot.alpha = 1f
            hostRoot.translationX = 0f
            hostRoot.bringToFront()
        }
    }

    override fun setVisible(visible: Boolean) {
        session.setPageVisible(numericPageId, visible)
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        touchController.dispose()
        canvasRenderer.dispose()
        session.detachPage(numericPageId = numericPageId, animated = true)
        SkylineEnginePool.unregisterPageRoute(pageId)
        onReady = null
        onFrame = null
        onError = null
        onRequestNavigateBack = null
    }

    override fun handleNativeEvent(
        windowId: Int,
        numericPageId: Int,
        numericNodeId: Int,
        eventKind: Int,
        payloadBytes: ByteArray,
    ) {
        if (destroyed || windowId != this.windowId || numericPageId != this.numericPageId) return
        eventTranslator.translate(windowId, numericNodeId, eventKind, payloadBytes)
    }
}
