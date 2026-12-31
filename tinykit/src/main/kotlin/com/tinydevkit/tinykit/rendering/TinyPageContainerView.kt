package com.tinydevkit.tinykit.rendering

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.tinydevkit.tinykit.NavState
import kotlin.math.abs

/**
 * Per-page host container that owns a single page's optional native navigation bar
 * alongside its render surface (`WebViewRenderSurface` or `SkylineRenderSurface`).
 *
 * Mirrors iOS `TinyPageContainerView.swift`:
 * Keeping navigation chrome per-page inside a fixed full-screen host viewport prevents
 * the outgoing page from jumping when transitioning between `default` and `custom` pages.
 */
class TinyPageContainerView(
    context: Context,
    val contentView: View,
    private val fallbackStatusBarPx: Int,
    private var nav: NavState,
    private var title: String,
    private var canBack: Boolean,
    private var showHome: Boolean = false,
    private val onBack: () -> Unit,
    private val onHome: () -> Unit = {},
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private fun dp(value: Float): Int = (value * density + 0.5f).toInt()

    private var statusBarTopPx: Int = fallbackStatusBarPx
    private val navBarView = FrameLayout(context)
    private val hairlineView = View(context)
    private val titleRow = LinearLayout(context)
    private val loadingSpinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall)
    private val titleView = TextView(context)
    private val backButton = ChevronBackView(context)
    private val homeButton = HomeIconView(context)
    private var currentNavBgColor: Int = Color.WHITE
    private var currentNavFgColor: Int = Color.rgb(17, 17, 17)
    private var navColorAnimator: ValueAnimator? = null

    val isCustomNavigation: Boolean get() = nav.custom

    init {
        setBackgroundColor(Color.WHITE)
        clipChildren = true
        clipToPadding = true

        (contentView.parent as? ViewGroup)?.removeView(contentView)
        addView(
            contentView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        hairlineView.setBackgroundColor(Color.argb(34, 128, 128, 128))
        navBarView.addView(
            hairlineView,
            LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dp(0.5f)), Gravity.BOTTOM),
        )

        backButton.contentDescription = "返回"
        backButton.setOnClickListener { onBack() }
        navBarView.addView(backButton)

        homeButton.contentDescription = "首页"
        homeButton.setOnClickListener { onHome() }
        navBarView.addView(homeButton)

        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = Gravity.CENTER
        loadingSpinner.isIndeterminate = true
        val spinnerSize = dp(15f)
        val spinnerLp = LinearLayout.LayoutParams(spinnerSize, spinnerSize).apply {
            marginEnd = dp(6f)
        }
        loadingSpinner.visibility = View.GONE
        titleRow.addView(loadingSpinner, spinnerLp)

        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        titleView.maxLines = 1
        titleView.ellipsize = TextUtils.TruncateAt.END
        titleView.gravity = Gravity.CENTER
        titleRow.addView(
            titleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        navBarView.addView(titleRow)
        addView(navBarView)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val resolved = resolveStatusBarTopPx(insets)
            if (resolved != statusBarTopPx) {
                statusBarTopPx = resolved
                applyLayoutBounds()
            }
            insets
        }

        applyNavAppearance(animation = null)
        applyLayoutBounds()
    }

    fun setPageBackgroundColor(color: Int) {
        setBackgroundColor(color)
    }

    private fun resolveStatusBarTopPx(insets: WindowInsetsCompat?): Int {
        val top = insets
            ?.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            ?.top
            ?: 0
        return if (top > 0) top else fallbackStatusBarPx
    }

    fun updateNav(
        nav: NavState,
        title: String,
        canBack: Boolean,
        showHome: Boolean? = null,
        animation: NavColorAnimation? = null,
    ) {
        val layoutChanged = this.nav.custom != nav.custom || this.canBack != canBack || (showHome != null && this.showHome != showHome)
        this.nav = nav
        this.title = title
        this.canBack = canBack
        if (showHome != null) this.showHome = showHome
        applyNavAppearance(animation = animation)
        if (layoutChanged) {
            applyLayoutBounds()
            requestLayout()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val resolved = resolveStatusBarTopPx(ViewCompat.getRootWindowInsets(this))
        if (resolved != statusBarTopPx) {
            statusBarTopPx = resolved
            applyLayoutBounds()
        }
        ViewCompat.requestApplyInsets(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyLayoutBounds()
    }

    private fun applyLayoutBounds() {
        val barHeightPx = dp(44f)
        val navTotalPx = statusBarTopPx + barHeightPx

        if (nav.custom) {
            navBarView.visibility = View.GONE
            val contentLp = (contentView.layoutParams as? LayoutParams)
                ?: LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            if (contentLp.topMargin != 0) {
                contentLp.topMargin = 0
                contentView.layoutParams = contentLp
            }
            return
        }

        navBarView.visibility = View.VISIBLE
        navBarView.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, navTotalPx, Gravity.TOP)

        val backSize = dp(36f)
        backButton.layoutParams = LayoutParams(backSize, backSize, Gravity.TOP or Gravity.START).apply {
            marginStart = dp(6f)
            topMargin = statusBarTopPx + (barHeightPx - backSize) / 2
        }
        homeButton.layoutParams = LayoutParams(backSize, backSize, Gravity.TOP or Gravity.START).apply {
            marginStart = dp(if (canBack) 42f else 8f)
            topMargin = statusBarTopPx + (barHeightPx - backSize) / 2
        }

        val sidePad = dp(104f)
        titleRow.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, barHeightPx, Gravity.TOP).apply {
            topMargin = statusBarTopPx
            marginStart = sidePad
            marginEnd = sidePad
        }

        val contentLp = (contentView.layoutParams as? LayoutParams)
            ?: LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        if (contentLp.topMargin != navTotalPx) {
            contentLp.topMargin = navTotalPx
            contentView.layoutParams = contentLp
        }
        navBarView.bringToFront()
    }

    private fun applyNavAppearance(animation: NavColorAnimation?) {
        val isWhite = nav.textStyle.equals("white", ignoreCase = true)
        val targetFg = if (isWhite) Color.WHITE else Color.rgb(17, 17, 17)
        val targetBg = parseHexColor(nav.backgroundColor, Color.WHITE)
        titleView.text = title
        backButton.visibility = if (canBack) View.VISIBLE else View.GONE
        homeButton.visibility = if (showHome) View.VISIBLE else View.GONE
        loadingSpinner.visibility = if (nav.loading) View.VISIBLE else View.GONE
        navBarView.visibility = if (nav.custom) View.GONE else View.VISIBLE

        navColorAnimator?.cancel()
        navColorAnimator = null
        if (animation != null && animation.durationMs > 0) {
            val startBg = currentNavBgColor
            val startFg = currentNavFgColor
            val evaluator = ArgbEvaluator()
            navColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = animation.durationMs.toLong()
                interpolator = when (animation.timingFunc) {
                    "easeIn" -> AccelerateInterpolator()
                    "easeOut" -> DecelerateInterpolator()
                    "easeInOut" -> AccelerateDecelerateInterpolator()
                    else -> LinearInterpolator()
                }
                addUpdateListener { anim ->
                    val frac = anim.animatedValue as Float
                    val bg = evaluator.evaluate(frac, startBg, targetBg) as Int
                    val fg = evaluator.evaluate(frac, startFg, targetFg) as Int
                    currentNavBgColor = bg
                    currentNavFgColor = fg
                    navBarView.setBackgroundColor(bg)
                    titleView.setTextColor(fg)
                    backButton.setStrokeColor(fg)
                    homeButton.setStrokeColor(fg)
                }
                start()
            }
        } else {
            currentNavBgColor = targetBg
            currentNavFgColor = targetFg
            navBarView.setBackgroundColor(targetBg)
            titleView.setTextColor(targetFg)
            backButton.setStrokeColor(targetFg)
            homeButton.setStrokeColor(targetFg)
        }
    }

    private fun parseHexColor(raw: String, fallback: Int): Int {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        val normalized = if (trimmed.startsWith("#") && trimmed.length == 4) {
            val r = trimmed[1]
            val g = trimmed[2]
            val b = trimmed[3]
            "#$r$r$g$g$b$b"
        } else {
            trimmed
        }
        return runCatching { Color.parseColor(normalized) }.getOrDefault(fallback)
    }

    private class ChevronBackView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.BLACK
            strokeWidth = context.resources.displayMetrics.density * 2.1f
        }
        private val path = Path()

        fun setStrokeColor(color: Int) {
            paint.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val d = context.resources.displayMetrics.density
            val halfH = 7.5f * d
            val w = 7.0f * d
            path.reset()
            path.moveTo(cx + w * 0.45f, cy - halfH)
            path.lineTo(cx - w * 0.55f, cy)
            path.lineTo(cx + w * 0.45f, cy + halfH)
            canvas.drawPath(path, paint)
        }
    }

    private class HomeIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.BLACK
            strokeWidth = context.resources.displayMetrics.density * 1.8f
        }
        private val path = Path()

        fun setStrokeColor(color: Int) {
            paint.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val d = context.resources.displayMetrics.density
            path.reset()
            // Roof
            path.moveTo(cx - 8f * d, cy - 0.5f * d)
            path.lineTo(cx, cy - 7.5f * d)
            path.lineTo(cx + 8f * d, cy - 0.5f * d)
            // Walls
            path.moveTo(cx - 5.5f * d, cy + 1f * d)
            path.lineTo(cx - 5.5f * d, cy + 7.5f * d)
            path.lineTo(cx + 5.5f * d, cy + 7.5f * d)
            path.lineTo(cx + 5.5f * d, cy + 1f * d)
            canvas.drawPath(path, paint)
        }
    }
}

