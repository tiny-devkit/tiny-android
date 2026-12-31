package com.tinydevkit.tinykit.skyline

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import com.tinydevkit.tinykit.TinyAssetProvider
import com.tinydevkit.tinykit.rendering.TinyRenderSurface
import org.json.JSONObject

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
