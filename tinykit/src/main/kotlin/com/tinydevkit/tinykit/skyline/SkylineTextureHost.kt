package com.tinydevkit.tinykit.skyline

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.SurfaceTexture
import android.view.Surface
import io.flutter.view.TextureRegistry

/**
 * Manages Android Flutter external textures (`TextureRegistry.SurfaceTextureEntry`)
 * per `SkylineWindowSession` so native `<canvas>`, `<video>`, and `<camera>` frames
 * composite directly inside Skyline's `RenderSkylineBox` layer tree via `TextureLayer`.
 *
 * Mirrors iOS `SkylineTextureHost.swift`.
 */
class SkylineTextureHost(
    private val registry: TextureRegistry?,
) {
    private class Entry(
        val textureEntry: TextureRegistry.SurfaceTextureEntry,
        var surface: Surface? = null,
        var width: Int = 0,
        var height: Int = 0,
    )

    private val entries = LinkedHashMap<Long, Entry>()

    fun registerTexture(): Long {
        val reg = registry ?: return -1L
        val texEntry = reg.createSurfaceTexture()
        val id = texEntry.id()
        entries[id] = Entry(texEntry)
        return id
    }

    fun submitBitmap(textureId: Long, bitmap: Bitmap) {
        val entry = entries[textureId] ?: return
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val st = entry.textureEntry.surfaceTexture()
        if (entry.width != w || entry.height != h) {
            st.setDefaultBufferSize(w, h)
            entry.width = w
            entry.height = h
        }
        val surface = entry.surface ?: Surface(st).also { entry.surface = it }
        if (!surface.isValid) return
        runCatching {
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                canvas.drawBitmap(bitmap, 0f, 0f, null)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        }
    }

    fun surfaceTexture(textureId: Long): SurfaceTexture? =
        entries[textureId]?.textureEntry?.surfaceTexture()

    fun unregisterTexture(textureId: Long) {
        val entry = entries.remove(textureId) ?: return
        runCatching { entry.surface?.release() }
        entry.surface = null
        runCatching { entry.textureEntry.release() }
    }

    fun dispose() {
        for (id in entries.keys.toList()) {
            unregisterTexture(id)
        }
    }
}
