package com.tinydevkit.tinykit.skyline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Snapshot of 2D canvas drawing state pushed/popped by `save` / `restore`.
 */
private data class CanvasGraphicsState(
    var matrix: Matrix = Matrix(),
    var fillColor: Int = Color.BLACK,
    var strokeColor: Int = Color.BLACK,
    var lineWidth: Float = 1f,
    var alpha: Float = 1f,
    var fontStr: String = "10px sans-serif",
    var textAlign: Paint.Align = Paint.Align.LEFT,
    var lineCap: Paint.Cap = Paint.Cap.BUTT,
    var lineJoin: Paint.Join = Paint.Join.MITER,
) {
    fun copyState(): CanvasGraphicsState = CanvasGraphicsState(
        matrix = Matrix(matrix),
        fillColor = fillColor,
        strokeColor = strokeColor,
        lineWidth = lineWidth,
        alpha = alpha,
        fontStr = fontStr,
        textAlign = textAlign,
        lineCap = lineCap,
        lineJoin = lineJoin,
    )
}

/**
 * Renders mini-program `<canvas>` 2D command streams into persistent ARGB_8888
 * `Bitmap`s submitted to `SkylineTextureHost` and bound to Skyline nodes via
 * `setTextureId`. Mirrors iOS `SkylineCanvasRenderer.swift`.
 */
