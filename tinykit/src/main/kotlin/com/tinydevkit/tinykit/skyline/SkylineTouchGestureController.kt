package com.tinydevkit.tinykit.skyline

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Processes raw pointer down/move/up/cancel events forwarded from Flutter `dart:ffi`
 * into WeChat touch, tap, longpress, hover, and Skyline gesture-handler events.
 *
 * Mirrors iOS `SkylineTouchGestureController.swift`.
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
    private val scheduler: SkylineTimerScheduler = MainLooperScheduler(),
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    private data class ActiveTouchState(
        val id: Int,
        val startX: Double,
        val startY: Double,
        var lastX: Double,
        var lastY: Double,
        var lastTimeMs: Long,
        val hit: JSONObject,
        var moved: Boolean = false,
        var longPressed: Boolean = false,
        var cancelLongPress: (() -> Unit)? = null,
        val claimedPanIds: LinkedHashSet<String> = LinkedHashSet(),
    )

    val hoverController = SkylineHoverController(
        gateway = gateway,
        isTouchActive = { activeTouch != null },
        scheduler = scheduler,
    )

    private var activeTouch: ActiveTouchState? = null

    fun handleTouchBegan(x: Double, y: Double, touchId: Int) {
        val hit = gateway.hitTest(x, y) ?: return
        activeTouch?.cancelLongPress?.invoke()

        val state = ActiveTouchState(
            id = touchId,
            startX = x,
            startY = y,
            lastX = x,
            lastY = y,
            lastTimeMs = nowMsProvider(),
            hit = hit,
        )
        state.cancelLongPress = scheduler.schedule(350L) {
            val current = activeTouch ?: return@schedule
            if (current.id != touchId || current.moved) return@schedule
            if (hit.optBoolean("disabled", false)) return@schedule
            current.longPressed = true
            emitPointer("longpress", hit, current.lastX, current.lastY, touchId)
        }
        activeTouch = state
        hoverController.startHover(extractPath(hit))
        emitPointer("touchstart", hit, x, y, touchId)
    }

    fun handleTouchMoved(x: Double, y: Double, touchId: Int, scale: Double = 1.0, pointers: Int = 1) {
        val state = activeTouch ?: return
        if (state.id != touchId) return
        val now = nowMsProvider()
        val dtSec = ((now - state.lastTimeMs).coerceAtLeast(1L)) / 1000.0
        val stepDx = x - state.lastX
        val stepDy = y - state.lastY
        val totalDx = x - state.startX
        val totalDy = y - state.startY

        if (hypot(totalDx, totalDy) > 6.0 || pointers >= 2) {
            if (!state.moved) {
                hoverController.endHover()
            }
            state.moved = true
            state.cancelLongPress?.invoke()
            state.cancelLongPress = null
        }

        val gestures = state.hit.optJSONArray("gestures")
        if (state.moved && gestures != null && gestures.length() > 0) {
            val vx = stepDx / dtSec
            val vy = stepDy / dtSec
            if (state.claimedPanIds.isEmpty()) {
                var primarySimultaneous = emptySet<String>()
                var primaryTag = ""
                for (i in 0 until gestures.length()) {
                    val g = gestures.optJSONObject(i) ?: continue
                    val gid = g.optString("id")
                    val kind = g.optString("kind")
                    if (gid.isEmpty() || kind.isEmpty()) continue
                    val tag = g.optString("tag", "")
                    val simList = extractStringSet(g.optJSONArray("simultaneousHandlers"))
                    val matches = kind == "pan"
                        || (kind == "scale" && pointers >= 2)
                        || (kind == "horizontal-drag" && abs(totalDx) >= abs(totalDy))
                        || (kind == "vertical-drag" && abs(totalDy) >= abs(totalDx))
                    if (!matches) continue
                    if (state.claimedPanIds.isEmpty()) {
                        state.claimedPanIds.add(gid)
                        primaryTag = tag
                        primarySimultaneous = simList
                        emitGesture(gid, 1, x, y, state.startX, state.startY, stepDx, stepDy, vx, vy, tag, scale, pointers)
                    } else if ((tag.isNotEmpty() && primarySimultaneous.contains(tag))
                        || (primaryTag.isNotEmpty() && simList.contains(primaryTag))
                    ) {
                        state.claimedPanIds.add(gid)
                        emitGesture(gid, 1, x, y, state.startX, state.startY, stepDx, stepDy, vx, vy, tag, scale, pointers)
                    }
                }
            }
            for (gid in state.claimedPanIds) {
                val tag = findGestureTag(gestures, gid)
                emitGesture(gid, 2, x, y, state.startX, state.startY, stepDx, stepDy, vx, vy, tag, scale, pointers)
            }
        }

        state.lastX = x
        state.lastY = y
        state.lastTimeMs = now
        emitPointer("touchmove", state.hit, x, y, touchId)
    }

    fun handleTouchEnded(x: Double, y: Double, touchId: Int, doubleTap: Boolean = false) {
        val state = activeTouch ?: return
        if (state.id != touchId) return
        activeTouch = null
        state.cancelLongPress?.invoke()
        state.cancelLongPress = null
        hoverController.endHover()

        for (gid in state.claimedPanIds) {
            emitGesture(gid, 3, x, y, state.startX, state.startY, 0.0, 0.0, 0.0, 0.0, "", 1.0, 1)
        }
        emitPointer("touchend", state.hit, x, y, touchId)

        if (!state.moved && !state.longPressed) {
            val releaseHit = gateway.hitTest(x, y) ?: state.hit
            if (releaseHit.optBoolean("disabled", false)) {
                return
            }
            val gestures = releaseHit.optJSONArray("gestures")
            if (gestures != null && gestures.length() > 0) {
                val targetKind = if (doubleTap) "double-tap" else "tap"
                val matched = findGestureByKind(gestures, targetKind)
                    ?: findGestureByKind(gestures, "tap")
                if (matched != null) {
                    val gid = matched.optString("id")
                    val tag = matched.optString("tag", "")
                    if (gid.isNotEmpty()) {
                        emitGesture(gid, 1, x, y, state.startX, state.startY, 0.0, 0.0, 0.0, 0.0, tag, 1.0, 1)
                        emitGesture(gid, 2, x, y, state.startX, state.startY, 0.0, 0.0, 0.0, 0.0, tag, 1.0, 1)
                        emitGesture(gid, 3, x, y, state.startX, state.startY, 0.0, 0.0, 0.0, 0.0, tag, 1.0, 1)
                    }
                }
            }
            emitPointer("tap", releaseHit, x, y, touchId)
        }
    }

    fun handleTouchCancelled(x: Double, y: Double, touchId: Int) {
        val state = activeTouch ?: return
        if (state.id != touchId) return
        activeTouch = null
        state.cancelLongPress?.invoke()
        state.cancelLongPress = null
        hoverController.endHover()

        for (gid in state.claimedPanIds) {
            emitGesture(gid, 4, x, y, state.startX, state.startY, 0.0, 0.0, 0.0, 0.0, "", 1.0, 1)
        }
        emitPointer("touchcancel", state.hit, x, y, touchId)
    }

    fun dispose() {
        hoverController.dispose()
        activeTouch?.cancelLongPress?.invoke()
        activeTouch = null
    }

    private fun extractPath(hit: JSONObject): List<String> {
        val arr = hit.optJSONArray("path") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val id = arr.optString(i)
                if (id.isNotEmpty()) add(id)
            }
        }
    }

    private fun extractStringSet(arr: JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        return buildSet {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotEmpty()) add(s)
            }
        }
    }

    private fun findGestureTag(gestures: JSONArray, gid: String): String {
        for (i in 0 until gestures.length()) {
            val g = gestures.optJSONObject(i) ?: continue
            if (g.optString("id") == gid) return g.optString("tag", "")
        }
        return ""
    }

    private fun findGestureByKind(gestures: JSONArray, kind: String): JSONObject? {
        for (i in 0 until gestures.length()) {
            val g = gestures.optJSONObject(i) ?: continue
            if (g.optString("kind") == kind) return g
        }
        return null
    }
}
