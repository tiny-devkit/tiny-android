package com.tinydevkit.tinykit.skyline

import android.os.Handler
import android.os.Looper

interface SkylineTimerScheduler {
    fun schedule(delayMs: Long, task: Runnable): () -> Unit
}

internal class MainLooperScheduler : SkylineTimerScheduler {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun schedule(delayMs: Long, task: Runnable): () -> Unit {
        handler.postDelayed(task, delayMs.coerceAtLeast(0L))
        return { handler.removeCallbacks(task) }
    }
}

/**
 * Manages `hover-class`, `hover-start-time`, `hover-stay-time`, and
 * `hover-stop-propagation` timers along the hit ancestor path for one Skyline page.
 *
 * Mirrors iOS `SkylineHoverController.swift`.
 */
class SkylineHoverController(
    private val gateway: SkylinePageCommandGateway,
    private val isTouchActive: () -> Boolean,
    private val scheduler: SkylineTimerScheduler = MainLooperScheduler(),
) {
    private val activeHoverIds = LinkedHashSet<String>()
    private val pendingHoverIds = LinkedHashSet<String>()
    private val hoverNodeGenerations = HashMap<String, Long>()
    private val hoverCancels = HashMap<String, () -> Unit>()
    private var disposed = false

    fun startHover(path: List<String>) {
        if (disposed) return
        for (nodeId in path) {
            val cfg = gateway.hoverConfig(nodeId) ?: continue
            val classes = cfg.optJSONArray("classes")
            if (classes == null || classes.length() == 0) continue

            val gen = nextHoverGeneration(nodeId)
            hoverCancels.remove(nodeId)?.invoke()

            val stopPropagation = cfg.optBoolean("stopPropagation", false)
            if (activeHoverIds.contains(nodeId)) {
                pendingHoverIds.remove(nodeId)
                if (stopPropagation) break
                continue
            }

            val startMs = cfg.optDouble("startTime", 50.0).toLong().coerceAtLeast(0L)
            val activate = Runnable {
                if (disposed || hoverNodeGenerations[nodeId] != gen || !isTouchActive()) return@Runnable
                pendingHoverIds.remove(nodeId)
                hoverCancels.remove(nodeId)
                activeHoverIds.add(nodeId)
                gateway.setHoverActive(nodeId, true)
            }
            if (startMs <= 0L) {
                activate.run()
            } else {
                pendingHoverIds.add(nodeId)
                hoverCancels[nodeId] = scheduler.schedule(startMs, activate)
            }
            if (stopPropagation) break
        }
    }

    fun endHover() {
        if (disposed) return
        for (nodeId in pendingHoverIds.toList()) {
            nextHoverGeneration(nodeId)
            hoverCancels.remove(nodeId)?.invoke()
        }
        pendingHoverIds.clear()

        for (nodeId in activeHoverIds.toList()) {
            val endGen = nextHoverGeneration(nodeId)
            val stayMs = gateway.hoverConfig(nodeId)?.optDouble("stayTime", 400.0)?.toLong()?.coerceAtLeast(0L) ?: 400L
            hoverCancels.remove(nodeId)?.invoke()
            val deactivate = Runnable {
                if (disposed || hoverNodeGenerations[nodeId] != endGen) return@Runnable
                activeHoverIds.remove(nodeId)
                hoverCancels.remove(nodeId)
                gateway.setHoverActive(nodeId, false)
            }
            if (stayMs <= 0L) {
                deactivate.run()
            } else {
                hoverCancels[nodeId] = scheduler.schedule(stayMs, deactivate)
            }
        }
    }

    fun dispose() {
        disposed = true
        for (cancel in hoverCancels.values) cancel()
        hoverCancels.clear()
        pendingHoverIds.clear()
        activeHoverIds.clear()
        hoverNodeGenerations.clear()
    }

    private fun nextHoverGeneration(nodeId: String): Long {
        val next = (hoverNodeGenerations[nodeId] ?: 0L) + 1L
        hoverNodeGenerations[nodeId] = next
        return next
    }
}