internal class SkylineCanvasRenderer(
    private val textureHost: SkylineTextureHost,
    private val gateway: SkylinePageCommandGateway,
    private val appId: String,
    private val openAsset: (String) -> InputStream?,
    private val codec: SkylineBridgeCodec,
) {
    private class CanvasSurfaceState(
        var bitmap: Bitmap,
        var canvas: Canvas,
        var width: Int,
        var height: Int,
    ) {
        var graphics = CanvasGraphicsState()
        val stack = ArrayList<CanvasGraphicsState>()
        var path = Path()
        var pathHasPoint = false

        fun resetState() {
            graphics = CanvasGraphicsState()
            stack.clear()
            path = Path()
            pathHasPoint = false
        }

        fun recycle() {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private val images = ConcurrentHashMap<String, Bitmap>()
    private val loader = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var disposed = false

    private val canvasTextures = LinkedHashMap<String, Long>()
    private val canvasContexts = LinkedHashMap<String, CanvasSurfaceState>()
    private val webglRenderer = SkylineWebGLRenderer(
        headless = false,
        imageLookup = { id -> images[id] },
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val clearPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private fun ensureTextureMain(nodeId: String): Long {
        canvasTextures[nodeId]?.let { return it }
        val registered = textureHost.registerTexture()
        if (registered < 0L) return -1L
        canvasTextures[nodeId] = registered
        gateway.setTextureId(nodeId, registered)
        return registered
    }

    private fun ensureSurfaceTexture(nodeId: String): SurfaceTexture? {
        if (disposed) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val texId = ensureTextureMain(nodeId)
            return if (texId >= 0L) textureHost.surfaceTexture(texId) else null
        }
        var result: SurfaceTexture? = null
        val latch = CountDownLatch(1)
        handler.post {
            try {
                if (!disposed) {
                    val texId = ensureTextureMain(nodeId)
                    if (texId >= 0L) {
                        result = textureHost.surfaceTexture(texId)
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(2, TimeUnit.SECONDS) }
        return result
    }

    fun webglSync(payload: JSONObject): JSONObject {
        if (disposed) {
            return JSONObject().put("ok", false).put("consumed", true).put("value", JSONObject.NULL)
        }
        val nodeId = payload.optString("viewId", "").ifEmpty { payload.optString("canvasId", "") }
        if (nodeId.isEmpty()) {
            return JSONObject().put("ok", false).put("consumed", true).put("value", JSONObject.NULL)
        }
        val surfaceTexture = ensureSurfaceTexture(nodeId)
        return webglRenderer.syncQuery(nodeId, payload, surfaceTexture)
    }

    fun receiveCanvas(payload: String) {
        val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val nodeId = obj.optString("viewId", "").ifEmpty { obj.optString("canvasId", "") }
        if (nodeId.isEmpty()) return

        when (obj.optString("kind")) {
            "image" -> {
                loadImage(obj, nodeId)
                return
            }
            "webgl" -> {
                val texId = ensureTextureMain(nodeId)
                if (texId < 0L) return
                val st = textureHost.surfaceTexture(texId)
                webglRenderer.enqueueBatch(nodeId, obj, st)
                return
            }
            "release" -> {
                webglRenderer.releaseCanvas(nodeId)
                canvasContexts.remove(nodeId)?.recycle()
                canvasTextures.remove(nodeId)?.let { textureHost.unregisterTexture(it) }
                return
            }
            "ops" -> Unit
            else -> return
        }
        var width = max(1, obj.optDouble("width", 300.0).toInt())
        var height = max(1, obj.optDouble("height", 150.0).toInt())
        val ops = obj.optJSONArray("ops")
        if (ops != null) {
            for (i in 0 until ops.length()) {
                val op = ops.optJSONArray(i) ?: continue
                if (op.optString(0) == "resize" && op.length() >= 3) {
                    width = max(1, op.optDouble(1, width.toDouble()).toInt())
                    height = max(1, op.optDouble(2, height.toDouble()).toInt())
                }
            }
        }

        val texId = ensureTextureMain(nodeId)
        if (texId < 0L) return

        val existing = canvasContexts[nodeId]
        val state = if (existing != null && existing.width == width && existing.height == height) {
            existing
        } else {
            existing?.recycle()
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val created = CanvasSurfaceState(bmp, Canvas(bmp), width, height)
            canvasContexts[nodeId] = created
            created
        }

        val canvas = state.canvas
        val rootSave = canvas.save()
        canvas.setMatrix(state.graphics.matrix)
        try {
            if (ops != null) {
                for (i in 0 until ops.length()) {
                    val op = ops.optJSONArray(i) ?: continue
                    executeOp(op, state, canvas)
                }
            }
        } finally {
            canvas.restoreToCount(rootSave)
        }

        textureHost.submitBitmap(texId, state.bitmap)
    }

    private fun loadImage(command: JSONObject, canvasId: String) {
        val id = command.getString("imageId")
        val uri = Uri.parse(command.optString("src"))
        val prefix = "/apps/$appId/assets/"
        val path = uri.path.orEmpty()
        loader.execute {
            val bitmap = if (uri.scheme == "tinyapp" && uri.host == "app" &&
                path.startsWith(prefix) && path.split('/').none { it == ".." }) {
                runCatching {
                    openAsset("assets/" + path.removePrefix(prefix))?.use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            } else null
            handler.post {
                if (disposed) { bitmap?.recycle(); return@post }
                if (bitmap != null) images[id] = bitmap
                codec.sendMessage("event", "canvas", "imageResult", JSONObject()
                    .put("canvasId", canvasId).put("imageId", id).put("loaded", bitmap != null)
                    .put("width", bitmap?.width ?: 0).put("height", bitmap?.height ?: 0))
            }
        }
    }

    fun dispose() {
        disposed = true
        webglRenderer.dispose()
        loader.shutdownNow()
        images.values.forEach { it.recycle() }
        images.clear()
        for (texId in canvasTextures.values) {
            textureHost.unregisterTexture(texId)
        }
        canvasTextures.clear()
        for (state in canvasContexts.values) {
            state.recycle()
        }
        canvasContexts.clear()
    }

    private fun colorWithAlpha(color: Int, globalAlpha: Float): Int {
        val baseA = Color.alpha(color)
        val outA = (baseA * globalAlpha.coerceIn(0f, 1f) + 0.5f).toInt().coerceIn(0, 255)
        return Color.argb(outA, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun configureFillPaint(g: CanvasGraphicsState): Paint {
        fillPaint.color = colorWithAlpha(g.fillColor, g.alpha)
        return fillPaint
    }

    private fun configureStrokePaint(g: CanvasGraphicsState): Paint {
        strokePaint.color = colorWithAlpha(g.strokeColor, g.alpha)
        strokePaint.strokeWidth = g.lineWidth
        strokePaint.strokeCap = g.lineCap
        strokePaint.strokeJoin = g.lineJoin
        return strokePaint
    }

    private fun configureTextPaint(paint: Paint, g: CanvasGraphicsState) {
        paint.textSize = SkylineCanvasStyleParser.parseFontSize(g.fontStr)
        val bold = SkylineCanvasStyleParser.isBoldFont(g.fontStr)
        val italic = SkylineCanvasStyleParser.isItalicFont(g.fontStr)
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        paint.typeface = Typeface.create(Typeface.SANS_SERIF, style)
        paint.textAlign = g.textAlign
    }

    private fun executeOp(op: JSONArray, state: CanvasSurfaceState, canvas: Canvas) {
        val cmd = op.optString(0, "")
        if (cmd.isEmpty()) return
        fun num(idx: Int): Float = if (idx < op.length()) op.optDouble(idx, 0.0).toFloat() else 0f

        when (cmd) {
            "resize" -> {
                state.resetState()
                canvas.setMatrix(Matrix())
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }

            "set" -> {
                if (op.length() < 3) return
                when (op.optString(1)) {
                    "fillStyle" -> {
                        val hex = op.optString(2, "")
                        if (hex.isNotEmpty()) {
                            state.graphics.fillColor = SkylineCanvasStyleParser.parseColor(hex)
                        }
                    }
                    "strokeStyle" -> {
                        val hex = op.optString(2, "")
                        if (hex.isNotEmpty()) {
                            state.graphics.strokeColor = SkylineCanvasStyleParser.parseColor(hex)
                        }
                    }
                    "lineWidth" -> {
                        state.graphics.lineWidth = max(0.5f, num(2))
                    }
                    "globalAlpha" -> {
                        state.graphics.alpha = num(2).coerceIn(0f, 1f)
                    }
                    "font" -> {
                        val f = op.optString(2, "")
                        if (f.isNotEmpty()) state.graphics.fontStr = f
                    }
                    "textAlign" -> {
                        state.graphics.textAlign = when (op.optString(2).lowercase()) {
                            "center" -> Paint.Align.CENTER
                            "right", "end" -> Paint.Align.RIGHT
                            else -> Paint.Align.LEFT
                        }
                    }
                    "lineCap" -> {
                        state.graphics.lineCap = when (op.optString(2).lowercase()) {
                            "round" -> Paint.Cap.ROUND
                            "square" -> Paint.Cap.SQUARE
                            else -> Paint.Cap.BUTT
                        }
                    }
                    "lineJoin" -> {
                        state.graphics.lineJoin = when (op.optString(2).lowercase()) {
                            "round" -> Paint.Join.ROUND
                            "bevel" -> Paint.Join.BEVEL
                            else -> Paint.Join.MITER
                        }
                    }
                }
            }

            "fillStyle" -> {
                val hex = op.optString(1, "")
                if (hex.isNotEmpty()) {
                    state.graphics.fillColor = SkylineCanvasStyleParser.parseColor(hex)
                }
            }

            "save" -> {
                state.stack.add(state.graphics.copyState())
                canvas.save()
            }

            "restore" -> {
                if (state.stack.isNotEmpty()) {
                    state.graphics = state.stack.removeAt(state.stack.lastIndex)
                }
                if (canvas.saveCount > 1) {
                    canvas.restore()
                }
                canvas.setMatrix(state.graphics.matrix)
            }

            "scale" -> {
                val sx = num(1)
                val sy = num(2)
                state.graphics.matrix.preScale(sx, sy)
                canvas.scale(sx, sy)
            }

            "translate" -> {
                val tx = num(1)
                val ty = num(2)
                state.graphics.matrix.preTranslate(tx, ty)
                canvas.translate(tx, ty)
            }

            "rotate" -> {
                val deg = (num(1) * 180.0 / PI).toFloat()
                state.graphics.matrix.preRotate(deg)
                canvas.rotate(deg)
            }

            "drawImage" -> {
                val image = images[op.optString(1)] ?: return
                val cropped = op.length() == 10
                val offset = if (cropped) 6 else 2
                val x = num(offset)
                val y = num(offset + 1)
                val w = if (op.length() == 4) image.width.toFloat() else num(offset + 2)
                val h = if (op.length() == 4) image.height.toFloat() else num(offset + 3)
                val src = if (cropped) android.graphics.Rect(num(2).toInt(), num(3).toInt(),
                    (num(2) + num(4)).toInt(), (num(3) + num(5)).toInt()) else null
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                paint.alpha = (255 * state.graphics.alpha).toInt().coerceIn(0, 255)
                canvas.drawBitmap(image, src, RectF(x, y, x + w, y + h), paint)
            }
            "fillRect" -> {
                val x = num(1)
                val y = num(2)
                val w = num(3)
                val h = num(4)
                canvas.drawRect(x, y, x + w, y + h, configureFillPaint(state.graphics))
            }

            "strokeRect" -> {
                val x = num(1)
                val y = num(2)
                val w = num(3)
                val h = num(4)
                canvas.drawRect(x, y, x + w, y + h, configureStrokePaint(state.graphics))
            }

            "clearRect" -> {
                val x = num(1)
                val y = num(2)
                val w = num(3)
                val h = num(4)
                canvas.drawRect(x, y, x + w, y + h, clearPaint)
            }

            "beginPath" -> {
                state.path = Path()
                state.pathHasPoint = false
            }

            "closePath" -> {
                state.path.close()
            }

            "moveTo" -> {
                state.path.moveTo(num(1), num(2))
                state.pathHasPoint = true
            }

            "lineTo" -> {
                val x = num(1)
                val y = num(2)
                if (!state.pathHasPoint) {
                    state.path.moveTo(x, y)
                    state.pathHasPoint = true
                } else {
                    state.path.lineTo(x, y)
                }
            }

            "quadraticCurveTo" -> {
                state.path.quadTo(num(1), num(2), num(3), num(4))
                state.pathHasPoint = true
            }

            "bezierCurveTo" -> {
                state.path.cubicTo(num(1), num(2), num(3), num(4), num(5), num(6))
                state.pathHasPoint = true
            }

            "rect" -> {
                val x = num(1)
                val y = num(2)
                state.path.addRect(x, y, x + num(3), y + num(4), Path.Direction.CW)
                state.pathHasPoint = true
            }

            "arc" -> {
                val cx = num(1)
                val cy = num(2)
                val r = num(3)
                if (r <= 0f) return
                val startRad = num(4).toDouble()
                val endRad = num(5).toDouble()
                val ccw = op.length() >= 7 && op.optBoolean(6, false)
                val twoPi = 2.0 * PI
                var delta = endRad - startRad
                val isFullCircle = if (ccw) {
                    delta <= -twoPi + 1e-4
                } else {
                    delta >= twoPi - 1e-4
                }
                if (isFullCircle) {
                    val startX = (cx + r * cos(startRad)).toFloat()
                    val startY = (cy + r * sin(startRad)).toFloat()
                    if (state.pathHasPoint) {
                        state.path.lineTo(startX, startY)
                    }
                    state.path.addCircle(
                        cx,
                        cy,
                        r,
                        if (ccw) Path.Direction.CCW else Path.Direction.CW,
                    )
                    state.pathHasPoint = true
                } else {
                    if (!ccw) {
                        while (delta < 0.0) delta += twoPi
                        while (delta > twoPi) delta -= twoPi
                    } else {
                        while (delta > 0.0) delta -= twoPi
                        while (delta < -twoPi) delta += twoPi
                    }
                    val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                    val startDeg = (startRad * 180.0 / PI).toFloat()
                    val sweepDeg = (delta * 180.0 / PI).toFloat()
                    state.path.arcTo(oval, startDeg, sweepDeg, !state.pathHasPoint)
                    state.pathHasPoint = true
                }
            }

            "fill" -> {
                canvas.drawPath(state.path, configureFillPaint(state.graphics))
            }

            "stroke" -> {
                canvas.drawPath(state.path, configureStrokePaint(state.graphics))
            }

            "clip" -> {
                canvas.clipPath(state.path)
            }

            "fillText" -> {
                if (op.length() < 4) return
                val text = op.optString(1, "")
                val p = configureFillPaint(state.graphics)
                configureTextPaint(p, state.graphics)
                canvas.drawText(text, num(2), num(3), p)
            }

            "strokeText" -> {
                if (op.length() < 4) return
                val text = op.optString(1, "")
                val p = configureStrokePaint(state.graphics)
                configureTextPaint(p, state.graphics)
                canvas.drawText(text, num(2), num(3), p)
            }
        }
    }
}
