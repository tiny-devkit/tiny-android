package com.tinydevkit.tinykit

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.ActivityInfo
import android.content.ContextWrapper
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.View
import android.widget.Toast
import com.tinydevkit.tinykit.rendering.NavColorAnimation
import com.tinydevkit.tinykit.rendering.PageShellConfig
import com.tinydevkit.tinykit.rendering.TinyColorUtils
import com.tinydevkit.tinykit.rendering.TinyPageContainerView
import com.tinydevkit.tinykit.rendering.TinyPageStackHost
import com.tinydevkit.tinykit.rendering.TinyRenderSurface
import com.tinydevkit.tinykit.rendering.WebViewRenderSurface
import com.tinydevkit.tinykit.service.JsServiceRuntime
import com.tinydevkit.tinykit.service.TinyBase64
import com.tinydevkit.tinykit.service.V8ServiceEngine
import com.tinydevkit.tinykit.skyline.SkylineEnginePool
import com.tinydevkit.tinykit.skyline.SkylineRenderSurface
import com.tinydevkit.tinykit.skyline.SkylineWebGLRenderer
import com.tinydevkit.tinykit.skyline.SkylineWindowSession
import com.tinydevkit.tinykit.ui.NativePickerDialog
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Android host runtime orchestrator connecting UniFFI `RustHostCore`, V8 `V8ServiceEngine`,
 * per-page `TinyPageContainerView` (`WebViewRenderSurface` / `SkylineRenderSurface`),
 * native push/pop/fade transitions, interactive swipe-back, and Android platform `wx.*` APIs.
 *
 * Mirrors iOS `HostCoreRuntime.swift`.
 */
