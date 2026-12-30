package com.tinydevkit.tinykit.service

import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface V8NativeCallback {
    fun onHostCall(name: String, args: Array<String>): String?
    fun onBinaryCall(pageId: String, data: ByteArray)
}

internal object V8Native {
    init {
        System.loadLibrary("c++_shared")
        System.loadLibrary("v8android")
        System.loadLibrary("tiny_v8_jni")
    }

    @JvmStatic
    external fun nativeCachedDataVersionTag(): Int

    @JvmStatic
    external fun nativeCreate(
        callback: V8NativeCallback,
        enableSyncHostCall: Boolean,
        enableSkylineBridge: Boolean,
    ): Long

    @JvmStatic
    external fun nativeSetJsonGlobal(handle: Long, name: String, json: String)

    @JvmStatic
    external fun nativeEvaluate(
        handle: Long,
        source: String,
        sourceUrl: String,
        cachedData: ByteArray?,
        produceCodeCache: Boolean,
    ): ByteArray?

    @JvmStatic
    external fun nativeCallReceiveFrame(handle: Long, frameJson: String)

    @JvmStatic
    external fun nativeCallFireTimer(handle: Long, timerId: Int)

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}

/**
 * V8 11.0 JIT-backed mini-program service thread runtime (`libv8android.so` + `libtiny_v8_jni.so`).
 *
 * - Runs on a dedicated single-threaded executor for strict V8 Isolate thread affinity.
 * - Uses native `v8::JSON::Parse` for zero-codegen `app-data.json` injection.
 * - Persists V8 Code Cache (`v8::ScriptCompiler::CreateCodeCache`) for `service-engine.js`
 *   to disk so repeat launches skip JS parsing & bytecode compilation.
 * - Caches `globalThis.__tinyReceiveFrame` / `globalThis.__tinyFireTimer` as `v8::Global<v8::Function>`
 *   in C++ so every bridge frame and timer fires directly without `eval`.
 * - Supports direct `Uint8Array` / `ArrayBuffer` zero-base64 transfer for Skyline binary ops.
 */
