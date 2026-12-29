package com.tinydevkit.tinykit.skyline

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import kotlin.math.hypot

/**
 * Recognizes tap, longpress, double-tap, pan/gesture, and hover-class state
 * from Flutter pointer events routed through Rust `skyline-ffi` hit-testing.
 */
class SkylineTouchGestureController(
    private val gateway: SkylinePageCommandGateway,
    private val emitPointer: (name: String, hit: JSONObject, x: Double, y: Double, touchId: Int) -> Unit,
    private val emitGesture: (
        nodeId: String,
        state: Int,
        x: Double,
        y: Double,
        startX: Double,
        startY: Double,
        deltaX: Double,
        deltaY: Double,
        velocityX: Double,
        velocityY: Double,
        tag: String,
        scale: Double,
        pointers: Int,
    ) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeHit: JSONObject? = null
    private var startX = 0.0
    private var startY = 0.0
    private var lastX = 0.0
    private var lastY = 0.0
    private var lastTimeMs = 0L
    private var moved = false
    private var longPressed = false
    private var gestureActive = false
    private var activeHoverNodeId: String? = null
    private var longPressRunnable: Runnable? = null
    private var hoverStartRunnable: Runnable? = null
    private var hoverStayRunnable: Runnable? = null

    fun handleTouchBegan(x: Double, y: Double, touchId: Int) {
        cancelTimers()
        val hit = gateway.hitTest(x, y)
        activeHit = hit
        startX = x
        startY = y
        lastX = x
        lastY = y
        lastTimeMs = System.currentTimeMillis()
        moved = false
        longPressed = false
        gestureActive = false

        if (hit != null) {
            emitPointer("touchstart", hit, x, y, touchId)
            val targetId = hit.optString("targetId")
            if (targetId.isNotEmpty()) {
                scheduleHoverStart(targetId)
                val lp = Runnable {
                    if (!moved && activeHit === hit) {
                        longPressed = true
                        emitPointer("longpress", hit, lastX, lastY, touchId)
                    }
                }
                longPressRunnable = lp
                handler.postDelayed(lp, 350L)

                if (hit.optBoolean("hasGesture", false)) {
                    gestureActive = true
                    emitGesture(
                        targetId, 1, x, y, startX, startY, 0.0, 0.0, 0.0, 0.0,
                        hit.optString("gestureTag", ""), 1.0, 1,
                    )
                }
            }
        }
    }

    fun handleTouchMoved(x: Double, y: Double, touchId: Int, scale: Double = 1.0, pointers: Int = 1) {
        val hit = activeHit ?: return
        val dist = hypot(x - startX, y - startY)
        if (dist > 10.0) {
            moved = true
            longPressRunnable?.let { handler.removeCallbacks(it) }
            longPressRunnable = null
        }
        val now = System.currentTimeMillis()
        val dtSec = ((now - lastTimeMs).coerceAtLeast(1L)) / 1000.0
        val dx = x - lastX
        val dy = y - lastY
        lastX = x
        lastY = y
        lastTimeMs = now

        emitPointer("touchmove", hit, x, y, touchId)
        val targetId = hit.optString("targetId")
        if (gestureActive && targetId.isNotEmpty()) {
            emitGesture(
                targetId, 2, x, y, startX, startY, dx, dy, dx / dtSec, dy / dtSec,
                hit.optString("gestureTag", ""), scale, pointers,
            )
        }
    }

    fun handleTouchEnded(x: Double, y: Double, touchId: Int, doubleTap: Boolean = false) {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
        val hit = activeHit ?: return
        activeHit = null
        val targetId = hit.optString("targetId")

        emitPointer("touchend", hit, x, y, touchId)
        if (gestureActive && targetId.isNotEmpty()) {
            gestureActive = false
            emitGesture(
                targetId, 3, x, y, startX, startY, x - lastX, y - lastY, 0.0, 0.0,
                hit.optString("gestureTag", ""), 1.0, 1,
            )
        }
        if (!moved && !longPressed) {
            emitPointer("tap", hit, x, y, touchId)
            if (doubleTap) {
                emitPointer("doubletap", hit, x, y, touchId)
            }
        }
        scheduleHoverEnd()
    }

    fun handleTouchCancelled(x: Double, y: Double, touchId: Int) {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
        val hit = activeHit ?: return
        activeHit = null
        val targetId = hit.optString("targetId")

        emitPointer("touchcancel", hit, x, y, touchId)
        if (gestureActive && targetId.isNotEmpty()) {
            gestureActive = false
            emitGesture(
                targetId, 4, x, y, startX, startY, 0.0, 0.0, 0.0, 0.0,
                hit.optString("gestureTag", ""), 1.0, 1,
            )
        }
        clearHoverImmediately()
    }

    fun dispose() {
        cancelTimers()
        clearHoverImmediately()
        activeHit = null
    }

    private fun scheduleHoverStart(targetId: String) {
        val cfg = gateway.hoverConfig(targetId) ?: return
        val hoverClass = cfg.optString("hoverClass")
        if (hoverClass.isEmpty() || hoverClass == "none") return
        val startTime = cfg.optLong("hoverStartTime", 50L).coerceAtLeast(0L)
        val r = Runnable {
            activeHoverNodeId = targetId
            gateway.setHoverActive(targetId, true)
        }
        hoverStartRunnable = r
        handler.postDelayed(r, startTime)
    }

    private fun scheduleHoverEnd() {
        hoverStartRunnable?.let { handler.removeCallbacks(it) }
        hoverStartRunnable = null
        val nodeId = activeHoverNodeId ?: return
        val stayTime = gateway.hoverConfig(nodeId)?.optLong("hoverStayTime", 400L)?.coerceAtLeast(0L) ?: 400L
        val r = Runnable {
            if (activeHoverNodeId == nodeId) {
                activeHoverNodeId = null
                gateway.setHoverActive(nodeId, false)
            }
        }
        hoverStayRunnable = r
        handler.postDelayed(r, stayTime)
    }

    private fun clearHoverImmediately() {
        hoverStartRunnable?.let { handler.removeCallbacks(it) }
        hoverStayRunnable?.let { handler.removeCallbacks(it) }
        hoverStartRunnable = null
        hoverStayRunnable = null
        val nodeId = activeHoverNodeId ?: return
        activeHoverNodeId = null
        gateway.setHoverActive(nodeId, false)
    }

    private fun cancelTimers() {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        hoverStartRunnable?.let { handler.removeCallbacks(it) }
        hoverStayRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
        hoverStartRunnable = null
        hoverStayRunnable = null
    }
}
