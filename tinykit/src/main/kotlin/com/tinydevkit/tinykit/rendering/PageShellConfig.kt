package com.tinydevkit.tinykit.rendering

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Page-shell behavior & appearance resolved from `app.json.window` + `page.json`,
 * plus dynamic runtime overrides (`wx.setBackgroundColor`, `wx.setBackgroundTextStyle`,
 * `<page-meta>`). Mirrors iOS `PageShellConfig.swift`.
 */
data class PageShellConfig(
    val enablePullDownRefresh: Boolean = false,
    val onReachBottomDistance: Float = 50f,
    val disableScroll: Boolean = false,
    val backgroundColor: String = "#ffffff",
    val backgroundColorTop: String = "#ffffff",
    val backgroundColorBottom: String = "#ffffff",
    val backgroundTextStyle: String = "dark",
    val pageOrientation: String = "portrait",
    val homeButton: Boolean? = null,
)

/** Optional transition animation for `wx.setNavigationBarColor` and `<navigation-bar>`. */
data class NavColorAnimation(
    val durationMs: Int,
    val timingFunc: String = "linear",
)

object TinyColorUtils {
    fun parseHex(raw: String, fallback: Int = Color.WHITE): Int {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        val normalized = if (trimmed.startsWith("#") && trimmed.length == 4) {
            "#${trimmed[1]}${trimmed[1]}${trimmed[2]}${trimmed[2]}${trimmed[3]}${trimmed[3]}"
        } else {
            trimmed
        }
        return runCatching { Color.parseColor(normalized) }.getOrDefault(fallback)
    }

    fun rgbaBytes(raw: String, fallbackColor: Int = Color.WHITE): ByteArray {
        val color = parseHex(raw, fallbackColor)
        return byteArrayOf(
            Color.red(color).toByte(),
            Color.green(color).toByte(),
            Color.blue(color).toByte(),
            Color.alpha(color).toByte(),
        )
    }
}

/**
 * Lightweight WeChat-style 3-dot pull-down refresh container for Android WebView.
 *
 * - Draws the 3 pulsing dots in `backgroundColorTop` above the translated `WebView`.
 * - Honors `enablePullDownRefresh`, `disableScroll`, and `backgroundTextStyle` (`dark`/`light`).
 * - Supports both interactive pull-down and programmatic `startPullDownRefresh`/`stopPullDownRefresh`.
 */
class PullDownRefreshLayout(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val thresholdPx = 54f * density
    private val maxPullPx = 120f * density

    private var webView: WebView? = null
    private var enablePullDownRefresh = false
    private var disableScroll = false
    private var topBackdropColor = Color.WHITE
    private var lightDots = false

    private var pullOffsetPx = 0f
    private var refreshing = false
    private var pulling = false
    private var downY = 0f
    private var lastY = 0f

    private var settleAnimator: ValueAnimator? = null
    private var blinkPhase = 0f
    private var blinkStartMs = 0L
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val backdropPaint = Paint().apply { style = Paint.Style.FILL }

    private val blinkRunnable = object : Runnable {
        override fun run() {
            if (!refreshing) return
            val elapsed = (System.currentTimeMillis() - blinkStartMs) % 900L
            blinkPhase = elapsed / 900f
            invalidate()
            postOnAnimationDelayed(this, 32L)
        }
    }

    var onRefreshTriggered: (() -> Unit)? = null

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.WHITE)
    }

    fun attachWebView(wv: WebView) {
        webView = wv
        removeAllViews()
        addView(wv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun configure(config: PageShellConfig) {
        enablePullDownRefresh = config.enablePullDownRefresh
        disableScroll = config.disableScroll
        val bg = TinyColorUtils.parseHex(config.backgroundColor, Color.WHITE)
        topBackdropColor = TinyColorUtils.parseHex(config.backgroundColorTop, bg)
        lightDots = config.backgroundTextStyle.equals("light", ignoreCase = true)
        setBackgroundColor(bg)
        webView?.setBackgroundColor(Color.WHITE)
        if (!enablePullDownRefresh || disableScroll) {
            setRefreshing(false)
        }
        invalidate()
    }

    fun setRefreshing(active: Boolean) {
        if (active == refreshing && (!active || pullOffsetPx >= thresholdPx * 0.9f)) return
        refreshing = active
        removeCallbacks(blinkRunnable)
        if (active) {
            blinkStartMs = System.currentTimeMillis()
            animateOffsetTo(thresholdPx)
            postOnAnimation(blinkRunnable)
        } else {
            pulling = false
            animateOffsetTo(0f)
        }
    }

    fun release() {
        removeCallbacks(blinkRunnable)
        settleAnimator?.cancel()
        settleAnimator = null
        refreshing = false
        pulling = false
        onRefreshTriggered = null
    }

    private fun applyOffset(px: Float) {
        pullOffsetPx = px.coerceIn(0f, maxPullPx)
        webView?.translationY = pullOffsetPx
        invalidate()
    }

    private fun animateOffsetTo(target: Float) {
        settleAnimator?.cancel()
        val start = pullOffsetPx
        if (kotlin.math.abs(target - start) < 0.5f) {
            applyOffset(target)
            return
        }
        settleAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                applyOffset(anim.animatedValue as Float)
            }
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (disableScroll || !enablePullDownRefresh) return false
        val wv = webView ?: return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = ev.y
                lastY = ev.y
                pulling = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - downY
                val atTop = wv.scrollY <= 0 && !wv.canScrollVertically(-1)
                if (!refreshing && atTop && dy > touchSlop) {
                    settleAnimator?.cancel()
                    pulling = true
                    lastY = ev.y
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pulling = false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (disableScroll || !enablePullDownRefresh || !pulling) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val delta = (ev.y - lastY) * 0.5f
                lastY = ev.y
                applyOffset(pullOffsetPx + delta)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pulling = false
                if (pullOffsetPx >= thresholdPx) {
                    setRefreshing(true)
                    onRefreshTriggered?.invoke()
                } else {
                    animateOffsetTo(0f)
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pullOffsetPx <= 4f) return
        backdropPaint.color = topBackdropColor
        canvas.drawRect(0f, 0f, width.toFloat(), min(height.toFloat(), pullOffsetPx), backdropPaint)
        val dotRadius = 3.2f * density
        val dotGap = 14f * density
        val cx = width * 0.5f
        val cy = min(pullOffsetPx, thresholdPx) * 0.5f
        val baseRgb = if (lightDots) Color.WHITE else Color.rgb(102, 102, 102)
        val progress = (pullOffsetPx / thresholdPx).coerceIn(0f, 1f)
        for (i in 0..2) {
            val alpha = if (refreshing) {
                val wave = sin(blinkPhase * 2.0 * PI - i * 1.1).toFloat()
                (0.28f + 0.65f * ((wave + 1f) * 0.5f)).coerceIn(0f, 1f)
            } else {
                (0.25f + 0.65f * progress).coerceIn(0f, 0.9f)
            }
            dotPaint.color = Color.argb(
                (alpha * 255).toInt(),
                Color.red(baseRgb),
                Color.green(baseRgb),
                Color.blue(baseRgb),
            )
            canvas.drawCircle(cx + (i - 1) * dotGap, cy, dotRadius, dotPaint)
        }
    }
}