/**
 * Full-screen host container managing stacked `TinyPageContainerView`s with
 * native push/pop/fade animations and left-edge interactive swipe-back gesture.
 *
 * Mirrors iOS `HostViewportView` + `animatePageTransition` + `handleBackEdgePan`.
 */
class TinyPageStackHost(context: Context) : FrameLayout(context) {
    enum class TransitionKind { PUSH, POP, FADE }

    var onViewportChanged: ((widthDp: Double, heightDp: Double) -> Unit)? = null
    var canInteractivePop: (() -> Boolean)? = null
    var resolveInteractiveViews: (() -> Pair<View, View>?)? = null
    var onInteractivePopCommit: (() -> Unit)? = null
    var onInteractivePopCancelled: (() -> Unit)? = null

    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val edgeWidthPx = (32f * density).toInt()
    private val slideElevationPx = 8f * density
    private val interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1.0f)

    private var lastWidth = 0
    private var lastHeight = 0
    private var activeFadeAnimator: AnimatorSet? = null
    private val activeSprings = mutableListOf<SpringAnimation>()

    // Interactive left-edge swipe-back state
    private var trackingEdge = false
    private var draggingBack = false
    private var downX = 0f
    private var downY = 0f
    private var lastReleaseVelocityX = 0f
    private var velocityTracker: VelocityTracker? = null
    private var dragTopView: View? = null
    private var dragUnderView: View? = null
    private var pendingCommitResetRunnable: Runnable? = null

    private fun isTransitionActive(): Boolean =
        activeFadeAnimator != null || activeSprings.isNotEmpty()

    private fun cancelActiveTransitions() {
        activeFadeAnimator?.cancel()
        activeFadeAnimator = null
        if (activeSprings.isNotEmpty()) {
            val copy = activeSprings.toList()
            activeSprings.clear()
            for (s in copy) s.cancel()
        }
    }

    private fun setHardwareLayer(view: View?, enabled: Boolean) {
        view ?: return
        val target = if (enabled) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE
        if (view.layerType != target) {
            view.setLayerType(target, null)
        }
    }

    init {
        setBackgroundColor(Color.WHITE)
        clipChildren = true
        clipToPadding = true
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // Never allow child WebView/FlutterView to block an active left-edge back swipe.
        if (disallowIntercept && (trackingEdge || draggingBack)) {
            return
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.requestApplyInsets(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != lastWidth || h != lastHeight)) {
            lastWidth = w
            lastHeight = h
            onViewportChanged?.invoke(w / density.toDouble(), h / density.toDouble())
        }
    }

    fun addPageContainer(pageView: View) {
        if (pageView.parent !== this) {
            (pageView.parent as? ViewGroup)?.removeView(pageView)
            addView(pageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    fun removePageContainer(pageView: View) {
        if (pageView.parent === this) {
            removeView(pageView)
        }
    }

    fun animateTransition(
        oldView: View?,
        newView: View,
        kind: TransitionKind,
        interactive: Boolean = false,
        onComplete: () -> Unit,
    ) {
        cancelPendingCommitReset()
        cancelActiveTransitions()
        val w = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        val releaseVx = if (interactive) lastReleaseVelocityX else 0f
        lastReleaseVelocityX = 0f

        newView.visibility = View.VISIBLE
        newView.alpha = 1f

        if (kind == TransitionKind.FADE) {
            val anims = mutableListOf<Animator>()
            newView.translationX = 0f
            newView.elevation = 0f
            newView.alpha = 0f
            newView.bringToFront()
            anims += ObjectAnimator.ofFloat(newView, View.ALPHA, 0f, 1f)
            if (oldView != null && oldView !== newView) {
                oldView.elevation = 0f
                anims += ObjectAnimator.ofFloat(oldView, View.ALPHA, oldView.alpha, 0f)
            }
            val set = AnimatorSet().apply {
                playTogether(anims)
                duration = 200L
                interpolator = this@TinyPageStackHost.interpolator
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: Animator) {
                        if (activeFadeAnimator === this@apply) activeFadeAnimator = null
                        oldView?.translationX = 0f
                        oldView?.alpha = 1f
                        oldView?.elevation = 0f
                        newView.translationX = 0f
                        newView.alpha = 1f
                        newView.elevation = 0f
                        if (!cancelled) newView.bringToFront()
                        onComplete()
                    }
                })
            }
            activeFadeAnimator = set
            set.start()
            return
        }

        // Critically-damped Spring physics for PUSH and POP (matching iOS UINavigationController)
        val stiffness = if (interactive) 480f else 420f
        val finish: (Boolean) -> Unit = { cancelled ->
            setHardwareLayer(oldView, false)
            setHardwareLayer(newView, false)
            oldView?.translationX = 0f
            oldView?.alpha = 1f
            oldView?.elevation = 0f
            newView.translationX = 0f
            newView.alpha = 1f
            newView.elevation = 0f
            if (!cancelled) {
                newView.bringToFront()
            }
            onComplete()
        }

        val springs = mutableListOf<SpringAnimation>()
        when (kind) {
            TransitionKind.PUSH -> {
                newView.translationX = w
                newView.elevation = slideElevationPx
                newView.bringToFront()
                setHardwareLayer(newView, true)
                setHardwareLayer(oldView, true)
                springs += SpringAnimation(newView, DynamicAnimation.TRANSLATION_X, 0f).apply {
                    spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                    spring.stiffness = stiffness
                }
                if (oldView != null && oldView !== newView) {
                    oldView.elevation = 0f
                    springs += SpringAnimation(oldView, DynamicAnimation.TRANSLATION_X, -w * 0.32f).apply {
                        spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                        spring.stiffness = stiffness
                    }
                }
            }
            TransitionKind.POP -> {
                if (oldView != null && oldView !== newView) {
                    if (!interactive) {
                        newView.translationX = -w * 0.32f
                    }
                    newView.elevation = 0f
                    oldView.elevation = slideElevationPx
                    val oldIndex = indexOfChild(oldView)
                    if (oldIndex >= 0) {
                        removeView(newView)
                        addView(newView, oldIndex)
                    }
                    setHardwareLayer(newView, true)
                    setHardwareLayer(oldView, true)
                    springs += SpringAnimation(oldView, DynamicAnimation.TRANSLATION_X, w).apply {
                        spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                        spring.stiffness = stiffness
                        if (releaseVx > 0f) setStartVelocity(releaseVx)
                    }
                    springs += SpringAnimation(newView, DynamicAnimation.TRANSLATION_X, 0f).apply {
                        spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                        spring.stiffness = stiffness
                        if (releaseVx > 0f) setStartVelocity(releaseVx * 0.32f)
                    }
                } else {
                    newView.translationX = 0f
                    newView.elevation = 0f
                    newView.bringToFront()
                }
            }
            TransitionKind.FADE -> Unit
        }

        if (springs.isEmpty()) {
            finish(false)
            return
        }

        var remaining = springs.size
        var anyCancelled = false
        for (springAnim in springs) {
            springAnim.addEndListener { anim, canceled, _, _ ->
                activeSprings.remove(anim)
                if (canceled) anyCancelled = true
                remaining -= 1
                if (remaining == 0) {
                    finish(anyCancelled)
                }
            }
            activeSprings.add(springAnim)
        }
        for (springAnim in springs) {
            springAnim.start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isTransitionActive()) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                trackingEdge = ev.x <= edgeWidthPx && (canInteractivePop?.invoke() == true)
                draggingBack = false
                downX = ev.x
                downY = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (trackingEdge && !draggingBack) {
                    val dx = ev.x - downX
                    val dy = abs(ev.y - downY)
                    if (dx > touchSlop && dx > dy * 1.25f) {
                        val pair = resolveInteractiveViews?.invoke()
                        if (pair != null) {
                            draggingBack = true
                            dragTopView = pair.first
                            dragUnderView = pair.second
                            pair.second.visibility = View.VISIBLE
                            pair.second.alpha = 1f
                            pair.second.elevation = 0f
                            val w = width.toFloat().coerceAtLeast(1f)
                            pair.second.translationX = -w * 0.32f
                            // Ensure top stays strictly above under during interactive swipe
                            val topIdx = indexOfChild(pair.first)
                            val underIdx = indexOfChild(pair.second)
                            if (topIdx >= 0 && underIdx >= 0 && underIdx > topIdx) {
                                pair.first.bringToFront()
                            }
                            pair.first.elevation = slideElevationPx
                            velocityTracker?.recycle()
                            velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                            return true
                        }
                        trackingEdge = false
                    } else if (dy > touchSlop * 1.5f) {
                        trackingEdge = false
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                trackingEdge = false
            }
        }
        return draggingBack
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!draggingBack) return super.onTouchEvent(ev)
        val top = dragTopView ?: return false
        val under = dragUnderView ?: return false
        val w = width.toFloat().coerceAtLeast(1f)
        velocityTracker?.addMovement(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = (ev.x - downX).coerceIn(0f, w)
                val progress = dx / w
                top.translationX = dx
                under.translationX = -w * 0.32f * (1f - progress)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null

                val dx = (ev.x - downX).coerceIn(0f, w)
                val shouldPop = ev.actionMasked == MotionEvent.ACTION_UP && (dx > w * 0.30f || vx > 500f)
                draggingBack = false
                trackingEdge = false
                dragTopView = null
                dragUnderView = null

                if (shouldPop) {
                    lastReleaseVelocityX = vx.coerceAtLeast(0f)
                    // Safety fallback matching iOS: if navigateBack doesn't transition within 800ms, snap back cleanly.
                    cancelPendingCommitReset()
                    val resetRunnable = Runnable {
                        pendingCommitResetRunnable = null
                        snapBackInteractiveViews(top, under, w, 0f)
                        onInteractivePopCancelled?.invoke()
                    }
                    pendingCommitResetRunnable = resetRunnable
                    postDelayed(resetRunnable, 800L)
                    onInteractivePopCommit?.invoke()
                } else {
                    snapBackInteractiveViews(top, under, w, vx)
                }
            }
        }
        return true
    }

    private fun snapBackInteractiveViews(top: View, under: View, w: Float, startVelocityX: Float) {
        cancelActiveTransitions()
        setHardwareLayer(top, true)
        setHardwareLayer(under, true)
        val topSpring = SpringAnimation(top, DynamicAnimation.TRANSLATION_X, 0f).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 500f
            setStartVelocity(startVelocityX)
        }
        val underSpring = SpringAnimation(under, DynamicAnimation.TRANSLATION_X, -w * 0.32f).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 500f
            setStartVelocity(startVelocityX * 0.32f)
        }
        var remaining = 2
        val onEnd = DynamicAnimation.OnAnimationEndListener { anim, _, _, _ ->
            activeSprings.remove(anim)
            remaining -= 1
            if (remaining == 0) {
                setHardwareLayer(top, false)
                setHardwareLayer(under, false)
                top.translationX = 0f
                top.elevation = 0f
                under.translationX = 0f
                under.visibility = View.INVISIBLE
            }
        }
        topSpring.addEndListener(onEnd)
        underSpring.addEndListener(onEnd)
        activeSprings.add(topSpring)
        activeSprings.add(underSpring)
        topSpring.start()
        underSpring.start()
    }

    private fun cancelPendingCommitReset() {
        pendingCommitResetRunnable?.let { removeCallbacks(it) }
        pendingCommitResetRunnable = null
    }

    fun clearAll() {
        cancelPendingCommitReset()
        cancelActiveTransitions()
        draggingBack = false
        trackingEdge = false
        dragTopView = null
        dragUnderView = null
        velocityTracker?.recycle()
        velocityTracker = null
        removeAllViews()
    }
}
