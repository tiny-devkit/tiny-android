package com.tinydevkit.tinykit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.tinydevkit.tinykit.rendering.TinyPageStackHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Public controller for one running mini-program instance on Android.
 * Mirrors iOS `TinyProgram.swift`.
 */
class TinyProgram(
    private val context: Context,
    initialApp: AppInfo,
    private var assetProvider: TinyAssetProvider,
    private val smoke: Boolean = false,
    private var traceOnLaunch: Boolean = false,
) {
    var app: AppInfo = initialApp
        private set

    val systemInfo: HostSystemInfo = HostSystemInfo.current(context)

    private val _uiState = MutableStateFlow<HostUIState?>(null)
    val uiState: StateFlow<HostUIState?> = _uiState.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _exitRequested = MutableStateFlow(false)
    val exitRequested: StateFlow<Boolean> = _exitRequested.asStateFlow()

    private val _isTracing = MutableStateFlow(false)
    val isTracing: StateFlow<Boolean> = _isTracing.asStateFlow()

    private var nativeRuntime: HostCoreRuntime? = null
    private var nativeContainer: TinyPageStackHost? = null
    private var started = false
    private var closed = false
    private var lastVisible = true

    val isClosed: Boolean get() = closed

    fun makeNativeView(): TinyPageStackHost {
        nativeContainer?.let { existing ->
            (existing.parent as? android.view.ViewGroup)?.removeView(existing)
            return existing
        }
        val container = TinyPageStackHost(context).apply {
            onViewportChanged = { widthDp, heightDp ->
                nativeRuntime?.updateWindowSize(widthDp, heightDp)
            }
        }
        nativeContainer = container
        startIfNeeded()
        return container
    }

    fun startIfNeeded() {
        if (started || closed) return
        started = true
        val container = nativeContainer ?: return
        val runtime = HostCoreRuntime(
            context = context,
            app = app,
            assetProvider = assetProvider,
            stackHost = container,
            smoke = smoke,
            traceOnLaunch = traceOnLaunch,
            initialHostInfo = systemInfo,
        )
        nativeRuntime = runtime
        if (traceOnLaunch) _isTracing.value = true

        runtime.onExitRequest = { _exitRequested.value = true }
        runtime.onRestartRequest = { reload() }
        runtime.onUIState = { state ->
            _uiState.value = state
            _loading.value = false
        }
        runtime.onReady = {
            _loading.value = false
        }
        runtime.onError = { message ->
            _errorMessage.value = message
            _loading.value = false
        }

        try {
            runtime.start()
        } catch (t: Throwable) {
            _errorMessage.value = t.message ?: t.toString()
            _loading.value = false
        }
    }

    fun back() {
        nativeRuntime?.back()
    }

    fun switchTab(index: Int) {
        nativeRuntime?.switchTab(index)
    }

    fun reLaunchHome() {
        nativeRuntime?.reLaunchHome()
    }

    fun startTrace() {
        nativeRuntime?.startTrace()
        _isTracing.value = true
    }

    fun stopTrace() {
        nativeRuntime?.stopTrace()
        _isTracing.value = false
    }

    fun exportTraceJson(): String = nativeRuntime?.exportTraceJson() ?: """{"traceEvents":[]}"""

    fun setVisible(visible: Boolean) {
        if (closed || visible == lastVisible) return
        lastVisible = visible
        nativeRuntime?.setVisible(visible)
    }

    fun loadAssetBitmap(relativePath: String): Bitmap? {
        val clean = relativePath.trimStart('/')
        return assetProvider.openAppStream(app.id, "assets/$clean")?.use { stream ->
            BitmapFactory.decodeStream(stream)
        }
    }

    fun reload(
        newApp: AppInfo? = null,
        newAssetProvider: TinyAssetProvider? = null,
        newTraceOnLaunch: Boolean? = null,
    ) {
        if (closed) return
        if (newApp != null) app = newApp
        if (newAssetProvider != null) assetProvider = newAssetProvider
        traceOnLaunch = newTraceOnLaunch ?: _isTracing.value
        nativeRuntime?.close()
        nativeRuntime = null
        _isTracing.value = false
        _errorMessage.value = null
        _loading.value = true
        started = false
        nativeContainer?.clearAll()
        startIfNeeded()
    }

    fun closeAndExportTrace(): String? {
        if (closed) return null
        val exported = if (_isTracing.value) {
            nativeRuntime?.closeAndExportTrace()
        } else {
            null
        }
        close()
        return exported
    }

    fun close() {
        if (closed) return
        closed = true
        _isTracing.value = false
        nativeRuntime?.close()
        nativeRuntime = null
        (nativeContainer?.parent as? android.view.ViewGroup)?.removeView(nativeContainer)
        nativeContainer = null
    }
}
