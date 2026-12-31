package com.tinydevkit.tinykit.skyline

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.tinydevkit.tinykit.service.TinyBase64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Native OpenGL ES 2.0 renderer for mini-program `<canvas type="webgl">` on Android.
 *
 * Mirrors iOS `SkylineWebGLRenderer.swift`:
 * 1. **Skyline rendering (`headless == false`)**: creates a hardware `EGLSurface`
 *    directly on Flutter's `SurfaceTexture` (`SkylineTextureHost`), executes WebGL 1.0
 *    commands on a dedicated GL thread, and presents via `EGL14.eglSwapBuffers` with
 *    zero CPU pixel readback.
 * 2. **WebView sync validation (`headless == true`)**: compiles/links shaders & programs
 *    on a 1x1 Pbuffer `EGLSurface` and answers synchronous queries (`getShaderParameter`,
 *    `linkProgramInfo`, `getAttribLocation`, `getUniformLocation`, `getParameter`, etc.)
 *    while `android.webkit.WebView` executes the full GPU draw stream on `<canvas>`.
 */
internal class SkylineWebGLRenderer(
    private val headless: Boolean = false,
    private val imageLookup: ((String) -> Bitmap?)? = null,
) {
    companion object {
        private const val TAG = "TinySkylineWebGL"
    }

    private class ContextState(
        val eglDisplay: EGLDisplay,
        val eglConfig: EGLConfig,
        val eglContext: EGLContext,
        var eglSurface: EGLSurface,
        var surfaceTexture: SurfaceTexture?,
        var width: Int,
        var height: Int,
    ) {
        var dirtyDraw = false
        var unpackFlipY = false
        var unpackPremultiplyAlpha = false

        val shaders = HashMap<Int, Int>()
        val programs = HashMap<Int, Int>()
        val buffers = HashMap<Int, Int>()
        val textures = HashMap<Int, Int>()
        val framebuffers = HashMap<Int, Int>()
        val renderbuffers = HashMap<Int, Int>()
        val uniforms = HashMap<Int, Int>()
    }

    private val glExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, if (headless) "tiny-webview-webgl-sync" else "tiny-skyline-webgl").apply {
            isDaemon = true
        }
    }
    private val contexts = HashMap<String, ContextState>()
    @Volatile
    private var disposed = false

    fun enqueueBatch(canvasId: String, payload: JSONObject, surfaceTexture: SurfaceTexture?) {
        if (disposed) return
        val ops = payload.optJSONArray("ops")
        val width = max(1, payload.optDouble("width", 300.0).toInt())
        val height = max(1, payload.optDouble("height", 150.0).toInt())
        val present = payload.optBoolean("present", false)

        glExecutor.execute {
            if (disposed) return@execute
            val state = ensureContext(canvasId, width, height, surfaceTexture) ?: return@execute
            if (!makeCurrent(state)) return@execute
            if (ops != null) {
                for (i in 0 until ops.length()) {
                    val op = ops.optJSONArray(i) ?: continue
                    executeOp(op, state)
                }
            }
            if (!headless && present && state.dirtyDraw && state.surfaceTexture != null) {
                EGL14.eglSwapBuffers(state.eglDisplay, state.eglSurface)
                state.dirtyDraw = false
            }
        }
    }

    fun syncQuery(canvasId: String, payload: JSONObject, surfaceTexture: SurfaceTexture?): JSONObject {
        if (disposed) {
            return JSONObject().put("ok", false).put("consumed", !headless).put("value", JSONObject.NULL)
        }
        val ops = payload.optJSONArray("ops")
        val query = payload.optJSONArray("query")
        val width = max(1, payload.optDouble("width", 300.0).toInt())
        val height = max(1, payload.optDouble("height", 150.0).toInt())

        return runCatching {
            glExecutor.submit(Callable {
                if (disposed) {
                    return@Callable JSONObject()
                        .put("ok", false)
                        .put("consumed", !headless)
                        .put("value", JSONObject.NULL)
                }
                val state = ensureContext(canvasId, width, height, surfaceTexture)
                    ?: return@Callable JSONObject()
                        .put("ok", false)
                        .put("consumed", !headless)
                        .put("value", JSONObject.NULL)
                if (!makeCurrent(state)) {
                    return@Callable JSONObject()
                        .put("ok", false)
                        .put("consumed", !headless)
                        .put("value", JSONObject.NULL)
                }
                if (ops != null) {
                    for (i in 0 until ops.length()) {
                        val op = ops.optJSONArray(i) ?: continue
                        executeOp(op, state)
                    }
                }
                val value = if (query != null) executeQuery(query, state) else JSONObject.NULL
                JSONObject()
                    .put("ok", true)
                    .put("consumed", !headless)
                    .put("value", value ?: JSONObject.NULL)
            }).get()
        }.getOrElse { err ->
            Log.w(TAG, "syncQuery failed: ${err.message}")
            JSONObject().put("ok", false).put("consumed", !headless).put("value", JSONObject.NULL)
        }
    }

    fun releaseCanvas(canvasId: String) {
        if (disposed) return
        glExecutor.execute {
            contexts.remove(canvasId)?.let { destroyContext(it) }
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        runCatching {
            glExecutor.submit {
                for (state in contexts.values) {
                    destroyContext(state)
                }
                contexts.clear()
            }.get()
        }
        glExecutor.shutdownNow()
    }

    // -------------------------------------------------------------------------
    // EGL Context & Surface Management
    // -------------------------------------------------------------------------

    private fun ensureContext(
        canvasId: String,
        width: Int,
        height: Int,
        surfaceTexture: SurfaceTexture?,
    ): ContextState? {
        val existing = contexts[canvasId]
        if (existing != null) {
            if (!headless && surfaceTexture != null && existing.surfaceTexture !== surfaceTexture) {
                existing.surfaceTexture = surfaceTexture
                recreateWindowSurface(existing, width, height)
            }
            return existing
        }

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

        val config = chooseEglConfig(display, windowed = !headless && surfaceTexture != null) ?: return null
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE,
        )
        val eglContext = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) return null

        val w = max(1, width)
        val h = max(1, height)
        val eglSurface = if (!headless && surfaceTexture != null) {
            surfaceTexture.setDefaultBufferSize(w, h)
            EGL14.eglCreateWindowSurface(
                display,
                config,
                surfaceTexture,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
        } else {
            EGL14.eglCreatePbufferSurface(
                display,
                config,
                intArrayOf(
                    EGL14.EGL_WIDTH, 1,
                    EGL14.EGL_HEIGHT, 1,
                    EGL14.EGL_NONE,
                ),
                0,
            )
        }
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, eglContext)
            return null
        }

        val state = ContextState(
            eglDisplay = display,
            eglConfig = config,
            eglContext = eglContext,
            eglSurface = eglSurface,
            surfaceTexture = if (headless) null else surfaceTexture,
            width = w,
            height = h,
        )
        contexts[canvasId] = state
        if (makeCurrent(state) && !headless) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT or GLES20.GL_STENCIL_BUFFER_BIT)
        }
        return state
    }

    private fun chooseEglConfig(display: EGLDisplay, windowed: Boolean): EGLConfig? {
        val surfaceBit = if (windowed) EGL14.EGL_WINDOW_BIT else EGL14.EGL_PBUFFER_BIT
        val candidates = listOf(
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, surfaceBit,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 24,
                EGL14.EGL_STENCIL_SIZE, 8,
                EGL14.EGL_NONE,
            ),
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, surfaceBit,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 16,
                EGL14.EGL_NONE,
            ),
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, surfaceBit,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            ),
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        for (attribs in candidates) {
            if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            ) {
                return configs[0]
            }
        }
        return null
    }

    private fun makeCurrent(state: ContextState): Boolean =
        EGL14.eglMakeCurrent(state.eglDisplay, state.eglSurface, state.eglSurface, state.eglContext)

    private fun recreateWindowSurface(state: ContextState, width: Int, height: Int) {
        if (headless) return
        val st = state.surfaceTexture ?: return
        val w = max(1, width)
        val h = max(1, height)
        if (state.width == w && state.height == h && state.eglSurface != EGL14.EGL_NO_SURFACE) {
            return
        }
        state.width = w
        state.height = h
        EGL14.eglMakeCurrent(
            state.eglDisplay,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        if (state.eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(state.eglDisplay, state.eglSurface)
        }
        st.setDefaultBufferSize(w, h)
        val nextSurface = EGL14.eglCreateWindowSurface(
            state.eglDisplay,
            state.eglConfig,
            st,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
        if (nextSurface != null && nextSurface != EGL14.EGL_NO_SURFACE) {
            state.eglSurface = nextSurface
            if (makeCurrent(state)) {
                GLES20.glViewport(0, 0, w, h)
                GLES20.glClearColor(0f, 0f, 0f, 0f)
                GLES20.glClear(
                    GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT or GLES20.GL_STENCIL_BUFFER_BIT,
                )
            }
        }
    }

    private fun destroyContext(state: ContextState) {
        if (makeCurrent(state)) {
            val single = IntArray(1)
            for (id in state.buffers.values) { single[0] = id; GLES20.glDeleteBuffers(1, single, 0) }
            for (id in state.textures.values) { single[0] = id; GLES20.glDeleteTextures(1, single, 0) }
            for (id in state.framebuffers.values) { single[0] = id; GLES20.glDeleteFramebuffers(1, single, 0) }
            for (id in state.renderbuffers.values) { single[0] = id; GLES20.glDeleteRenderbuffers(1, single, 0) }
            for (id in state.programs.values) GLES20.glDeleteProgram(id)
            for (id in state.shaders.values) GLES20.glDeleteShader(id)
        }
        EGL14.eglMakeCurrent(
            state.eglDisplay,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        if (state.eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(state.eglDisplay, state.eglSurface)
        }
        if (state.eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(state.eglDisplay, state.eglContext)
        }
        state.buffers.clear()
        state.textures.clear()
        state.framebuffers.clear()
        state.renderbuffers.clear()
        state.programs.clear()
        state.shaders.clear()
        state.uniforms.clear()
    }

    // -------------------------------------------------------------------------
    // Command Execution
    // -------------------------------------------------------------------------

    private fun decodeBinary(raw: Any?): ByteBuffer? {
        val obj = raw as? JSONObject ?: return null
        val b64 = obj.optString("__b64", "")
        if (b64.isEmpty()) return null
        val bytes = TinyBase64.decode(b64)
        return ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(bytes)
                position(0)
            }
    }

    private fun floatArray(raw: Any?): FloatArray {
        val arr = raw as? JSONArray ?: return FloatArray(0)
        return FloatArray(arr.length()) { arr.optDouble(it, 0.0).toFloat() }
    }

    private fun intArray(raw: Any?): IntArray {
        val arr = raw as? JSONArray ?: return IntArray(0)
        return IntArray(arr.length()) { arr.optInt(it, 0) }
    }

    private fun executeOp(op: JSONArray, state: ContextState) {
        val name = op.optString(0, "")
        if (name.isEmpty()) return

        if (headless) {
            when (name) {
                "createShader", "shaderSource", "compileShader", "deleteShader",
                "createProgram", "attachShader", "detachShader", "bindAttribLocation",
                "linkProgram", "validateProgram", "deleteProgram",
                -> Unit
                else -> return
            }
        }

        fun i(idx: Int): Int = op.optInt(idx, 0)
        fun f(idx: Int): Float = op.optDouble(idx, 0.0).toFloat()
        fun b(idx: Int): Boolean = op.optBoolean(idx, false)

        when (name) {
            "init" -> recreateWindowSurface(state, i(1), i(2))
            "resize" -> {
                recreateWindowSurface(state, i(1), i(2))
                state.dirtyDraw = true
            }

            // --- Shaders & Programs ---
            "createShader" -> {
                val shader = GLES20.glCreateShader(i(2))
                if (shader != 0) state.shaders[i(1)] = shader
            }
            "shaderSource" -> {
                val shader = state.shaders[i(1)] ?: return
                GLES20.glShaderSource(shader, op.optString(2, ""))
            }
            "compileShader" -> {
                val shader = state.shaders[i(1)] ?: return
                GLES20.glCompileShader(shader)
            }
            "deleteShader" -> {
                state.shaders.remove(i(1))?.let { GLES20.glDeleteShader(it) }
            }
            "createProgram" -> {
                val prog = GLES20.glCreateProgram()
                if (prog != 0) state.programs[i(1)] = prog
            }
            "attachShader" -> {
                val prog = state.programs[i(1)] ?: return
                val shader = state.shaders[i(2)] ?: return
                GLES20.glAttachShader(prog, shader)
            }
            "detachShader" -> {
                val prog = state.programs[i(1)] ?: return
                val shader = state.shaders[i(2)] ?: return
                GLES20.glDetachShader(prog, shader)
            }
            "bindAttribLocation" -> {
                val prog = state.programs[i(1)] ?: return
                GLES20.glBindAttribLocation(prog, max(0, i(2)), op.optString(3, ""))
            }
            "linkProgram" -> {
                val prog = state.programs[i(1)] ?: return
                GLES20.glLinkProgram(prog)
            }
            "useProgram" -> {
                val id = i(1)
                GLES20.glUseProgram(if (id == 0) 0 else (state.programs[id] ?: 0))
            }
            "validateProgram" -> {
                val prog = state.programs[i(1)] ?: return
                GLES20.glValidateProgram(prog)
            }
            "deleteProgram" -> {
                state.programs.remove(i(1))?.let { GLES20.glDeleteProgram(it) }
            }

            // --- Buffers & Vertex Attributes ---
            "createBuffer" -> {
                val out = IntArray(1)
                GLES20.glGenBuffers(1, out, 0)
                if (out[0] != 0) state.buffers[i(1)] = out[0]
            }
            "bindBuffer" -> {
                val id = i(2)
                GLES20.glBindBuffer(i(1), if (id == 0) 0 else (state.buffers[id] ?: 0))
            }
            "bufferDataSize" -> {
                GLES20.glBufferData(i(1), max(0, i(2)), null, i(3))
            }
            "bufferData" -> {
                val buf = decodeBinary(op.opt(2))
                if (buf != null) {
                    GLES20.glBufferData(i(1), buf.remaining(), buf, i(3))
                }
            }
            "bufferSubData" -> {
                val buf = decodeBinary(op.opt(3))
                if (buf != null) {
                    GLES20.glBufferSubData(i(1), max(0, i(2)), buf.remaining(), buf)
                }
            }
            "deleteBuffer" -> {
                state.buffers.remove(i(1))?.let { GLES20.glDeleteBuffers(1, intArrayOf(it), 0) }
            }
            "vertexAttribPointer" -> {
                val idx = i(1)
                if (idx >= 0) {
                    GLES20.glVertexAttribPointer(idx, i(2), i(3), b(4), max(0, i(5)), max(0, i(6)))
                }
            }
            "enableVertexAttribArray" -> {
                val idx = i(1)
                if (idx >= 0) GLES20.glEnableVertexAttribArray(idx)
            }
            "disableVertexAttribArray" -> {
                val idx = i(1)
                if (idx >= 0) GLES20.glDisableVertexAttribArray(idx)
            }
            "vertexAttrib1f" -> if (i(1) >= 0) GLES20.glVertexAttrib1f(i(1), f(2))
            "vertexAttrib2f" -> if (i(1) >= 0) GLES20.glVertexAttrib2f(i(1), f(2), f(3))
            "vertexAttrib3f" -> if (i(1) >= 0) GLES20.glVertexAttrib3f(i(1), f(2), f(3), f(4))
            "vertexAttrib4f" -> if (i(1) >= 0) GLES20.glVertexAttrib4f(i(1), f(2), f(3), f(4), f(5))
            "vertexAttrib1fv" -> {
                val v = floatArray(op.opt(2))
                if (i(1) >= 0 && v.isNotEmpty()) GLES20.glVertexAttrib1fv(i(1), v, 0)
            }
            "vertexAttrib2fv" -> {
                val v = floatArray(op.opt(2))
                if (i(1) >= 0 && v.size >= 2) GLES20.glVertexAttrib2fv(i(1), v, 0)
            }
            "vertexAttrib3fv" -> {
                val v = floatArray(op.opt(2))
                if (i(1) >= 0 && v.size >= 3) GLES20.glVertexAttrib3fv(i(1), v, 0)
            }
            "vertexAttrib4fv" -> {
                val v = floatArray(op.opt(2))
                if (i(1) >= 0 && v.size >= 4) GLES20.glVertexAttrib4fv(i(1), v, 0)
            }

            // --- Uniforms ---
            "uniform1f" -> state.uniforms[i(1)]?.let { GLES20.glUniform1f(it, f(2)) }
            "uniform2f" -> state.uniforms[i(1)]?.let { GLES20.glUniform2f(it, f(2), f(3)) }
            "uniform3f" -> state.uniforms[i(1)]?.let { GLES20.glUniform3f(it, f(2), f(3), f(4)) }
            "uniform4f" -> state.uniforms[i(1)]?.let { GLES20.glUniform4f(it, f(2), f(3), f(4), f(5)) }
            "uniform1i" -> state.uniforms[i(1)]?.let { GLES20.glUniform1i(it, i(2)) }
            "uniform2i" -> state.uniforms[i(1)]?.let { GLES20.glUniform2i(it, i(2), i(3)) }
            "uniform3i" -> state.uniforms[i(1)]?.let { GLES20.glUniform3i(it, i(2), i(3), i(4)) }
            "uniform4i" -> state.uniforms[i(1)]?.let { GLES20.glUniform4i(it, i(2), i(3), i(4), i(5)) }
            "uniform1fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(2))
                if (v.isNotEmpty()) GLES20.glUniform1fv(loc, v.size, v, 0)
            }
            "uniform2fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(2))
                if (v.size >= 2) GLES20.glUniform2fv(loc, v.size / 2, v, 0)
            }
            "uniform3fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(2))
                if (v.size >= 3) GLES20.glUniform3fv(loc, v.size / 3, v, 0)
            }
            "uniform4fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(2))
                if (v.size >= 4) GLES20.glUniform4fv(loc, v.size / 4, v, 0)
            }
            "uniform1iv" -> state.uniforms[i(1)]?.let { loc ->
                val v = intArray(op.opt(2))
                if (v.isNotEmpty()) GLES20.glUniform1iv(loc, v.size, v, 0)
            }
            "uniform2iv" -> state.uniforms[i(1)]?.let { loc ->
                val v = intArray(op.opt(2))
                if (v.size >= 2) GLES20.glUniform2iv(loc, v.size / 2, v, 0)
            }
            "uniform3iv" -> state.uniforms[i(1)]?.let { loc ->
                val v = intArray(op.opt(2))
                if (v.size >= 3) GLES20.glUniform3iv(loc, v.size / 3, v, 0)
            }
            "uniform4iv" -> state.uniforms[i(1)]?.let { loc ->
                val v = intArray(op.opt(2))
                if (v.size >= 4) GLES20.glUniform4iv(loc, v.size / 4, v, 0)
            }
            "uniformMatrix2fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(3))
                if (v.size >= 4) GLES20.glUniformMatrix2fv(loc, v.size / 4, b(2), v, 0)
            }
            "uniformMatrix3fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(3))
                if (v.size >= 9) GLES20.glUniformMatrix3fv(loc, v.size / 9, b(2), v, 0)
            }
            "uniformMatrix4fv" -> state.uniforms[i(1)]?.let { loc ->
                val v = floatArray(op.opt(3))
                if (v.size >= 16) GLES20.glUniformMatrix4fv(loc, v.size / 16, b(2), v, 0)
            }

            // --- Drawing & Clear ---
            "viewport" -> GLES20.glViewport(i(1), i(2), max(0, i(3)), max(0, i(4)))
            "scissor" -> GLES20.glScissor(i(1), i(2), max(0, i(3)), max(0, i(4)))
            "clearColor" -> GLES20.glClearColor(f(1), f(2), f(3), f(4))
            "clearDepth" -> GLES20.glClearDepthf(f(1))
            "clearStencil" -> GLES20.glClearStencil(i(1))
            "clear" -> {
                GLES20.glClear(i(1))
                state.dirtyDraw = true
            }
            "drawArrays" -> {
                GLES20.glDrawArrays(i(1), i(2), max(0, i(3)))
                state.dirtyDraw = true
            }
            "drawElements" -> {
                GLES30.glDrawElements(i(1), max(0, i(2)), i(3), max(0, i(4)))
                state.dirtyDraw = true
            }
            "finish" -> GLES20.glFinish()

            // --- State ---
            "enable" -> GLES20.glEnable(i(1))
            "disable" -> GLES20.glDisable(i(1))
            "depthFunc" -> GLES20.glDepthFunc(i(1))
            "depthMask" -> GLES20.glDepthMask(b(1))
            "depthRange" -> GLES20.glDepthRangef(f(1), f(2))
            "cullFace" -> GLES20.glCullFace(i(1))
            "frontFace" -> GLES20.glFrontFace(i(1))
            "blendFunc" -> GLES20.glBlendFunc(i(1), i(2))
            "blendFuncSeparate" -> GLES20.glBlendFuncSeparate(i(1), i(2), i(3), i(4))
            "blendEquation" -> GLES20.glBlendEquation(i(1))
            "blendEquationSeparate" -> GLES20.glBlendEquationSeparate(i(1), i(2))
            "blendColor" -> GLES20.glBlendColor(f(1), f(2), f(3), f(4))
            "colorMask" -> GLES20.glColorMask(b(1), b(2), b(3), b(4))
            "lineWidth" -> GLES20.glLineWidth(f(1))
            "polygonOffset" -> GLES20.glPolygonOffset(f(1), f(2))
            "stencilFunc" -> GLES20.glStencilFunc(i(1), i(2), i(3))
            "stencilFuncSeparate" -> GLES20.glStencilFuncSeparate(i(1), i(2), i(3), i(4))
            "stencilOp" -> GLES20.glStencilOp(i(1), i(2), i(3))
            "stencilOpSeparate" -> GLES20.glStencilOpSeparate(i(1), i(2), i(3), i(4))
            "stencilMask" -> GLES20.glStencilMask(i(1))
            "stencilMaskSeparate" -> GLES20.glStencilMaskSeparate(i(1), i(2))
            "pixelStorei" -> {
                val pname = i(1)
                val param = i(2)
                when (pname) {
                    0x9240 -> state.unpackFlipY = param != 0 // UNPACK_FLIP_Y_WEBGL
                    0x9241 -> state.unpackPremultiplyAlpha = param != 0 // UNPACK_PREMULTIPLY_ALPHA_WEBGL
                    0x9243 -> Unit // ignore UNPACK_COLORSPACE_CONVERSION_WEBGL
                    else -> GLES20.glPixelStorei(pname, param)
                }
            }
            "hint" -> GLES20.glHint(i(1), i(2))
            "sampleCoverage" -> GLES20.glSampleCoverage(f(1), b(2))

            // --- Textures ---
            "createTexture" -> {
                val out = IntArray(1)
                GLES20.glGenTextures(1, out, 0)
                if (out[0] != 0) state.textures[i(1)] = out[0]
            }
            "bindTexture" -> {
                val id = i(2)
                GLES20.glBindTexture(i(1), if (id == 0) 0 else (state.textures[id] ?: 0))
            }
            "activeTexture" -> GLES20.glActiveTexture(i(1))
            "texParameteri" -> GLES20.glTexParameteri(i(1), i(2), i(3))
            "texParameterf" -> GLES20.glTexParameterf(i(1), i(2), f(3))
            "generateMipmap" -> GLES20.glGenerateMipmap(i(1))
            "deleteTexture" -> {
                state.textures.remove(i(1))?.let { GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
            }
            "texImage2D" -> {
                val buf = decodeBinary(op.opt(9))
                GLES20.glTexImage2D(i(1), i(2), i(3), i(4), i(5), i(6), i(7), i(8), buf)
            }
            "texImage2DImage" -> {
                val bmp = imageLookup?.invoke(op.optString(6, "")) ?: return
                val upload = if (state.unpackFlipY) flipBitmapY(bmp) else bmp
                try {
                    GLUtils.texImage2D(i(1), i(2), upload, 0)
                } finally {
                    if (upload !== bmp) upload.recycle()
                }
            }
            "texSubImage2D" -> {
                val buf = decodeBinary(op.opt(9)) ?: return
                GLES20.glTexSubImage2D(i(1), i(2), i(3), i(4), i(5), i(6), i(7), i(8), buf)
            }
            "texSubImage2DImage" -> {
                val bmp = imageLookup?.invoke(op.optString(7, "")) ?: return
                val upload = if (state.unpackFlipY) flipBitmapY(bmp) else bmp
                try {
                    GLUtils.texSubImage2D(i(1), i(2), i(3), i(4), upload)
                } finally {
                    if (upload !== bmp) upload.recycle()
                }
            }
            "copyTexImage2D" -> GLES20.glCopyTexImage2D(i(1), i(2), i(3), i(4), i(5), i(6), i(7), i(8))
            "copyTexSubImage2D" -> GLES20.glCopyTexSubImage2D(i(1), i(2), i(3), i(4), i(5), i(6), i(7), i(8))

            // --- Framebuffers & Renderbuffers ---
            "createFramebuffer" -> {
                val out = IntArray(1)
                GLES20.glGenFramebuffers(1, out, 0)
                if (out[0] != 0) state.framebuffers[i(1)] = out[0]
            }
            "bindFramebuffer" -> {
                val id = i(2)
                GLES20.glBindFramebuffer(i(1), if (id == 0) 0 else (state.framebuffers[id] ?: 0))
            }
            "framebufferTexture2D" -> {
                val texId = i(4)
                GLES20.glFramebufferTexture2D(
                    i(1), i(2), i(3),
                    if (texId == 0) 0 else (state.textures[texId] ?: 0),
                    i(5),
                )
            }
            "framebufferRenderbuffer" -> {
                val rbId = i(4)
                GLES20.glFramebufferRenderbuffer(
                    i(1), i(2), i(3),
                    if (rbId == 0) 0 else (state.renderbuffers[rbId] ?: 0),
                )
            }
            "deleteFramebuffer" -> {
                state.framebuffers.remove(i(1))?.let { GLES20.glDeleteFramebuffers(1, intArrayOf(it), 0) }
            }
            "createRenderbuffer" -> {
                val out = IntArray(1)
                GLES20.glGenRenderbuffers(1, out, 0)
                if (out[0] != 0) state.renderbuffers[i(1)] = out[0]
            }
            "bindRenderbuffer" -> {
                val id = i(2)
                GLES20.glBindRenderbuffer(i(1), if (id == 0) 0 else (state.renderbuffers[id] ?: 0))
            }
            "renderbufferStorage" -> GLES20.glRenderbufferStorage(i(1), i(2), i(3), i(4))
            "deleteRenderbuffer" -> {
                state.renderbuffers.remove(i(1))?.let { GLES20.glDeleteRenderbuffers(1, intArrayOf(it), 0) }
            }
        }
    }

    private fun flipBitmapY(src: Bitmap): Bitmap {
        val m = Matrix().apply { postScale(1f, -1f, src.width / 2f, src.height / 2f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
    }

    // -------------------------------------------------------------------------
    // Synchronous Queries
    // -------------------------------------------------------------------------

    private fun executeQuery(query: JSONArray, state: ContextState): Any? {
        val name = query.optString(0, "")
        fun i(idx: Int): Int = query.optInt(idx, 0)

        return when (name) {
            "getShaderParameter" -> {
                val shader = state.shaders[i(1)] ?: return null
                val pname = i(2)
                val out = IntArray(1)
                GLES20.glGetShaderiv(shader, pname, out, 0)
                if (pname == GLES20.GL_COMPILE_STATUS || pname == GLES20.GL_DELETE_STATUS) {
                    out[0] != 0
                } else {
                    out[0]
                }
            }

            "getShaderInfoLog" -> {
                val shader = state.shaders[i(1)] ?: return ""
                GLES20.glGetShaderInfoLog(shader) ?: ""
            }

            "linkProgramInfo" -> {
                val prog = state.programs[i(1)] ?: return JSONObject()
                    .put("linked", false)
                    .put("attribs", JSONObject())
                val linkedArr = IntArray(1)
                GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkedArr, 0)
                val linked = linkedArr[0] != 0
                val attribs = JSONObject()
                if (linked) {
                    val countArr = IntArray(1)
                    GLES20.glGetProgramiv(prog, GLES20.GL_ACTIVE_ATTRIBUTES, countArr, 0)
                    val sizeArr = IntArray(1)
                    val typeArr = IntArray(1)
                    for (idx in 0 until countArr[0]) {
                        val attrName = GLES20.glGetActiveAttrib(prog, idx, sizeArr, 0, typeArr, 0)
                        if (!attrName.isNullOrEmpty()) {
                            val loc = GLES20.glGetAttribLocation(prog, attrName)
                            if (loc >= 0) attribs.put(attrName, loc)
                        }
                    }
                }
                JSONObject().put("linked", linked).put("attribs", attribs)
            }

            "getProgramParameter" -> {
                val prog = state.programs[i(1)] ?: return null
                val pname = i(2)
                val out = IntArray(1)
                GLES20.glGetProgramiv(prog, pname, out, 0)
                if (pname == GLES20.GL_LINK_STATUS ||
                    pname == GLES20.GL_VALIDATE_STATUS ||
                    pname == GLES20.GL_DELETE_STATUS
                ) {
                    out[0] != 0
                } else {
                    out[0]
                }
            }

            "getProgramInfoLog" -> {
                val prog = state.programs[i(1)] ?: return ""
                GLES20.glGetProgramInfoLog(prog) ?: ""
            }

            "getAttribLocation" -> {
                val prog = state.programs[i(1)] ?: return -1
                GLES20.glGetAttribLocation(prog, query.optString(2, ""))
            }

            "getUniformLocation" -> {
                val prog = state.programs[i(1)] ?: return false
                val uniformName = query.optString(2, "")
                val uniformId = i(3)
                val loc = GLES20.glGetUniformLocation(prog, uniformName)
                if (loc < 0) return false
                state.uniforms[uniformId] = loc
                true
            }

            "getActiveAttrib" -> {
                val prog = state.programs[i(1)] ?: return null
                val sizeArr = IntArray(1)
                val typeArr = IntArray(1)
                val attrName = GLES20.glGetActiveAttrib(prog, max(0, i(2)), sizeArr, 0, typeArr, 0)
                if (attrName.isNullOrEmpty()) null
                else JSONObject().put("name", attrName).put("size", sizeArr[0]).put("type", typeArr[0])
            }

            "getActiveUniform" -> {
                val prog = state.programs[i(1)] ?: return null
                val sizeArr = IntArray(1)
                val typeArr = IntArray(1)
                val uName = GLES20.glGetActiveUniform(prog, max(0, i(2)), sizeArr, 0, typeArr, 0)
                if (uName.isNullOrEmpty()) null
                else JSONObject().put("name", uName).put("size", sizeArr[0]).put("type", typeArr[0])
            }

            "getError" -> GLES20.glGetError()

            "isEnabled" -> GLES20.glIsEnabled(i(1))

            "checkFramebufferStatus" -> GLES20.glCheckFramebufferStatus(i(1))

            "getShaderPrecisionFormat" -> {
                val range = IntArray(2)
                val precision = IntArray(1)
                GLES20.glGetShaderPrecisionFormat(i(1), i(2), range, 0, precision, 0)
                JSONObject()
                    .put("rangeMin", range[0])
                    .put("rangeMax", range[1])
                    .put("precision", precision[0])
            }

            "getParameter" -> {
                val pname = i(1)
                when (pname) {
                    GLES20.GL_VENDOR, GLES20.GL_RENDERER, GLES20.GL_VERSION, GLES20.GL_SHADING_LANGUAGE_VERSION ->
                        GLES20.glGetString(pname) ?: ""
                    GLES20.GL_VIEWPORT, GLES20.GL_SCISSOR_BOX -> {
                        val vals = IntArray(4)
                        GLES20.glGetIntegerv(pname, vals, 0)
                        JSONArray(vals.toList())
                    }
                    GLES20.GL_MAX_VIEWPORT_DIMS -> {
                        val vals = IntArray(2)
                        GLES20.glGetIntegerv(pname, vals, 0)
                        JSONArray(vals.toList())
                    }
                    GLES20.GL_COLOR_CLEAR_VALUE, GLES20.GL_BLEND_COLOR -> {
                        val vals = FloatArray(4)
                        GLES20.glGetFloatv(pname, vals, 0)
                        JSONArray(vals.map { it.toDouble() })
                    }
                    GLES20.GL_DEPTH_RANGE, GLES20.GL_ALIASED_POINT_SIZE_RANGE, GLES20.GL_ALIASED_LINE_WIDTH_RANGE -> {
                        val vals = FloatArray(2)
                        GLES20.glGetFloatv(pname, vals, 0)
                        JSONArray(vals.map { it.toDouble() })
                    }
                    GLES20.GL_DEPTH_WRITEMASK -> {
                        val vals = BooleanArray(1)
                        GLES20.glGetBooleanv(pname, vals, 0)
                        vals[0]
                    }
                    else -> {
                        val vals = IntArray(1)
                        GLES20.glGetIntegerv(pname, vals, 0)
                        vals[0]
                    }
                }
            }

            else -> null
        }
    }
}
