package com.tinydevkit.tinykit.service

import android.graphics.Paint
import android.graphics.Typeface
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QuickJS-backed mini-program service thread runtime (`io.github.dokar3:quickjs-kt`).
 *
 * Runs on a dedicated single-threaded dispatcher so QuickJS thread affinity is guaranteed,
 * while callbacks into Kotlin (`__tinySyncHostCall`, `__tinyCanvasMeasureText`, Skyline FFI)
 * execute synchronously inside JS evaluation.
 */
class QuickJsServiceEngine(
    private val textMeasurer: (font: String, text: String) -> String = AndroidCanvasTextMetrics::measureJson,
) : JsServiceRuntime {

    override var onFrame: ((String) -> Unit)? = null
    override var onLog: ((String, String) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onCanvas: ((String) -> Unit)? = null

    private var jsDispatcher: ExecutorCoroutineDispatcher? = null
    private var scope: CoroutineScope? = null
    private var quickJs: QuickJs? = null
    private val timers = ConcurrentHashMap<Int, Job>()
    private val stopped = AtomicBoolean(false)
    private val pendingFrames = ArrayDeque<String>()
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

        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tiny-quickjs-service").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        jsDispatcher = dispatcher
        scope = engineScope

        engineScope.launch {
            try {
                val qjs = QuickJs.create(dispatcher)
                quickJs = qjs

                installBindings(qjs, syncHostCall, skylineBridge)

                // Inject minimal console/global + host info + compiled app-data before evaluating service-engine.js
                qjs.evaluate<Any?>(
                    """
                    globalThis.global = globalThis;
                    if (typeof globalThis.console !== 'object' || globalThis.console === null) {
                      const __fmt = (v) => {
                        if (typeof v === 'string') return v;
                        if (v instanceof Error) return v.stack || v.message || String(v);
                        try { const s = JSON.stringify(v); if (s !== undefined) return s; } catch (_) {}
                        return String(v);
                      };
                      const __emit = (lvl) => (...args) => { try { __tinyLog(lvl, args.map(__fmt).join(' ')); } catch (_) {} };
                      globalThis.console = {
                        log: __emit('log'),
                        info: __emit('info'),
                        warn: __emit('warn'),
                        error: __emit('error'),
                        debug: __emit('debug'),
                        trace: __emit('trace'),
                      };
                    }
                    globalThis.__TINY_ANDROID__ = $hostInfoJson;
                    globalThis.__TINY_ANDROID_APP__ = $appDataJson;
                    undefined;
                    """.trimIndent(),
                )
                qjs.evaluate<Any?>(engineSource)

                ready = true
                while (pendingFrames.isNotEmpty() && !stopped.get()) {
                    val frame = pendingFrames.removeFirst()
                    deliverFrameOnJsThread(qjs, frame)
                }
            } catch (t: Throwable) {
                if (!stopped.get()) {
                    onError?.invoke("QuickJS service start failed: ${t.message ?: t}")
                }
            }
        }
    }

    override fun receiveFrame(frameJson: String) {
        val currentScope = scope ?: return
        if (stopped.get()) return
        currentScope.launch {
            if (stopped.get()) return@launch
            val qjs = quickJs
            if (!ready || qjs == null) {
                pendingFrames.addLast(frameJson)
                return@launch
            }
            deliverFrameOnJsThread(qjs, frameJson)
        }
    }

    override fun stop() {
        if (stopped.getAndSet(true) && quickJs == null && scope == null) return
        ready = false
        for (job in timers.values) {
            job.cancel()
        }
        timers.clear()
        val qjs = quickJs
        quickJs = null
        val oldScope = scope
        scope = null
        val oldDispatcher = jsDispatcher
        jsDispatcher = null

        if (oldScope != null) {
            oldScope.launch {
                runCatching { qjs?.close() }
                oldScope.cancel()
                oldDispatcher?.close()
            }
        } else {
            runCatching { qjs?.close() }
            oldDispatcher?.close()
        }
    }

    private suspend fun deliverFrameOnJsThread(qjs: QuickJs, frameJson: String) {
        try {
            val escaped = JSONObject.quote(frameJson)
            qjs.evaluate<Any?>("globalThis.__tinyReceiveFrame && globalThis.__tinyReceiveFrame($escaped); undefined;")
        } catch (t: Throwable) {
            if (!stopped.get()) {
                onError?.invoke("QuickJS receiveFrame failed: ${t.message ?: t}")
            }
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    private fun installBindings(
        qjs: QuickJs,
        syncHostCall: ((String, String) -> String)?,
        skylineBridge: SkylineServiceBridgeHandler?,
    ) {
        qjs.function("__tinySend") { args ->
            val frame = args.getOrNull(0)?.toString() ?: return@function Unit
            onFrame?.invoke(frame)
            Unit
        }
        qjs.function("__tinyLog") { args ->
            val level = args.getOrNull(0)?.toString() ?: "log"
            val message = args.getOrNull(1)?.toString() ?: ""
            onLog?.invoke(level, message)
            Unit
        }
        qjs.function("__tinyError") { args ->
            val message = args.getOrNull(0)?.toString() ?: "unknown error"
            onError?.invoke(message)
            Unit
        }
        qjs.function("__tinyServiceStarted") { _ -> Unit }

        qjs.function("__tinySchedule") { args ->
            val id = (args.getOrNull(0) as? Number)?.toInt() ?: return@function Unit
            val delayMs = ((args.getOrNull(1) as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
            val repeat = (args.getOrNull(2) as? Boolean) == true
            scheduleTimer(id, delayMs, repeat)
            Unit
        }
        qjs.function("__tinyCancelTimer") { args ->
            val id = (args.getOrNull(0) as? Number)?.toInt() ?: return@function Unit
            timers.remove(id)?.cancel()
            Unit
        }

        qjs.function("__tinyCanvasSend") { args ->
            val payload = args.getOrNull(0)?.toString() ?: return@function Unit
            onCanvas?.invoke(payload)
            Unit
        }
        qjs.function("__tinyCanvasMeasureText") { args ->
            val font = args.getOrNull(0)?.toString() ?: "10px sans-serif"
            val text = args.getOrNull(1)?.toString() ?: ""
            textMeasurer(font, text)
        }

        if (syncHostCall != null) {
            qjs.function("__tinySyncHostCall") { args ->
                val method = args.getOrNull(0)?.toString() ?: ""
                val payload = args.getOrNull(1)?.toString() ?: "{}"
                syncHostCall(method, payload)
            }
        }

        if (skylineBridge != null) {
            qjs.function("__tinySkylineClearStyles") { args ->
                val pageId = args.getOrNull(0)?.toString() ?: return@function Unit
                skylineBridge.clearStyleSheets(pageId)
                Unit
            }
            qjs.function("__tinySkylineAppendStyle") { args ->
                val pageId = args.getOrNull(0)?.toString() ?: return@function Unit
                val stylePath = args.getOrNull(1)?.toString() ?: ""
                val content = args.getOrNull(2)?.toString() ?: ""
                val scopeId = (args.getOrNull(3) as? Number)?.toInt() ?: 0
                skylineBridge.appendSourceStylesheet(pageId, stylePath, content, scopeId)
                Unit
            }
            qjs.function("__tinySkylineApplyOpsBinaryB64") { args ->
                val pageId = args.getOrNull(0)?.toString() ?: return@function Unit
                val b64 = args.getOrNull(1)?.toString() ?: return@function Unit
                val bytes = TinyBase64.decode(b64)
                skylineBridge.applyOperationsBinary(pageId, bytes)
                Unit
            }
            qjs.function("__tinySkylineApplyOpsBinary") { args ->
                val pageId = args.getOrNull(0)?.toString() ?: return@function Unit
                val raw = args.getOrNull(1)
                val bytes = when (raw) {
                    is ByteArray -> raw
                    is UByteArray -> raw.asByteArray()
                    is String -> TinyBase64.decode(raw)
                    else -> return@function Unit
                }
                skylineBridge.applyOperationsBinary(pageId, bytes)
                Unit
            }
            qjs.function("__tinySkylineFlush") { args ->
                val pageId = args.getOrNull(0)?.toString() ?: return@function Unit
                skylineBridge.flush(pageId)
                Unit
            }

            // Worklet service bridges
            qjs.function("__tinyWorkletCreateShared") { args ->
                skylineBridge.workletCreateShared(args.getOrNull(0)?.toString() ?: "0")
            }
            qjs.function("__tinyWorkletGetShared") { args ->
                val id = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                skylineBridge.workletGetShared(id)
            }
            qjs.function("__tinyWorkletSetShared") { args ->
                val id = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                skylineBridge.workletSetShared(id, args.getOrNull(1)?.toString() ?: "null")
                Unit
            }
            qjs.function("__tinyWorkletStartAnim") { args ->
                val id = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                skylineBridge.workletStartAnimation(id, args.getOrNull(1)?.toString() ?: "{}")
                Unit
            }
            qjs.function("__tinyWorkletCancelAnim") { args ->
                val id = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                skylineBridge.workletCancelAnimation(id)
                Unit
            }
            qjs.function("__tinyWorkletRegisterMapper") { args ->
                skylineBridge.workletRegisterMapper(
                    numericPageId = (args.getOrNull(0) as? Number)?.toInt() ?: 1,
                    nodeId = args.getOrNull(1)?.toString() ?: "",
                    depsJson = args.getOrNull(2)?.toString() ?: "[]",
                    workletHash = args.getOrNull(3)?.toString() ?: "0",
                    asString = args.getOrNull(4)?.toString() ?: "",
                    closureJson = args.getOrNull(5)?.toString() ?: "{}",
                )
            }
            qjs.function("__tinyWorkletUnregisterMapper") { args ->
                val id = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                skylineBridge.workletUnregisterMapper(id)
                Unit
            }
            qjs.function("__tinyWorkletRegisterEventBinding") { args ->
                skylineBridge.workletRegisterEventBinding(
                    numericPageId = (args.getOrNull(0) as? Number)?.toInt() ?: 1,
                    nodeId = args.getOrNull(1)?.toString() ?: "",
                    eventName = args.getOrNull(2)?.toString() ?: "",
                    workletHash = args.getOrNull(3)?.toString() ?: "0",
                    asString = args.getOrNull(4)?.toString() ?: "",
                    closureJson = args.getOrNull(5)?.toString() ?: "{}",
                )
                Unit
            }
            qjs.function("__tinyWorkletUnregisterEventBinding") { args ->
                skylineBridge.workletUnregisterEventBinding(
                    numericPageId = (args.getOrNull(0) as? Number)?.toInt() ?: 1,
                    nodeId = args.getOrNull(1)?.toString() ?: "",
                    eventName = args.getOrNull(2)?.toString() ?: "",
                )
                Unit
            }
        }
    }

    private fun scheduleTimer(id: Int, delayMs: Long, repeat: Boolean) {
        val currentScope = scope ?: return
        timers.remove(id)?.cancel()
        val job = currentScope.launch(Dispatchers.Default) {
            if (repeat) {
                val period = delayMs.coerceAtLeast(1L)
                while (isActive && !stopped.get()) {
                    delay(period)
                    fireTimer(id)
                }
            } else {
                if (delayMs > 0) delay(delayMs)
                timers.remove(id)
                if (isActive && !stopped.get()) {
                    fireTimer(id)
                }
            }
        }
        timers[id] = job
    }

    private fun fireTimer(id: Int) {
        val currentScope = scope ?: return
        if (stopped.get()) return
        currentScope.launch {
            if (stopped.get()) return@launch
            val qjs = quickJs ?: return@launch
            try {
                qjs.evaluate<Any?>("globalThis.__tinyFireTimer && globalThis.__tinyFireTimer($id); undefined;")
            } catch (t: Throwable) {
                if (!stopped.get()) {
                    onError?.invoke("QuickJS timer($id) failed: ${t.message ?: t}")
                }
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