class V8ServiceEngine(
    private val codeCacheDir: File? = null,
    private val textMeasurer: (font: String, text: String) -> String = AndroidCanvasTextMetrics::measureJson,
) : JsServiceRuntime {

    companion object {
        private const val TAG = "TinyV8"
        private val cacheWriteExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tiny-v8-codecache-io").apply { isDaemon = true }
        }
    }

    override var onFrame: ((String) -> Unit)? = null
    override var onLog: ((String, String) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onCanvas: ((String) -> Unit)? = null

    private var jsExecutor: ExecutorService? = null
    private var timerExecutor: ScheduledExecutorService? = null
    private val timers = ConcurrentHashMap<Int, ScheduledFuture<*>>()
    private val stopped = AtomicBoolean(false)
    private val pendingFrames = ArrayDeque<String>()

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var ready = false

    override fun start(
        engineSource: String,
        appDataJson: String,
        hostInfoJson: String,
        syncHostCall: ((method: String, payloadJson: String) -> String)?,
        skylineBridge: SkylineServiceBridgeHandler?,
    ) {
        stop()
        stopped.set(false)
        ready = false

        val exec = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tiny-v8-service").apply { isDaemon = true }
        }
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "tiny-v8-timers").apply { isDaemon = true }
        }
        jsExecutor = exec
        timerExecutor = scheduler

        val callback = createCallback(syncHostCall, skylineBridge)

        exec.execute {
            if (stopped.get()) return@execute
            try {
                val startNs = System.nanoTime()
                val h = V8Native.nativeCreate(
                    callback = callback,
                    enableSyncHostCall = syncHostCall != null,
                    enableSkylineBridge = skylineBridge != null,
                )
                handle = h

                // Minimal global/console bootstrap before service-engine.js installs full shims
                V8Native.nativeEvaluate(
                    handle = h,
                    source = """
                    globalThis.global = globalThis;
                    if (typeof globalThis.console !== 'object' || globalThis.console === null) {
                      var __fmt = function(v) {
                        if (typeof v === 'string') return v;
                        if (v instanceof Error) return v.stack || v.message || String(v);
                        try { var s = JSON.stringify(v); if (s !== undefined) return s; } catch (_) {}
                        return String(v);
                      };
                      var __emit = function(lvl) {
                        return function() {
                          var parts = [];
                          for (var i = 0; i < arguments.length; i++) parts.push(__fmt(arguments[i]));
                          try { __tinyLog(lvl, parts.join(' ')); } catch (_) {}
                        };
                      };
                      globalThis.console = {
                        log: __emit('log'),
                        info: __emit('info'),
                        warn: __emit('warn'),
                        error: __emit('error'),
                        debug: __emit('debug'),
                        trace: __emit('trace')
                      };
                    }
                    """.trimIndent(),
                    sourceUrl = "tiny-bootstrap.js",
                    cachedData = null,
                    produceCodeCache = false,
                )
                V8Native.nativeSetJsonGlobal(h, "__TINY_ANDROID__", hostInfoJson)
                V8Native.nativeSetJsonGlobal(h, "__TINY_ANDROID_APP__", appDataJson)

                val cacheFile = resolveCodeCacheFile("service-engine.js", engineSource)
                val existingCache = cacheFile?.takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
                val evalStartNs = System.nanoTime()
                val freshCache = V8Native.nativeEvaluate(
                    handle = h,
                    source = engineSource,
                    sourceUrl = "service-engine.js",
                    cachedData = existingCache,
                    produceCodeCache = cacheFile != null,
                )
                val evalMs = (System.nanoTime() - evalStartNs) / 1_000_000L
                val totalMs = (System.nanoTime() - startNs) / 1_000_000L
                val cacheHit = existingCache != null && freshCache == null
                Log.i(
                    TAG,
                    "V8 service ready total=${totalMs}ms eval=${evalMs}ms codeCache=${if (cacheHit) "HIT" else "MISS"}",
                )
                if (cacheFile != null && freshCache != null && freshCache.isNotEmpty()) {
                    writeCodeCacheAsync(cacheFile, freshCache)
                }

                ready = true
                while (pendingFrames.isNotEmpty() && !stopped.get()) {
                    val frame = pendingFrames.removeFirst()
                    deliverFrameOnJsThread(h, frame)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "V8 service start failed", t)
                if (!stopped.get()) {
                    val root = t.cause ?: t
                    onError?.invoke("V8 service start failed: ${root.message ?: root}")
                }
            }
        }
    }

    override fun receiveFrame(frameJson: String) {
        val exec = jsExecutor ?: return
        if (stopped.get()) return
        exec.execute {
            if (stopped.get()) return@execute
            val h = handle
            if (!ready || h == 0L) {
                pendingFrames.addLast(frameJson)
                return@execute
            }
            deliverFrameOnJsThread(h, frameJson)
        }
    }

    override fun stop() {
        if (stopped.getAndSet(true) && handle == 0L && jsExecutor == null) return
        ready = false
        for (future in timers.values) {
            future.cancel(false)
        }
        timers.clear()
        timerExecutor?.shutdownNow()
        timerExecutor = null

        val oldExec = jsExecutor
        jsExecutor = null
        val h = handle
        handle = 0L

        if (oldExec != null) {
            runCatching {
                oldExec.execute {
                    if (h != 0L) {
                        runCatching { V8Native.nativeDestroy(h) }
                    }
                    pendingFrames.clear()
                }
            }
            oldExec.shutdown()
        } else if (h != 0L) {
            runCatching { V8Native.nativeDestroy(h) }
        }
    }

    private fun resolveCodeCacheFile(name: String, source: String): File? {
        val dir = codeCacheDir ?: return null
        return runCatching {
            val tag = V8Native.nativeCachedDataVersionTag().toUInt().toString(16)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            File(dir, "${safeName}_${tag}_${digest}.v8cache")
        }.getOrNull()
    }

    private fun writeCodeCacheAsync(target: File, bytes: ByteArray) {
        cacheWriteExecutor.execute {
            runCatching {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(target)
                Log.d(TAG, "persisted V8 code cache ${target.name} (${bytes.size / 1024} KB)")
            }.onFailure {
                Log.w(TAG, "failed to persist V8 code cache: ${it.message}")
            }
        }
    }

    private fun deliverFrameOnJsThread(h: Long, frameJson: String) {
        try {
            V8Native.nativeCallReceiveFrame(h, frameJson)
        } catch (t: Throwable) {
            if (!stopped.get()) {
                onError?.invoke("V8 receiveFrame failed: ${t.message ?: t}")
            }
        }
    }

    private fun scheduleTimer(id: Int, delayMs: Long, repeat: Boolean) {
        val scheduler = timerExecutor ?: return
        if (stopped.get()) return
        timers.remove(id)?.cancel(false)
        val safeDelay = delayMs.coerceAtLeast(0L)
        val future: ScheduledFuture<*> = if (repeat) {
            val period = safeDelay.coerceAtLeast(1L)
            scheduler.scheduleAtFixedRate({ fireTimer(id) }, period, period, TimeUnit.MILLISECONDS)
        } else {
            scheduler.schedule({
                timers.remove(id)
                fireTimer(id)
            }, safeDelay, TimeUnit.MILLISECONDS)
        }
        timers[id] = future
    }

    private fun fireTimer(id: Int) {
        val exec = jsExecutor ?: return
        if (stopped.get()) return
        exec.execute {
            if (stopped.get()) return@execute
            val h = handle
            if (h == 0L || !ready) return@execute
            try {
                V8Native.nativeCallFireTimer(h, id)
            } catch (t: Throwable) {
                if (!stopped.get()) {
                    onError?.invoke("V8 timer($id) failed: ${t.message ?: t}")
                }
            }
        }
    }

    private fun createCallback(
        syncHostCall: ((String, String) -> String)?,
        skylineBridge: SkylineServiceBridgeHandler?,
    ): V8NativeCallback = object : V8NativeCallback {
        override fun onBinaryCall(pageId: String, data: ByteArray) {
            if (stopped.get()) return
            skylineBridge?.applyOperationsBinary(pageId, data)
        }

        override fun onHostCall(name: String, args: Array<String>): String? {
            if (stopped.get()) return null
            return when (name) {
                "__tinySend" -> {
                    val frame = args.getOrNull(0)
                    if (!frame.isNullOrEmpty()) onFrame?.invoke(frame)
                    null
                }
                "__tinyLog" -> {
                    onLog?.invoke(args.getOrNull(0) ?: "log", args.getOrNull(1) ?: "")
                    null
                }
                "__tinyError" -> {
                    onError?.invoke(args.getOrNull(0) ?: "unknown error")
                    null
                }
                "__tinyServiceStarted" -> null
                "__tinySchedule" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: return null
                    val delayMs = args.getOrNull(1)?.toDoubleOrNull()?.toLong()?.coerceAtLeast(0L) ?: 0L
                    val repeat = args.getOrNull(2) == "true"
                    scheduleTimer(id, delayMs, repeat)
                    null
                }
                "__tinyCancelTimer" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: return null
                    timers.remove(id)?.cancel(false)
                    null
                }
                "__tinyCanvasSend" -> {
                    val payload = args.getOrNull(0)
                    if (!payload.isNullOrEmpty()) onCanvas?.invoke(payload)
                    null
                }
                "__tinyCanvasMeasureText" -> {
                    textMeasurer(args.getOrNull(0) ?: "10px sans-serif", args.getOrNull(1) ?: "")
                }
                "__tinySyncHostCall" -> {
                    val method = args.getOrNull(0) ?: ""
                    val payload = args.getOrNull(1) ?: "{}"
                    syncHostCall?.invoke(method, payload) ?: "{}"
                }
                "__tinySkylineClearStyles" -> {
                    val pageId = args.getOrNull(0) ?: return null
                    skylineBridge?.clearStyleSheets(pageId)
                    null
                }
                "__tinySkylineAppendStyle" -> {
                    val pageId = args.getOrNull(0) ?: return null
                    val stylePath = args.getOrNull(1) ?: ""
                    val content = args.getOrNull(2) ?: ""
                    val scopeId = args.getOrNull(3)?.toDoubleOrNull()?.toInt() ?: 0
                    skylineBridge?.appendSourceStylesheet(pageId, stylePath, content, scopeId)
                    null
                }
                "__tinySkylineApplyOpsBinaryB64" -> {
                    val pageId = args.getOrNull(0) ?: return null
                    val b64 = args.getOrNull(1) ?: return null
                    skylineBridge?.applyOperationsBinary(pageId, TinyBase64.decode(b64))
                    null
                }
                "__tinySkylineFlush" -> {
                    val pageId = args.getOrNull(0) ?: return null
                    skylineBridge?.flush(pageId)
                    null
                }
                "__tinyWorkletCreateShared" -> {
                    (skylineBridge?.workletCreateShared(args.getOrNull(0) ?: "0") ?: 0).toString()
                }
                "__tinyWorkletGetShared" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 0
                    skylineBridge?.workletGetShared(id) ?: "0"
                }
                "__tinyWorkletSetShared" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 0
                    skylineBridge?.workletSetShared(id, args.getOrNull(1) ?: "null")
                    null
                }
                "__tinyWorkletStartAnim" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 0
                    skylineBridge?.workletStartAnimation(id, args.getOrNull(1) ?: "{}")
                    null
                }
                "__tinyWorkletCancelAnim" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 0
                    skylineBridge?.workletCancelAnimation(id)
                    null
                }
                "__tinyWorkletRegisterMapper" -> {
                    val id = skylineBridge?.workletRegisterMapper(
                        numericPageId = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 1,
                        nodeId = args.getOrNull(1) ?: "",
                        depsJson = args.getOrNull(2) ?: "[]",
                        workletHash = args.getOrNull(3) ?: "0",
                        asString = args.getOrNull(4) ?: "",
                        closureJson = args.getOrNull(5) ?: "{}",
                    ) ?: 0
                    id.toString()
                }
                "__tinyWorkletUnregisterMapper" -> {
                    val id = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 0
                    skylineBridge?.workletUnregisterMapper(id)
                    null
                }
                "__tinyWorkletRegisterEventBinding" -> {
                    skylineBridge?.workletRegisterEventBinding(
                        numericPageId = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 1,
                        nodeId = args.getOrNull(1) ?: "",
                        eventName = args.getOrNull(2) ?: "",
                        workletHash = args.getOrNull(3) ?: "0",
                        asString = args.getOrNull(4) ?: "",
                        closureJson = args.getOrNull(5) ?: "{}",
                    )
                    null
                }
                "__tinyWorkletUnregisterEventBinding" -> {
                    skylineBridge?.workletUnregisterEventBinding(
                        numericPageId = args.getOrNull(0)?.toDoubleOrNull()?.toInt() ?: 1,
                        nodeId = args.getOrNull(1) ?: "",
                        eventName = args.getOrNull(2) ?: "",
                    )
                    null
                }
                else -> null
            }
        }
    }
}