class HostCoreRuntime(
    private val context: Context,
    private val app: AppInfo,
    private val assetProvider: TinyAssetProvider,
    private val stackHost: TinyPageStackHost,
    private val smoke: Boolean = false,
    private val traceOnLaunch: Boolean = false,
    initialHostInfo: HostSystemInfo = HostSystemInfo.current(context),
    private val serviceFactory: () -> JsServiceRuntime = {
        V8ServiceEngine(codeCacheDir = File(context.cacheDir, "tiny-v8-codecache"))
    },
) : HostCoreActionSink {

    companion object {
        private const val TAG = "TinyHostCore"
        private const val MAX_STORAGE_BYTES = 10 * 1024 * 1024
        private val startupIoExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tiny-host-startup-io").apply { isDaemon = true }
        }
        @Volatile
        private var cachedServiceEngineSource: String? = null

        internal fun defaultAuthorizeSetting(): JSONObject = JSONObject().apply {
            put("albumAuthorized", "not determined")
            put("bluetoothAuthorized", "not determined")
            put("cameraAuthorized", "not determined")
            put("locationAuthorized", "not determined")
            put("locationReducedAccuracy", false)
            put("microphoneAuthorized", "not determined")
            put("notificationAuthorized", "not determined")
            put("phoneCalendarAuthorized", "not determined")
        }
    }

    var onUIState: ((HostUIState) -> Unit)? = null
    var onReady: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onExitRequest: (() -> Unit)? = null
    var onRestartRequest: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences =
        context.getSharedPreferences("tiny.storage.${app.id}", Context.MODE_PRIVATE)
    private val fsRoot: File = File(context.filesDir, "tiny-fs/${app.id}").apply { mkdirs() }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private data class NavOverride(
        var title: String? = null,
        var backgroundColor: String? = null,
        var textStyle: String? = null,
        var loading: Boolean? = null,
    )

    private val activeHttpCalls = ConcurrentHashMap<String, Call>()
    private val surfaces = ConcurrentHashMap<String, TinyRenderSurface>()
    private val pageContainers = LinkedHashMap<String, TinyPageContainerView>()
    private val pageNavOverrides = HashMap<String, NavOverride>()
    private val pagePaths = HashMap<String, String>()
    private val pageShellConfigs = HashMap<String, PageShellConfig>()
    private val pageHomeButtonHidden = HashSet<String>()
    private val deferredDestroyIds = LinkedHashSet<String>()

    @Volatile
    private var activePageId: String? = null
    @Volatile
    private var webViewWebGLValidator: SkylineWebGLRenderer? = null
    private var initialPageId: String? = null
    private var displayedStack: List<String> = emptyList()
    private var pendingBackTransition = false
    private var pendingTabTransition = false
    private var interactivePopPending = false
    private var pageTransitionInProgress = false
    private var appVisible = true

    private var hostInfo: HostSystemInfo = initialHostInfo
    private var manifestObj: JSONObject = JSONObject()
    private var session: HostCoreSession? = null
    private var service: JsServiceRuntime? = null
    private var closed = false
    private var readyReported = false
    private var currentUIState: HostUIState? = null
    private var activeToast: Toast? = null
    private var nativePicker: NativePickerDialog? = null
    private var pickerSessionId: String? = null
    private val pickerColumns = mutableListOf<JSONObject>()
    private var smokeDone = false

    val systemSnapshot: JSONObject
        get() = hostInfo.toSystemInfoJson()

    init {
        stackHost.canInteractivePop = { canStartInteractivePop() }
        stackHost.resolveInteractiveViews = { resolveInteractivePopViews() }
        stackHost.onInteractivePopCommit = {
            interactivePopPending = true
            back(delta = 1)
        }
        stackHost.onInteractivePopCancelled = {
            interactivePopPending = false
            pendingBackTransition = false
        }
    }

    fun start() {
        check(!closed) { "HostCoreRuntime already closed" }
        val hostInfoJson = hostInfo.toHostInfoJson().toString()
        val targetAppId = app.id
        val configuredFirstPage = app.firstPage

        // Offload heavy asset reads, JSON parsing, and Skyline asset extraction off the main UI thread.
        startupIoExecutor.execute {
            if (closed) return@execute
            try {
                val appDataJson = assetProvider.readAppText(targetAppId, "app-data.json")
                    ?: error("Missing app-data.json for $targetAppId")
                val appData = JSONObject(appDataJson)
                val manifest = appData.optJSONObject("manifest")
                    ?: error("app-data.json missing manifest for $targetAppId")
                val engineSource = cachedServiceEngineSource ?: assetProvider.readRuntimeText("service-engine.js").also {
                    cachedServiceEngineSource = it
                }
                val initialPath = configuredFirstPage.ifEmpty {
                    manifest.optJSONArray("pages")?.optJSONObject(0)?.optString("path").orEmpty()
                }
                val config = JSONObject().apply {
                    put("appId", targetAppId)
                    put("manifest", manifest)
                    put("initialPath", initialPath)
                    put("maxPageStack", 10)
                }

                // Start V8 JS thread in parallel while extracting Skyline assets & initializing HostCore.
                val jsRuntime = serviceFactory()
                jsRuntime.onFrame = { frame ->
                    mainHandler.post {
                        if (!closed) {
                            runCatching { session?.receiveServiceFrame(frame) }
                                .onFailure { reportError("HostCore serviceFrame failed: ${it.message}") }
                        }
                    }
                }
                jsRuntime.onLog = { level, message ->
                    when (level) {
                        "error" -> Log.e(TAG, "[js:$targetAppId] $message")
                        "warn" -> Log.w(TAG, "[js:$targetAppId] $message")
                        else -> Log.d(TAG, "[js:$targetAppId] $message")
                    }
                }
                jsRuntime.onError = { message ->
                    mainHandler.post { reportError(message) }
                }
                jsRuntime.onCanvas = { payload ->
                    mainHandler.post { dispatchCanvasPayload(payload) }
                }

                if (closed) return@execute
                service = jsRuntime
                jsRuntime.start(
                    engineSource = engineSource,
                    appDataJson = appDataJson,
                    hostInfoJson = hostInfoJson,
                    syncHostCall = { method, payloadJson -> handleSyncHostCall(method, payloadJson) },
                    skylineBridge = SkylineEnginePool.createServiceBridgeHandler(),
                )

                // Pre-extract app assets on background I/O so first Skyline page never blocks UI thread.
                runCatching { assetProvider.ensureExtractedAppRoot(targetAppId) }

                mainHandler.post {
                    if (closed) {
                        jsRuntime.stop()
                        return@post
                    }
                    manifestObj = manifest
                    val coreSession = HostCoreSession.create(config, this@HostCoreRuntime)
                    session = coreSession
                    if (traceOnLaunch) {
                        startTrace()
                    }
                    coreSession.start()
                    Log.i(TAG, "started $targetAppId initialPath=$initialPath (V8)")
                }
            } catch (t: Throwable) {
                if (!closed) {
                    mainHandler.post {
                        reportError("Mini-program startup failed: ${t.message ?: t}")
                    }
                }
            }
        }
    }

    private var lastViewportWidthDp: Int = 0
    private var lastViewportHeightDp: Int = 0

    fun updateWindowSize(widthDp: Double, heightDp: Double) {
        if (closed || widthDp <= 0.0 || heightDp <= 0.0) return
        val w = widthDp.toInt()
        val h = heightDp.toInt()
        if (w == lastViewportWidthDp && h == lastViewportHeightDp) return
        val hadInitialSize = lastViewportWidthDp > 0 && lastViewportHeightDp > 0
        lastViewportWidthDp = w
        lastViewportHeightDp = h
        hostInfo = hostInfo.withViewport(widthDp, heightDp)
        if (!hadInitialSize) return
        runCatching {
            session?.command(
                JSONObject()
                    .put("type", "resize")
                    .put("width", w)
                    .put("height", h),
            )
        }
    }

    fun back(delta: Int = 1) {
        if (closed) return
        pendingBackTransition = true
        pendingTabTransition = false
        runCatching {
            session?.command(JSONObject().put("type", "navigateBack").put("delta", delta))
        }
    }

    fun switchTab(index: Int) {
        if (closed) return
        pendingTabTransition = true
        pendingBackTransition = false
        runCatching {
            session?.command(JSONObject().put("type", "switchTab").put("index", index))
        }
    }

    fun reLaunchHome() {
        if (closed) return
        pendingTabTransition = true
        pendingBackTransition = false
        val home = "/${app.firstPage.trimStart('/')}"
        runCatching {
            session?.command(JSONObject().put("type", "relaunch").put("url", home))
        }
    }

    fun setVisible(visible: Boolean) {
        if (closed) return
        appVisible = visible
        if (!visible) {
            activePageId?.let { surfaces[it]?.dismissKeyboard() }
        }
        runCatching {
            session?.command(
                JSONObject()
                    .put("type", "emitEvent")
                    .put("name", if (visible) "appShow" else "appHide")
                    .put("payload", JSONObject()),
            )
            session?.command(JSONObject().put("type", "setPageVisible").put("visible", visible))
        }
        broadcastPageVisibility()
    }

    fun startTrace() {
        if (closed) return
        SkylineEnginePool.setTracingEnabled(true)
        runCatching { session?.startTrace() }
    }

    fun stopTrace() {
        if (closed) return
        SkylineEnginePool.setTracingEnabled(false)
        flushSkylineTraceSpans()
        runCatching { session?.stopTrace() }
    }

    fun exportTraceJson(): String {
        flushSkylineTraceSpans()
        return session?.exportTraceJson() ?: """{"traceEvents":[]}"""
    }

    fun closeAndExportTrace(): String {
        runCatching { session?.command(JSONObject().put("type", "close")) }
        stopTrace()
        val exported = exportTraceJson()
        close()
        return exported
    }

    fun close() {
        if (closed) return
        closed = true
        activeToast?.cancel()
        activeToast = null
        nativePicker?.dismiss()
        nativePicker = null
        pickerSessionId = null
        pickerColumns.clear()
        for (call in activeHttpCalls.values) call.cancel()
        activeHttpCalls.clear()
        webViewWebGLValidator?.dispose()
        webViewWebGLValidator = null
        for (surface in surfaces.values) {
            surface.destroy()
        }
        surfaces.clear()
        pageContainers.clear()
        pageNavOverrides.clear()
        deferredDestroyIds.clear()
        stackHost.clearAll()
        service?.stop()
        service = null
        session?.close()
        session = null
        onUIState = null
        onReady = null
        onError = null
        onExitRequest = null
        onRestartRequest = null
    }

    // -------------------------------------------------------------------------
    // HostCoreActionSink
    // -------------------------------------------------------------------------

    override fun sendServiceFrame(frame: String) {
        if (closed) return
        service?.receiveFrame(frame)
    }

    override fun sendRenderFrame(pageId: String, frame: String) {
        if (closed) return
        surfaces[pageId]?.receive(frame)
    }

    override fun createPage(pageId: String, path: String, renderer: String) {
        if (closed) return
        Log.d(TAG, "createPage id=$pageId path=$path renderer=$renderer")
        val navResolved = resolveNavConfig(path)

        surfaces.remove(pageId)?.destroy()
        pageContainers.remove(pageId)?.let { stackHost.removePageContainer(it) }
        deferredDestroyIds.remove(pageId)

        val surface: TinyRenderSurface = if (renderer.equals("skyline", ignoreCase = true)) {
            val sharedSession = findReusableSkylineSession(navResolved.nav.custom)
            try {
                SkylineRenderSurface(
                    context = context,
                    pageId = pageId,
                    appId = app.id,
                    assetProvider = assetProvider,
                    sharedSession = sharedSession,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "SkylineRenderSurface creation failed: ${t.message}", t)
                reportError("Skyline 初始化失败: ${t.message}")
                session?.pageFailed(pageId, t.message ?: "Skyline init failed")
                return
            }
        } else {
            WebViewRenderSurface(
                context = context,
                pageId = pageId,
                appId = app.id,
                assetProvider = assetProvider,
            )
        }

        surface.onReady = {
            if (!closed) {
                runCatching {
                    session?.pageReady(pageId)
                    broadcastPageVisibility()
                }.onFailure { reportError("pageReady failed: ${it.message}") }
            }
        }
        surface.onFrame = { frame ->
            if (!closed) {
                runCatching { session?.receiveRenderFrame(pageId, frame) }
                    .onFailure { reportError("receiveRenderFrame failed: ${it.message}") }
            }
        }
        surface.onError = { message ->
            if (!closed) {
                reportError("render($pageId): $message")
            }
        }
        surface.onRequestNavigateBack = {
            back(delta = 1)
        }

        surfaces[pageId] = surface
        val shellConfig = resolvePageShellConfig(path)
        pagePaths[pageId] = path
        pageShellConfigs[pageId] = shellConfig
        surface.applyPageConfig(shellConfig)
        val stackCount = session?.pageStack()?.size ?: 0
        val canBack = stackCount > 1
        val statusBarPx = hostInfo.statusBarHeightPx
        val pageContainer = TinyPageContainerView(
            context = context,
            contentView = surface.view,
            fallbackStatusBarPx = statusBarPx,
            nav = navResolved.nav,
            title = navResolved.title,
            canBack = canBack,
            showHome = shouldShowHomeButton(pageId, path, canBack),
            onBack = { back(delta = 1) },
            onHome = { reLaunchHome() },
        )
        pageContainer.setPageBackgroundColor(TinyColorUtils.parseHex(shellConfig.backgroundColor))
        pageContainers[pageId] = pageContainer
        stackHost.addPageContainer(pageContainer)
        setPageContainerVisible(pageId, visible = false)
        broadcastPageVisibility()
    }

    override fun activatePage(pageId: String) {
        if (closed) return
        val previousId = activePageId
        if (previousId != null && previousId != pageId) {
            surfaces[previousId]?.dismissKeyboard()
        }
        pageShellConfigs[pageId]?.let { applyActivityOrientation(it.pageOrientation) }
        val newSurface = surfaces[pageId] ?: run {
            activePageId = pageId
            broadcastPageVisibility()
            return
        }
        val newStack = session?.pageStack().orEmpty()

        // First page: show immediately without slide animation
        if (initialPageId == null) {
            initialPageId = pageId
            activePageId = pageId
            displayedStack = newStack
            setPageContainerVisible(pageId, visible = true)
            pageHostView(pageId)?.bringToFront()
            broadcastPageVisibility()
            if (!readyReported) {
                readyReported = true
                onReady?.invoke(pageId)
            }
            if (smoke && !smokeDone) {
                smokeDone = true
                writeSmokeResult(pageId)
            }
            return
        }

        if (previousId == pageId) {
            setPageContainerVisible(pageId, visible = true)
            broadcastPageVisibility()
            return
        }

        val oldSurface = previousId?.let { surfaces[it] }
        val interactive = interactivePopPending
        interactivePopPending = false
        val kind = resolveTransitionKind(previousId, pageId, newStack, interactive)
        activePageId = pageId
        displayedStack = newStack
        broadcastPageVisibility()

        // Consecutive Skyline pages sharing ONE FlutterEngine animate internally in Dart
        if (oldSurface != null && oldSurface.sharesRenderHost(newSurface)) {
            oldSurface.setVisible(false)
            newSurface.setVisible(true)
            newSurface.presentSharedHost(stackHost)
            pageContainers[pageId]?.visibility = View.GONE
            finishDeferredDestroys(keeping = pageId)
            pendingBackTransition = false
            pendingTabTransition = false
            broadcastPageVisibility()
            return
        }

        val newView = pageHostView(pageId) ?: return
        val oldView = previousId?.let { pageHostView(it) }
        pageTransitionInProgress = true
        setPageContainerVisible(pageId, visible = true)

        stackHost.animateTransition(
            oldView = oldView,
            newView = newView,
            kind = kind,
            interactive = interactive,
        ) {
            if (closed) return@animateTransition
            if (previousId != null && previousId != pageId) {
                setPageContainerVisible(previousId, visible = false)
            }
            pageTransitionInProgress = false
            pendingBackTransition = false
            pendingTabTransition = false
            finishDeferredDestroys(keeping = pageId)
            broadcastPageVisibility()
        }
    }

    override fun destroyPage(pageId: String) {
        if (closed) return
        // If this page is currently animating out in a pop/fade transition, defer teardown
        // until the transition finishes (matching iOS HostCoreRuntime.destroyPage).
        if (pageTransitionInProgress || pendingBackTransition || pageId == activePageId) {
            deferredDestroyIds.add(pageId)
            return
        }
        teardownPageImmediately(pageId)
    }

    override fun setAppVisible(visible: Boolean) {
        appVisible = visible
        broadcastPageVisibility()
    }

    override fun updateUIState(state: JSONObject) {
        if (closed) return
        val parsed = projectUIState(state) ?: return
        currentUIState = parsed
        parsed.pageId?.let { targetPageId ->
            pageContainerForNav(targetPageId)?.updateNav(
                parsed.nav,
                parsed.title,
                parsed.canBack,
                showHome = shouldShowHomeButton(targetPageId, parsed.path, parsed.canBack),
            )
        }
        onUIState?.invoke(parsed)
    }

    override fun platformCall(requestId: String, method: String, params: JSONObject, pageId: String?) {
        if (closed) return
        handleAsyncPlatformCall(requestId, method, params, pageId)
    }

    override fun renderHostRequest(requestId: String, pageId: String, method: String, payload: JSONObject) {
        if (closed) return
        when (method) {
            "navigation.title" -> {
                val targetId = pageId.ifEmpty { activePageId }
                val newTitle = payload.optString("title", "")
                mainHandler.post {
                    if (closed) return@post
                    if (targetId != null && newTitle.isNotEmpty()) {
                        val ov = pageNavOverrides.getOrPut(targetId) { NavOverride() }
                        ov.title = newTitle
                        applyDynamicNavUpdate(targetId)
                    }
                    session?.renderHostResult(requestId, result = JSONObject().put("status", "ok"))
                }
            }

            "navigation.loading" -> {
                val targetId = pageId.ifEmpty { activePageId }
                val loading = if (payload.has("loading")) {
                    payload.optBoolean("loading", false)
                } else {
                    payload.optBoolean("visible", false)
                }
                mainHandler.post {
                    if (closed) return@post
                    if (targetId != null) {
                        val ov = pageNavOverrides.getOrPut(targetId) { NavOverride() }
                        ov.loading = loading
                        applyDynamicNavUpdate(targetId)
                    }
                    session?.renderHostResult(requestId, result = JSONObject().put("status", "ok"))
                }
            }

            "navigation.color" -> {
                val targetId = pageId.ifEmpty { activePageId }
                mainHandler.post {
                    if (closed) return@post
                    if (targetId != null) {
                        val ov = pageNavOverrides.getOrPut(targetId) { NavOverride() }
                        val bg = payload.optString("backgroundColor", "")
                        if (bg.isNotEmpty()) ov.backgroundColor = bg
                        val front = payload.optString("frontColor", "")
                        if (front.isNotEmpty()) {
                            ov.textStyle = if (
                                front.equals("#ffffff", ignoreCase = true) ||
                                front.equals("#fff", ignoreCase = true) ||
                                front.equals("white", ignoreCase = true)
                            ) "white" else "black"
                        }
                        applyDynamicNavUpdate(targetId, animation = parseNavAnimation(payload.optJSONObject("animation")))
                    }
                    session?.renderHostResult(requestId, result = JSONObject().put("status", "ok"))
                }
            }

            "page.backgroundColor" -> {
                val targetId = pageId.ifEmpty { activePageId }
                mainHandler.post {
                    if (closed) return@post
                    if (targetId != null) applyPageBackgroundUpdate(targetId, payload)
                    session?.renderHostResult(requestId, result = JSONObject().put("status", "ok"))
                }
            }

            "page.backgroundTextStyle" -> {
                val targetId = pageId.ifEmpty { activePageId }
                mainHandler.post {
                    if (closed) return@post
                    if (targetId != null) applyPageTextStyleUpdate(targetId, payload.optString("textStyle", "dark"))
                    session?.renderHostResult(requestId, result = JSONObject().put("status", "ok"))
                }
            }

            "page.orientation" -> {
                val targetId = pageId.ifEmpty { activePageId }
                mainHandler.post {
                    if (closed) return@post
                    if (targetId != null) applyPageOrientationUpdate(targetId, payload.optString("orientation", "portrait"))
                    session?.renderHostResult(requestId, result = JSONObject().put("status", "ok"))
                }
            }

            "hideKeyboard" -> {
                val targetPageId = pageId.ifEmpty { activePageId }
                mainHandler.post {
                    if (closed) return@post
                    targetPageId?.let { surfaces[it]?.dismissKeyboard() }
                    session?.renderHostResult(
                        requestId,
                        result = JSONObject()
                            .put("status", "ok")
                            .put("height", 0)
                            .put("duration", 0),
                    )
                }
            }

            "pollPicker" -> {
                mainHandler.post {
                    if (closed) return@post
                    val sid = payload.optString("sessionId", "")
                    val events = JSONArray()
                    if (sid == pickerSessionId) {
                        for (ev in pickerColumns) events.put(ev)
                        pickerColumns.clear()
                    }
                    session?.renderHostResult(
                        requestId,
                        result = JSONObject().put("events", events),
                    )
                }
            }

            "updatePicker" -> {
                mainHandler.post {
                    if (closed) return@post
                    nativePicker?.applyUpdate(payload)
                    session?.renderHostResult(
                        requestId,
                        result = JSONObject().put("status", "ok"),
                    )
                }
            }

            "showPicker" -> {
                mainHandler.post {
                    if (closed) return@post
                    if (nativePicker != null) {
                        session?.renderHostResult(
                            requestId,
                            result = JSONObject()
                                .put("status", "error")
                                .put("errMsg", "showPickerView:fail another picker is open"),
                        )
                        return@post
                    }
                    val mode = payload.optString("mode", "selector").ifEmpty { "selector" }
                    val range = payload.optJSONArray("range")
                    if ((mode == "selector" || mode == "multiSelector") && (range == null || range.length() == 0)) {
                        session?.renderHostResult(
                            requestId,
                            result = JSONObject()
                                .put("status", "error")
                                .put("errMsg", "showPickerView:fail range is empty"),
                        )
                        return@post
                    }
                    pickerSessionId = payload.optString("sessionId", "")
                    pickerColumns.clear()
                    val dialog = NativePickerDialog(
                        context = context,
                        payload = payload,
                        onColumnChange = { col, value ->
                            pickerColumns.add(
                                JSONObject().put("column", col).put("value", value),
                            )
                        },
                        onFinish = { result ->
                            nativePicker = null
                            pickerSessionId = null
                            pickerColumns.clear()
                            if (!closed) {
                                runCatching { session?.renderHostResult(requestId, result = result) }
                            }
                        },
                    )
                    nativePicker = dialog
                    runCatching { dialog.show() }.onFailure { err ->
                        nativePicker = null
                        pickerSessionId = null
                        pickerColumns.clear()
                        session?.renderHostResult(
                            requestId,
                            result = JSONObject()
                                .put("status", "error")
                                .put("errMsg", err.message ?: "showPickerView:fail unable to present picker"),
                        )
                    }
                }
            }

            else -> {
                session?.renderHostResult(
                    requestId,
                    result = JSONObject()
                        .put("status", "error")
                        .put("errMsg", "unsupported host request: $method"),
                )
            }
        }
    }

    override fun commandResult(command: String, result: Any?) {
        Log.d(TAG, "commandResult $command -> $result")
    }

    override fun hostDiagnostic(level: String, payload: JSONObject) {
        val code = payload.optString("code")
        if (code == "PULL_DOWN_REFRESH_STARTED") {
            val targetId = payload.optString("pageId").ifEmpty { activePageId.orEmpty() }
            if (targetId.isNotEmpty()) surfaces[targetId]?.setPullDownRefreshing(true)
        } else if (code == "PULL_DOWN_REFRESH_STOPPED") {
            val targetId = payload.optString("pageId").ifEmpty { activePageId.orEmpty() }
            if (targetId.isNotEmpty()) surfaces[targetId]?.setPullDownRefreshing(false)
        }
        val msg = "[diag:$level] $payload"
        if (level == "error") Log.e(TAG, msg) else Log.d(TAG, msg)
    }

    // -------------------------------------------------------------------------
    // Page transition & interactive swipe-back helpers
    // -------------------------------------------------------------------------

    private fun pageHostView(pageId: String): View? {
        val sky = surfaces[pageId] as? SkylineRenderSurface
        if (sky != null && !sky.ownsSessionView) {
            return (sky.session.hostView.parent as? View) ?: sky.session.hostView
        }
        return pageContainers[pageId] ?: surfaces[pageId]?.view
    }

    private fun pageContainerForNav(pageId: String): TinyPageContainerView? {
        val sky = surfaces[pageId] as? SkylineRenderSurface
        if (sky != null && !sky.ownsSessionView) {
            return sky.session.hostView.parent as? TinyPageContainerView
        }
        return pageContainers[pageId]
    }

    private fun setPageContainerVisible(pageId: String, visible: Boolean) {
        surfaces[pageId]?.setVisible(visible)
        pageContainers[pageId]?.let { pc ->
            pc.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            if (visible) pc.alpha = 1f
        }
    }

    private fun resolveTransitionKind(
        previousId: String?,
        pageId: String,
        newStack: List<String>,
        interactive: Boolean,
    ): TinyPageStackHost.TransitionKind {
        if (interactive) return TinyPageStackHost.TransitionKind.POP
        if (pendingTabTransition) return TinyPageStackHost.TransitionKind.FADE
        if (pendingBackTransition || newStack.size < displayedStack.size) {
            return TinyPageStackHost.TransitionKind.POP
        }
        if (previousId != null) {
            val oldIdx = displayedStack.indexOf(previousId)
            val newIdx = newStack.indexOf(pageId)
            if (oldIdx >= 0 && newIdx > oldIdx) return TinyPageStackHost.TransitionKind.PUSH
        }
        return TinyPageStackHost.TransitionKind.FADE
    }

    private fun finishDeferredDestroys(keeping: String) {
        val toDestroy = deferredDestroyIds.filter { it != keeping }
        deferredDestroyIds.clear()
        for (id in toDestroy) {
            teardownPageImmediately(id)
        }
    }

    private fun teardownPageImmediately(pageId: String) {
        val surface = surfaces.remove(pageId)
        val container = pageContainers.remove(pageId)
        pageNavOverrides.remove(pageId)
        pagePaths.remove(pageId)
        pageShellConfigs.remove(pageId)
        pageHomeButtonHidden.remove(pageId)
        if (container != null) {
            val sharedStillMounted = surface != null && surfaces.values.any { it.sharesRenderHost(surface) }
            if (!sharedStillMounted) {
                stackHost.removePageContainer(container)
            }
        }
        surface?.destroy()
        if (activePageId == pageId) {
            activePageId = null
        }
    }

    private fun broadcastPageVisibility() {
        for ((id, surface) in surfaces) {
            val visible = appVisible && id == activePageId
            surface.sendHostEvent("pageVisibility", JSONObject().put("visible", visible))
        }
    }

    private fun canStartInteractivePop(): Boolean {
        if (closed || pageTransitionInProgress) return false
        val currentId = activePageId ?: return false
        val stack = session?.pageStack().orEmpty()
        val idx = stack.indexOf(currentId)
        if (idx <= 0) return false
        val current = surfaces[currentId] ?: return false
        val prevId = stack.subList(0, idx).lastOrNull { surfaces.containsKey(it) } ?: return false
        val prev = surfaces[prevId] ?: return false
        // Shared Skyline pages handle edge swipe-back inside Dart SkylineDismissiblePage
        return !current.sharesRenderHost(prev)
    }

    private fun resolveInteractivePopViews(): Pair<View, View>? {
        val currentId = activePageId ?: return null
        val stack = session?.pageStack().orEmpty()
        val idx = stack.indexOf(currentId)
        if (idx <= 0) return null
        val prevId = stack.subList(0, idx).lastOrNull { surfaces.containsKey(it) } ?: return null
        val topView = pageHostView(currentId) ?: return null
        val underView = pageHostView(prevId) ?: return null
        return topView to underView
    }

    // -------------------------------------------------------------------------
    // UIState projection (mirrors iOS HostCoreRuntime.buildUIState)
    // -------------------------------------------------------------------------

    private fun projectUIState(state: JSONObject): HostUIState? {
        val details = state.optJSONObject("details")
        if (details == null) {
            val path = state.optString("path")
            if (path.isEmpty()) return null
            val stackArr = state.optJSONArray("pageStack") ?: JSONArray()
            val navResolved = resolveNavConfig(path)
            return HostUIState(
                title = navResolved.title,
                path = path,
                pageId = state.optString("pageId").ifEmpty { activePageId },
                canBack = stackArr.length() > 1,
                nav = navResolved.nav,
                backgroundColor = "#FFFFFF",
                tabBar = currentUIState?.tabBar,
            )
        }

        val stackArr = details.optJSONArray("pageStack") ?: JSONArray()
        val lastPageId = if (stackArr.length() > 0) stackArr.optString(stackArr.length() - 1).ifEmpty { null } else null
        val currentPath = details.optString("currentPage").ifEmpty { currentUIState?.path.orEmpty() }
        val navResolved = resolveNavConfig(currentPath)

        val tabObj = details.optJSONObject("tabBar")
        val tabBar = if (tabObj != null && tabObj.optBoolean("visible", false) && !tabObj.optBoolean("custom", false)) {
            HostUIState.fromJson(JSONObject().put("tabBar", tabObj)).tabBar
        } else {
            null
        }

        val targetPageId = lastPageId ?: activePageId
        val localOverride = targetPageId?.let { pageNavOverrides[it] }
        val navOverride = details.optJSONObject("navigationBar")
        val title = localOverride?.title
            ?: navOverride?.optString("title")?.ifEmpty { null }
            ?: navResolved.title
        val bg = localOverride?.backgroundColor
            ?: navOverride?.optString("backgroundColor")?.ifEmpty { null }
            ?: navResolved.nav.backgroundColor
        val textStyle = localOverride?.textStyle
            ?: navOverride?.optString("textStyle")?.ifEmpty { null }
            ?: navResolved.nav.textStyle
        val loading = localOverride?.loading
            ?: navOverride?.optBoolean("loading", false)
            ?: false

        return HostUIState(
            title = title,
            path = currentPath,
            pageId = targetPageId,
            canBack = stackArr.length() > 1,
            nav = NavState(
                custom = navResolved.nav.custom,
                backgroundColor = bg,
                textStyle = if (textStyle.equals("white", ignoreCase = true)) "white" else "black",
                loading = loading,
            ),
            backgroundColor = "#FFFFFF",
            tabBar = tabBar,
        )
    }

    private data class ResolvedNav(
        val title: String,
        val nav: NavState,
    )

    private fun resolveNavConfig(rawPath: String): ResolvedNav {
        val normalized = rawPath.trimStart('/')
        val appWindow = manifestObj
            .optJSONObject("app")
            ?.optJSONObject("configuration")
            ?.optJSONObject("effective")
            ?.let { it.optJSONObject("window") ?: it }
            ?: JSONObject()

        var pageConfig = JSONObject()
        val pages = manifestObj.optJSONArray("pages")
        if (pages != null) {
            for (i in 0 until pages.length()) {
                val p = pages.optJSONObject(i) ?: continue
                if (p.optString("path").trimStart('/') == normalized) {
                    pageConfig = p.optJSONObject("configuration")?.optJSONObject("effective") ?: JSONObject()
                    break
                }
            }
        }

        fun mergedString(key: String, fallback: String): String {
            val fromPage = pageConfig.optString(key)
            if (fromPage.isNotEmpty()) return fromPage
            val fromApp = appWindow.optString(key)
            if (fromApp.isNotEmpty()) return fromApp
            return fallback
        }

        val title = mergedString("navigationBarTitleText", app.title)
        val navStyle = mergedString("navigationStyle", "default")
        val bgColor = mergedString("navigationBarBackgroundColor", "#FFFFFF")
        val textStyle = if (mergedString("navigationBarTextStyle", "black").equals("white", ignoreCase = true)) {
            "white"
        } else {
            "black"
        }
        return ResolvedNav(
            title = title,
            nav = NavState(
                custom = navStyle.equals("custom", ignoreCase = true),
                backgroundColor = bgColor,
                textStyle = textStyle,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // Synchronous host calls (`__tinySyncHostCall`)
    // -------------------------------------------------------------------------

    private fun handleSyncHostCall(method: String, payloadJson: String): String {
        val params = runCatching { JSONObject(payloadJson) }.getOrElse { JSONObject() }
        return try {
            val result: Any = when (method) {
                "system.info" -> hostInfo.toSystemInfoJson()
                "system.menuButton" -> hostInfo.menuButton.toJson()
                "system.setting" -> JSONObject().apply {
                    put("bluetoothEnabled", false)
                    put("locationEnabled", true)
                    put("wifiEnabled", true)
                    put("deviceOrientation", "portrait")
                }
                "account.info" -> JSONObject().put(
                    "miniProgram",
                    JSONObject().put("appId", app.id).put("envVersion", "develop").put("version", "0.1.0"),
                )
                "permissions.setting" -> authorizeSettingPayload()
                "network.type" -> JSONObject()
                    .put("networkType", readNetworkType())
                    .put("errMsg", "getNetworkType:ok")
                "battery.infoSync" -> readBatteryInfo()
                "storage.get" -> storageGet(params.optString("key"))
                "storage.set" -> storageSet(params.optString("key"), params.opt("data"))
                "storage.remove" -> storageRemove(params.optString("key"))
                "storage.clear" -> storageClear()
                "storage.info" -> storageInfo()
                "storage.batchGet" -> storageBatchGet(params.optJSONArray("keyList"))
                "storage.batchSet" -> storageBatchSet(params.optJSONArray("kvList"))
                "fs.access" -> fsAccess(params)
                "fs.readFile" -> fsReadFile(params)
                "fs.writeFile" -> fsWriteFile(params)
                "fs.appendFile" -> fsAppendFile(params)
                "fs.mkdir" -> fsMkdir(params)
                "fs.readdir" -> fsReaddir(params)
                "fs.stat" -> fsStat(params)
                "fs.unlink" -> fsUnlink(params)
                "fs.rmdir" -> fsRmdir(params)
                "fs.copyFile" -> fsCopyFile(params)
                "fs.rename" -> fsRename(params)
                "canvas.webglSync" -> handleWebGLSyncCall(params)
                else -> return JSONObject().put("error", "unsupported sync host method: $method").toString()
            }
            result.toString()
        } catch (t: Throwable) {
            JSONObject().put("error", t.message ?: t.toString()).toString()
        }
    }

    // -------------------------------------------------------------------------
    // Asynchronous platform calls (`HostAction::PlatformCall`)
    // -------------------------------------------------------------------------

    private fun handleAsyncPlatformCall(
        requestId: String,
        method: String,
        params: JSONObject,
        callerPageId: String? = null,
    ) {
        fun replyOk(result: JSONObject = JSONObject()) {
            mainHandler.post {
                if (!closed) runCatching { session?.platformResult(requestId, result = result) }
            }
        }

        fun replyError(message: String) {
            mainHandler.post {
                if (!closed) runCatching { session?.platformResult(requestId, error = message) }
            }
        }

        try {
            when (method) {
                "system.info" -> replyOk(hostInfo.toSystemInfoJson())
                "system.menuButton" -> replyOk(hostInfo.menuButton.toJson())
                "system.setting" -> replyOk(
                    JSONObject().put("wifiEnabled", true).put("locationEnabled", true).put("deviceOrientation", "portrait"),
                )
                "account.info" -> replyOk(
                    JSONObject().put(
                        "miniProgram",
                        JSONObject().put("appId", app.id).put("envVersion", "develop").put("version", "0.1.0"),
                    ),
                )
                "storage.get" -> replyOk(storageGet(params.optString("key")))
                "storage.set" -> replyOk(storageSet(params.optString("key"), params.opt("data")))
                "storage.remove" -> replyOk(storageRemove(params.optString("key")))
                "storage.clear" -> replyOk(storageClear())
                "storage.info" -> replyOk(storageInfo())
                "storage.batchGet" -> replyOk(storageBatchGet(params.optJSONArray("keyList")))
                "storage.batchSet" -> replyOk(storageBatchSet(params.optJSONArray("kvList")))
                "navigation.title" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    val newTitle = params.optString("title")
                    if (targetId != null && newTitle.isNotEmpty()) {
                        val ov = pageNavOverrides.getOrPut(targetId) { NavOverride() }
                        ov.title = newTitle
                        applyDynamicNavUpdate(targetId)
                    }
                    replyOk()
                }
                "navigation.color" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        val ov = pageNavOverrides.getOrPut(targetId) { NavOverride() }
                        val bg = params.optString("backgroundColor")
                        if (bg.isNotEmpty()) ov.backgroundColor = bg
                        val front = params.optString("frontColor")
                        if (front.isNotEmpty()) {
                            ov.textStyle = if (front.equals("#ffffff", ignoreCase = true) || front.equals("#fff", ignoreCase = true) || front.equals("white", ignoreCase = true)) {
                                "white"
                            } else {
                                "black"
                            }
                        }
                        applyDynamicNavUpdate(targetId, animation = parseNavAnimation(params.optJSONObject("animation")))
                    }
                    replyOk()
                }
                "navigation.loading" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        val ov = pageNavOverrides.getOrPut(targetId) { NavOverride() }
                        ov.loading = params.optBoolean("visible", false)
                        applyDynamicNavUpdate(targetId)
                    }
                    replyOk()
                }
                "page.scrollTo" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        val scrollTop = if (params.has("scrollTop") && !params.isNull("scrollTop")) {
                            params.optDouble("scrollTop", 0.0)
                        } else null
                        val duration = params.optInt("duration", 300)
                        val selector = params.optString("selector").ifEmpty { null }
                        val offsetTop = params.optDouble("offsetTop", 0.0)
                        surfaces[targetId]?.scrollTo(scrollTop, duration, selector, offsetTop)
                    }
                    replyOk()
                }
                "page.backgroundColor" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        mainHandler.post {
                            if (!closed) applyPageBackgroundUpdate(targetId, params)
                        }
                    }
                    replyOk()
                }
                "page.backgroundTextStyle" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        val style = params.optString("textStyle", "dark")
                        mainHandler.post {
                            if (!closed) applyPageTextStyleUpdate(targetId, style)
                        }
                    }
                    replyOk()
                }
                "page.hideHomeButton" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        mainHandler.post {
                            if (!closed) {
                                pageHomeButtonHidden.add(targetId)
                                applyDynamicNavUpdate(targetId)
                            }
                        }
                    }
                    replyOk()
                }
                "page.orientation" -> {
                    val targetId = callerPageId?.ifEmpty { null } ?: activePageId
                    if (targetId != null) {
                        val orient = params.optString("orientation", "portrait")
                        mainHandler.post {
                            if (!closed) applyPageOrientationUpdate(targetId, orient)
                        }
                    }
                    replyOk()
                }
                "page.setWindowSize" -> {
                    val w = params.optDouble("width", 0.0)
                    val h = params.optDouble("height", 0.0)
                    if (w > 0.0 && h > 0.0) {
                        updateWindowSize(w, h)
                    }
                    replyOk()
                }
                "page.confirmUnload" -> {
                    val msg = params.optString("message", "").ifEmpty { "确定离开当前页面？" }
                    showUnloadConfirmDialog(msg) { confirmed ->
                        replyOk(JSONObject().put("confirm", confirmed))
                    }
                }
                "keyboard.hide" -> {
                    activePageId?.let { surfaces[it]?.dismissKeyboard() }
                    replyOk()
                }
                "clipboard.set" -> {
                    val data = params.optString("data", "")
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("tiny", data))
                    replyOk(JSONObject().put("data", data))
                }
                "clipboard.get" -> {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    replyOk(JSONObject().put("data", text))
                }
                "battery.get", "battery.infoSync" -> replyOk(readBatteryInfo())
                "network.type" -> replyOk(JSONObject().put("networkType", readNetworkType()))
                "network.request" -> executeHttpRequest(requestId, params)
                "network.abortTask" -> {
                    val taskId = params.optString("taskId")
                    activeHttpCalls.remove(taskId)?.cancel()
                    replyOk()
                }
                "device.vibrate" -> {
                    val longVibrate = params.optString("type").equals("heavy", ignoreCase = true) ||
                        params.optBoolean("long", false)
                    vibrate(if (longVibrate) 400L else 15L)
                    replyOk()
                }
                "toast.show" -> {
                    val title = params.optString("title", "")
                    val duration = params.optInt("duration", 1500)
                    mainHandler.post {
                        activeToast?.cancel()
                        val toast = Toast.makeText(
                            context,
                            title,
                            if (duration > 2000) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                        )
                        activeToast = toast
                        toast.show()
                    }
                    replyOk()
                }
                "ui.loading" -> {
                    val title = params.optString("title", "加载中")
                    mainHandler.post {
                        activeToast?.cancel()
                        val toast = Toast.makeText(context, title, Toast.LENGTH_SHORT)
                        activeToast = toast
                        toast.show()
                    }
                    replyOk()
                }
                "ui.hideLoading" -> {
                    mainHandler.post { activeToast?.cancel() }
                    replyOk()
                }
                "ui.modal" -> {
                    showNativeModal(params, onConfirm = { confirm, cancel ->
                        replyOk(JSONObject().put("confirm", confirm).put("cancel", cancel))
                    })
                }
                "ui.actionSheet" -> {
                    showNativeActionSheet(params, onResult = { tapIndex, err ->
                        if (err != null) replyError(err) else replyOk(JSONObject().put("tapIndex", tapIndex))
                    })
                }
                "fs.access" -> replyOk(fsAccess(params))
                "fs.readFile" -> replyOk(fsReadFile(params))
                "fs.writeFile" -> replyOk(fsWriteFile(params))
                "fs.appendFile" -> replyOk(fsAppendFile(params))
                "fs.mkdir" -> replyOk(fsMkdir(params))
                "fs.readdir" -> replyOk(fsReaddir(params))
                "fs.stat" -> replyOk(fsStat(params))
                "fs.unlink" -> replyOk(fsUnlink(params))
                "fs.rmdir" -> replyOk(fsRmdir(params))
                "fs.copyFile" -> replyOk(fsCopyFile(params))
                "fs.rename" -> replyOk(fsRename(params))
                "device.exitMiniProgram" -> {
                    replyOk()
                    mainHandler.post { onExitRequest?.invoke() }
                }
                "device.restartMiniProgram" -> {
                    replyOk()
                    mainHandler.post { onRestartRequest?.invoke() }
                }
                "settings.get" -> replyOk(JSONObject().put("authSetting", JSONObject()))
                "permissions.setting" -> replyOk(authorizeSettingPayload())
                "login" -> replyOk(JSONObject().put("code", "tiny-android-dev-code"))
                "identity.checkSession" -> replyOk(JSONObject().put("ok", true))
                "update.check" -> replyOk(JSONObject().put("hasUpdate", false))
                else -> replyError("unimplemented Android host API: $method")
            }
        } catch (t: Throwable) {
            replyError(t.message ?: t.toString())
        }
    }

    // -------------------------------------------------------------------------
    // Storage helpers
    // -------------------------------------------------------------------------

    private fun storageGet(key: String): JSONObject {
        if (!prefs.contains(key)) return JSONObject().put("found", false)
        val raw = prefs.getString(key, null) ?: return JSONObject().put("found", false)
        val decoded = runCatching { JSONObject(raw).opt("v") }.getOrElse { raw }
        return JSONObject().put("found", true).put("data", decoded)
    }

    private fun storageSet(key: String, data: Any?): JSONObject {
        val wrapped = JSONObject().put("v", data ?: JSONObject.NULL).toString()
        prefs.edit().putString(key, wrapped).apply()
        return JSONObject()
    }

    private fun storageRemove(key: String): JSONObject {
        prefs.edit().remove(key).apply()
        return JSONObject()
    }

    private fun storageClear(): JSONObject {
        prefs.edit().clear().apply()
        return JSONObject()
    }

    private fun storageInfo(): JSONObject {
        val all = prefs.all
        val keys = JSONArray()
        var bytes = 0
        for ((k, v) in all) {
            keys.put(k)
            bytes += k.toByteArray().size + (v?.toString()?.toByteArray()?.size ?: 0)
        }
        return JSONObject()
            .put("keys", keys)
            .put("currentSize", (bytes / 1024).coerceAtLeast(if (bytes > 0) 1 else 0))
            .put("limitSize", MAX_STORAGE_BYTES / 1024)
    }

    private fun storageBatchGet(keyList: JSONArray?): JSONObject {
        val out = JSONArray()
        if (keyList != null) {
            for (i in 0 until keyList.length()) {
                val res = storageGet(keyList.optString(i))
                out.put(if (res.optBoolean("found")) res.opt("data") else JSONObject.NULL)
            }
        }
        return JSONObject().put("dataList", out)
    }

    private fun storageBatchSet(kvList: JSONArray?): JSONObject {
        if (kvList != null) {
            val editor = prefs.edit()
            for (i in 0 until kvList.length()) {
                val item = kvList.optJSONObject(i) ?: continue
                val key = item.optString("key")
                if (key.isEmpty()) continue
                editor.putString(key, JSONObject().put("v", item.opt("data") ?: JSONObject.NULL).toString())
            }
            editor.apply()
        }
        return JSONObject()
    }

    // -------------------------------------------------------------------------
    // Virtual FileSystem helpers
    // -------------------------------------------------------------------------

    private fun resolveFsFile(rawPath: String): File {
        val cleaned = rawPath
            .removePrefix("wxfile://usr")
            .removePrefix("wxfile://")
            .trimStart('/')
        val resolved = File(fsRoot, cleaned).canonicalFile
        val rootCanonical = fsRoot.canonicalFile
        require(resolved.path.startsWith(rootCanonical.path)) { "Path escapes app sandbox: $rawPath" }
        return resolved
    }

    private fun authorizeSettingPayload(): JSONObject = defaultAuthorizeSetting()

    private fun fsAccess(params: JSONObject): JSONObject {
        val raw = params.optString("path").ifEmpty { params.optString("filePath") }
        val file = resolveFsFile(raw)
        check(file.exists()) { "no such file or directory: $raw" }
        return JSONObject()
    }

    private fun fsReadFile(params: JSONObject): JSONObject {
        val raw = params.optString("filePath").ifEmpty { params.optString("path") }
        val file = resolveFsFile(raw)
        check(file.isFile) { "file not found: $raw" }
        val encoding = params.optString("encoding", "utf8").lowercase()
        val data = if (encoding == "base64") TinyBase64.encode(file.readBytes()) else file.readText(Charsets.UTF_8)
        return JSONObject().put("data", data)
    }

    private fun fsWriteFile(params: JSONObject): JSONObject {
        val raw = params.optString("filePath").ifEmpty { params.optString("path") }
        val file = resolveFsFile(raw)
        file.parentFile?.mkdirs()
        val encoding = params.optString("encoding", "utf8").lowercase()
        val rawData = params.optString("data", "")
        if (encoding == "base64") file.writeBytes(TinyBase64.decode(rawData)) else file.writeText(rawData, Charsets.UTF_8)
        return JSONObject()
    }

    private fun fsAppendFile(params: JSONObject): JSONObject {
        val raw = params.optString("filePath").ifEmpty { params.optString("path") }
        val file = resolveFsFile(raw)
        file.parentFile?.mkdirs()
        file.appendText(params.optString("data", ""), Charsets.UTF_8)
        return JSONObject()
    }

    private fun fsMkdir(params: JSONObject): JSONObject {
        val raw = params.optString("dirPath").ifEmpty { params.optString("path") }
        val dir = resolveFsFile(raw)
        if (params.optBoolean("recursive", false)) dir.mkdirs() else dir.mkdir()
        return JSONObject()
    }

    private fun fsReaddir(params: JSONObject): JSONObject {
        val raw = params.optString("dirPath").ifEmpty { params.optString("path") }
        val dir = resolveFsFile(raw)
        check(dir.isDirectory) { "not a directory: $raw" }
        return JSONObject().put("files", JSONArray(dir.list()?.toList().orEmpty()))
    }

    private fun fsStat(params: JSONObject): JSONObject {
        val raw = params.optString("path").ifEmpty { params.optString("filePath") }
        val file = resolveFsFile(raw)
        check(file.exists()) { "no such file: $raw" }
        return JSONObject().put(
            "stats",
            JSONObject().apply {
                put("size", file.length())
                put("lastAccessedTime", file.lastModified() / 1000L)
                put("lastModifiedTime", file.lastModified() / 1000L)
                put("isDirectory", file.isDirectory)
                put("isFile", file.isFile)
            },
        )
    }

    private fun fsUnlink(params: JSONObject): JSONObject {
        val raw = params.optString("filePath").ifEmpty { params.optString("path") }
        val file = resolveFsFile(raw)
        check(file.delete()) { "failed to unlink: $raw" }
        return JSONObject()
    }

    private fun fsRmdir(params: JSONObject): JSONObject {
        val raw = params.optString("dirPath").ifEmpty { params.optString("path") }
        val dir = resolveFsFile(raw)
        val ok = if (params.optBoolean("recursive", false)) dir.deleteRecursively() else dir.delete()
        check(ok) { "failed to rmdir: $raw" }
        return JSONObject()
    }

    private fun fsCopyFile(params: JSONObject): JSONObject {
        val src = resolveFsFile(params.optString("srcPath"))
        val dst = resolveFsFile(params.optString("destPath"))
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = true)
        return JSONObject()
    }

    private fun fsRename(params: JSONObject): JSONObject {
        val oldFile = resolveFsFile(params.optString("oldPath"))
        val newFile = resolveFsFile(params.optString("newPath"))
        newFile.parentFile?.mkdirs()
        check(oldFile.renameTo(newFile)) { "rename failed" }
        return JSONObject()
    }

    // -------------------------------------------------------------------------
    // Network / UI / Device helpers
    // -------------------------------------------------------------------------

    private fun executeHttpRequest(requestId: String, params: JSONObject) {
        val url = params.optString("url")
        val method = params.optString("method", "GET").uppercase()
        val taskId = params.optString("taskId").ifEmpty { requestId }
        val headersObj = params.optJSONObject("header") ?: JSONObject()

        val builder = Request.Builder().url(url)
        var contentType = "application/json"
        val keys = headersObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = headersObj.optString(k)
            if (k.equals("content-type", ignoreCase = true)) contentType = v
            builder.addHeader(k, v)
        }

        val body = if (method == "GET" || method == "HEAD") {
            null
        } else {
            params.opt("data")?.toString().orEmpty().toRequestBody(contentType.toMediaTypeOrNull())
        }
        builder.method(method, body)

        val call = httpClient.newCall(builder.build())
        activeHttpCalls[taskId] = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                activeHttpCalls.remove(taskId)
                mainHandler.post {
                    if (!closed) {
                        runCatching { session?.platformResult(requestId, error = e.message ?: "request failed") }
                    }
                }
            }

            override fun onResponse(call: Call, response: Response) {
                activeHttpCalls.remove(taskId)
                response.use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    val respHeaders = JSONObject()
                    for (name in resp.headers.names()) {
                        respHeaders.put(name, resp.headers[name])
                    }
                    val dataType = params.optString("dataType", "json")
                    val parsedData: Any = if (dataType.equals("json", ignoreCase = true)) {
                        runCatching { JSONObject(respText) }
                            .recoverCatching { JSONArray(respText) }
                            .getOrDefault(respText)
                    } else {
                        respText
                    }
                    val result = JSONObject().apply {
                        put("statusCode", resp.code)
                        put("header", respHeaders)
                        put("data", parsedData)
                    }
                    mainHandler.post {
                        if (!closed) {
                            runCatching { session?.platformResult(requestId, result = result) }
                        }
                    }
                }
            }
        })
    }

    private fun showNativeModal(params: JSONObject, onConfirm: (confirm: Boolean, cancel: Boolean) -> Unit) {
        mainHandler.post {
            if (closed) return@post
            val title = params.optString("title", "")
            val content = params.optString("content", "")
            val showCancel = params.optBoolean("showCancel", true)
            val confirmText = params.optString("confirmText", "确定").ifEmpty { "确定" }
            val cancelText = params.optString("cancelText", "取消").ifEmpty { "取消" }

            var replied = false
            fun finish(confirm: Boolean, cancel: Boolean) {
                if (replied) return
                replied = true
                onConfirm(confirm, cancel)
            }

            val builder = AlertDialog.Builder(context)
                .setTitle(title.ifEmpty { null })
                .setMessage(content)
                .setPositiveButton(confirmText) { _, _ -> finish(true, false) }
                .setOnCancelListener { finish(false, true) }
            if (showCancel) {
                builder.setNegativeButton(cancelText) { _, _ -> finish(false, true) }
            }
            runCatching { builder.show() }.onFailure { finish(true, false) }
        }
    }

    private fun showNativeActionSheet(params: JSONObject, onResult: (tapIndex: Int, error: String?) -> Unit) {
        mainHandler.post {
            if (closed) return@post
            val arr = params.optJSONArray("itemList") ?: JSONArray()
            val items = Array(arr.length()) { arr.optString(it) }
            var replied = false
            fun finish(idx: Int, err: String?) {
                if (replied) return
                replied = true
                onResult(idx, err)
            }
            runCatching {
                AlertDialog.Builder(context)
                    .setItems(items) { _, which -> finish(which, null) }
                    .setOnCancelListener { finish(-1, "showActionSheet:fail cancel") }
                    .show()
            }.onFailure { finish(-1, it.message ?: "showActionSheet failed") }
        }
    }

    private fun readBatteryInfo(): JSONObject {
        val intent = context.registerReceiver(null, IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 100
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return JSONObject().put("level", pct).put("isCharging", charging)
    }

    private fun readNetworkType(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
        val network = cm.activeNetwork ?: return "none"
        val caps = cm.getNetworkCapabilities(network) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4g"
            else -> "unknown"
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate(durationMs: Long) {
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vibrator.vibrate(durationMs)
            }
        }
    }

    private fun handleWebGLSyncCall(params: JSONObject): JSONObject {
        val targetPageId = params.optString("pageId").ifEmpty { activePageId.orEmpty() }
        val skyline = surfaces[targetPageId] as? SkylineRenderSurface
        if (skyline != null) {
            return skyline.webglSync(params)
        }
        val canvasId = params.optString("canvasId").ifEmpty { "canvas" }
        val validator = webViewWebGLValidator ?: synchronized(this) {
            webViewWebGLValidator ?: SkylineWebGLRenderer(headless = true).also {
                webViewWebGLValidator = it
            }
        }
        return validator.syncQuery("$targetPageId:$canvasId", params, null)
    }

    private fun dispatchCanvasPayload(payload: String) {
        val parsed = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val targetPageId = parsed.optString("pageId").ifEmpty { activePageId.orEmpty() }
        if (parsed.optString("kind") == "release") {
            val canvasId = parsed.optString("canvasId")
            if (canvasId.isNotEmpty()) {
                webViewWebGLValidator?.releaseCanvas("$targetPageId:$canvasId")
            }
        }
        surfaces[targetPageId]?.receiveCanvas(payload)
    }

    private fun findReusableSkylineSession(isCustomNav: Boolean): SkylineWindowSession? {
        val currentId = activePageId ?: return null
        if (deferredDestroyIds.contains(currentId)) return null
        val sky = surfaces[currentId] as? SkylineRenderSurface ?: return null
        if (sky.session.isDisposed) return null
        if (pageContainers[currentId]?.isCustomNavigation != isCustomNav) return null
        return sky.session
    }

    private fun flushSkylineTraceSpans() {
        val spans = SkylineEnginePool.drainTraceSpans()
        if (spans.length() > 0) {
            runCatching { session?.recordTraceSpans("skyline-core", spans) }
        }
    }

    private fun findActivity(ctx: Context): Activity? {
        var cur: Context? = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return cur as? Activity
    }

    private fun applyActivityOrientation(orientation: String) {
        val activity = findActivity(context) ?: return
        val requested = when (orientation.lowercase()) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_USER
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (activity.requestedOrientation != requested) {
            activity.requestedOrientation = requested
        }
    }

    private fun resolvePageShellConfig(rawPath: String): PageShellConfig {
        val normalized = rawPath.trimStart('/')
        val appWindow = manifestObj
            .optJSONObject("app")
            ?.optJSONObject("configuration")
            ?.optJSONObject("effective")
            ?.let { it.optJSONObject("window") ?: it }
            ?: JSONObject()
        var pageConfig = JSONObject()
        val pages = manifestObj.optJSONArray("pages")
        if (pages != null) {
            for (i in 0 until pages.length()) {
                val p = pages.optJSONObject(i) ?: continue
                if (p.optString("path").trimStart('/') == normalized) {
                    pageConfig = p.optJSONObject("configuration")?.optJSONObject("effective") ?: JSONObject()
                    break
                }
            }
        }
        fun mergedString(key: String, fallback: String): String {
            val fromPage = pageConfig.optString(key)
            if (fromPage.isNotEmpty()) return fromPage
            val fromApp = appWindow.optString(key)
            if (fromApp.isNotEmpty()) return fromApp
            return fallback
        }
        fun mergedBool(key: String, fallback: Boolean): Boolean {
            if (pageConfig.has(key)) return pageConfig.optBoolean(key, fallback)
            if (appWindow.has(key)) return appWindow.optBoolean(key, fallback)
            return fallback
        }
        val bg = mergedString("backgroundColor", "#ffffff")
        val bgTop = mergedString("backgroundColorTop", bg)
        val bgBottom = mergedString("backgroundColorBottom", bg)
        val textStyle = if (mergedString("backgroundTextStyle", "dark").equals("light", ignoreCase = true)) {
            "light"
        } else {
            "dark"
        }
        val rawOrient = mergedString("pageOrientation", "portrait").lowercase()
        val orientation = if (rawOrient == "landscape" || rawOrient == "auto") rawOrient else "portrait"
        val reachDist = when {
            pageConfig.has("onReachBottomDistance") -> pageConfig.optDouble("onReachBottomDistance", 50.0)
            appWindow.has("onReachBottomDistance") -> appWindow.optDouble("onReachBottomDistance", 50.0)
            else -> 50.0
        }.coerceAtLeast(0.0).toFloat()
        val homeBtn: Boolean? = when {
            pageConfig.has("homeButton") -> pageConfig.optBoolean("homeButton")
            appWindow.has("homeButton") -> appWindow.optBoolean("homeButton")
            else -> null
        }
        return PageShellConfig(
            enablePullDownRefresh = mergedBool("enablePullDownRefresh", false),
            onReachBottomDistance = reachDist,
            disableScroll = mergedBool("disableScroll", false),
            backgroundColor = bg,
            backgroundColorTop = bgTop,
            backgroundColorBottom = bgBottom,
            backgroundTextStyle = textStyle,
            pageOrientation = orientation,
            homeButton = homeBtn,
        )
    }

    private fun isTabPage(rawPath: String): Boolean {
        val normalized = rawPath.trimStart('/')
        val list = manifestObj
            .optJSONObject("app")
            ?.optJSONObject("configuration")
            ?.optJSONObject("effective")
            ?.optJSONObject("tabBar")
            ?.optJSONArray("list")
            ?: return false
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("pagePath").trimStart('/') == normalized) return true
        }
        return false
    }

    private fun shouldShowHomeButton(pageId: String, path: String, canBack: Boolean): Boolean {
        if (pageHomeButtonHidden.contains(pageId)) return false
        pageShellConfigs[pageId]?.homeButton?.let { return it }
        val normalized = path.trimStart('/')
        val firstNorm = app.firstPage.trimStart('/')
        return !canBack && !isTabPage(normalized) && normalized != firstNorm
    }

    private fun parseNavAnimation(animObj: JSONObject?): NavColorAnimation? {
        if (animObj == null) return null
        val duration = animObj.optInt("duration", 0)
        if (duration <= 0) return null
        val timing = animObj.optString("timingFunc", "linear").ifEmpty { "linear" }
        return NavColorAnimation(durationMs = duration, timingFunc = timing)
    }

    private fun applyPageBackgroundUpdate(pageId: String, params: JSONObject) {
        val prev = pageShellConfigs[pageId] ?: PageShellConfig()
        val bg = params.optString("backgroundColor").ifEmpty { prev.backgroundColor }
        val hasNewBg = params.optString("backgroundColor").isNotEmpty()
        val top = params.optString("backgroundColorTop").ifEmpty { if (hasNewBg) bg else prev.backgroundColorTop }
        val bottom = params.optString("backgroundColorBottom").ifEmpty { if (hasNewBg) bg else prev.backgroundColorBottom }
        val next = prev.copy(
            backgroundColor = bg,
            backgroundColorTop = top,
            backgroundColorBottom = bottom,
        )
        pageShellConfigs[pageId] = next
        surfaces[pageId]?.applyPageConfig(next)
        pageContainers[pageId]?.setPageBackgroundColor(TinyColorUtils.parseHex(next.backgroundColor))
    }

    private fun applyPageTextStyleUpdate(pageId: String, style: String) {
        val prev = pageShellConfigs[pageId] ?: PageShellConfig()
        val normalized = if (style.equals("light", ignoreCase = true)) "light" else "dark"
        val next = prev.copy(backgroundTextStyle = normalized)
        pageShellConfigs[pageId] = next
        surfaces[pageId]?.applyPageConfig(next)
    }

    private fun applyPageOrientationUpdate(pageId: String, orientation: String) {
        val prev = pageShellConfigs[pageId] ?: PageShellConfig()
        val lower = orientation.lowercase()
        val normalized = if (lower == "landscape" || lower == "auto") lower else "portrait"
        val next = prev.copy(pageOrientation = normalized)
        pageShellConfigs[pageId] = next
        if (pageId == activePageId) {
            applyActivityOrientation(normalized)
        }
    }

    private fun showUnloadConfirmDialog(message: String, onDone: (Boolean) -> Unit) {
        mainHandler.post {
            if (closed) {
                onDone(false)
                return@post
            }
            var replied = false
            fun finish(confirm: Boolean) {
                if (replied) return
                replied = true
                onDone(confirm)
            }
            runCatching {
                AlertDialog.Builder(context)
                    .setMessage(message)
                    .setPositiveButton("确定") { _, _ -> finish(true) }
                    .setNegativeButton("取消") { _, _ -> finish(false) }
                    .setOnCancelListener { finish(false) }
                    .show()
            }.onFailure { finish(true) }
        }
    }

    private fun applyDynamicNavUpdate(pageId: String, animation: NavColorAnimation? = null) {
        val base = currentUIState ?: return
        if (base.pageId != pageId && activePageId != pageId) return
        val ov = pageNavOverrides[pageId]
        val updatedNav = base.nav.copy(
            backgroundColor = ov?.backgroundColor ?: base.nav.backgroundColor,
            textStyle = ov?.textStyle ?: base.nav.textStyle,
            loading = ov?.loading ?: base.nav.loading,
        )
        val updated = base.copy(
            title = ov?.title ?: base.title,
            nav = updatedNav,
        )
        currentUIState = updated
        pageContainerForNav(pageId)?.updateNav(
            updated.nav,
            updated.title,
            updated.canBack,
            showHome = shouldShowHomeButton(pageId, updated.path, updated.canBack),
            animation = animation,
        )
        onUIState?.invoke(updated)
    }

    private fun writeSmokeResult(pageId: String) {
        val result = JSONObject().apply {
            put("ok", true)
            put("appId", app.id)
            put("pageId", pageId)
            put("path", currentUIState?.path.orEmpty())
            put("title", currentUIState?.title.orEmpty())
            put("pageStack", JSONArray(session?.pageStack().orEmpty()))
        }
        Log.i(TAG, "TINY_SMOKE_RESULT $result")
        runCatching {
            val outDir = context.getExternalFilesDir(null) ?: context.filesDir
            File(outDir, "smoke-result.json").writeText(result.toString(2))
        }
    }

    private fun reportError(message: String) {
        Log.e(TAG, "[${app.id}] $message")
        onError?.invoke(message)
    }
}
