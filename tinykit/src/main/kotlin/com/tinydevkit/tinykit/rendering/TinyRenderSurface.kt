package com.tinydevkit.tinykit.rendering

import android.view.View
import org.json.JSONObject

/**
 * Unified native page render surface implemented by both `WebViewRenderSurface`
 * (Android WebView) and `SkylineRenderSurface` (Flutter Skyline + `native/skyline-ffi`).
 */
interface TinyRenderSurface {
    val pageId: String
    val rendererKind: String
    val view: View

    var onReady: (() -> Unit)?
    var onFrame: ((String) -> Unit)?
    var onError: ((String) -> Unit)?
    var onRequestNavigateBack: (() -> Unit)?

    fun receive(frame: String)
    fun receiveCanvas(payload: String)
    fun sendHostEvent(name: String, payload: JSONObject = JSONObject())
    fun setVisible(visible: Boolean)
    fun dismissKeyboard()
    fun applyPageConfig(config: PageShellConfig) {}
    fun setPullDownRefreshing(active: Boolean) {}
    fun scrollTo(scrollTop: Double?, durationMs: Int, selector: String?, offsetTop: Double) {}
    fun destroy()

    fun sharesRenderHost(other: TinyRenderSurface): Boolean = false
    fun presentSharedHost(container: android.view.ViewGroup) {}
}