object AndroidCanvasTextMetrics {
    private val pxRegex = Regex("""(\d+(?:\.\d+)?)px""", RegexOption.IGNORE_CASE)

    fun measureJson(font: String, text: String): String {
        val size = pxRegex.find(font)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.coerceAtLeast(1f) ?: 10f
        return runCatching {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size
                val lower = font.lowercase()
                val style = when {
                    lower.contains("bold") && (lower.contains("italic") || lower.contains("oblique")) ->
                        Typeface.BOLD_ITALIC
                    lower.contains("bold") -> Typeface.BOLD
                    lower.contains("italic") || lower.contains("oblique") -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
                val base = when {
                    lower.contains("monospace") -> Typeface.MONOSPACE
                    lower.contains("serif") && !lower.contains("sans-serif") -> Typeface.SERIF
                    else -> Typeface.SANS_SERIF
                }
                typeface = Typeface.create(base, style)
            }
            val lines = text.split('\n').ifEmpty { listOf("") }
            var width = 0f
            for (line in lines) {
                width = maxOf(width, paint.measureText(line))
            }
            val fm = paint.fontMetrics
            val ascent = (-fm.ascent).toDouble()
            val descent = fm.descent.toDouble()
            val leading = fm.leading.toDouble()
            JSONObject().apply {
                put("width", width.toDouble())
                put("actualBoundingBoxLeft", 0.0)
                put("actualBoundingBoxRight", width.toDouble())
                put("actualBoundingBoxAscent", ascent)
                put("actualBoundingBoxDescent", descent)
                put("fontBoundingBoxAscent", ascent)
                put("fontBoundingBoxDescent", descent)
                put("emHeightAscent", ascent)
                put("emHeightDescent", descent)
                put("lineHeight", ascent + descent + leading)
            }.toString()
        }.getOrElse {
            val width = (text.length * size * 0.55).toDouble()
            JSONObject().put("width", width).toString()
        }
    }
}
