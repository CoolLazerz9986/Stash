// Path: android/app/src/main/java/app/stash/android/PullRefresh.kt
package app.stash.android

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ScrollView
import kotlin.math.abs

/**
 * Pull down at the top of a [ScrollView] to refresh. The content follows the finger at half speed, a round refresh icon
 * drops in above it, and letting go past the mark calls [onRefresh] and keeps a spinner up for a moment.
 * Own code instead of androidx SwipeRefreshLayout, so there is no new dependency.
 */
class PullRefresh(ctx: Context, private val content: ScrollView, private val onRefresh: () -> Unit) : FrameLayout(ctx) {
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val threshold = ctx.dp(48).toFloat() // how far the content must be pulled (after the half-speed) to count
    private val maxPull = ctx.dp(72).toFloat()
    private val badgeSize = ctx.dp(36)

    private val icon = Ui.iconView(ctx, Ui.NavIcon.REFRESH, 18)
    private val badge = FrameLayout(ctx).apply {
        val p = Ui.pal(ctx)
        background = Ui.shape(ctx, p.panel, p.line, 18)
        elevation = ctx.dp(3).toFloat()
        alpha = 0f
        addView(icon, LayoutParams(ctx.dp(18), ctx.dp(18), Gravity.CENTER))
    }

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var pulling = false
    private var refreshing = false
    private var offset = 0f
    private var spin: ValueAnimator? = null
    private var move: ValueAnimator? = null
    private val finishRun = Runnable { finishRefresh() }

    init {
        addView(content, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(badge, LayoutParams(badgeSize, badgeSize, Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        setOffset(0f)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = e.getPointerId(0)
                downX = e.x
                downY = e.y
                pulling = false
            }
            MotionEvent.ACTION_MOVE -> if (!pulling && !refreshing && e.pointerCount == 1) {
                val idx = e.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val dy = e.getY(idx) - downY
                val dx = e.getX(idx) - downX
                // a mostly-vertical drag downwards, while the list is already at its top
                if (dy > slop && dy > abs(dx) * 1.5f && !content.canScrollVertically(-1)) {
                    pulling = true
                    downY = e.getY(idx) // the pull starts from here, so the content does not jump by the slop
                    move?.cancel()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pulling = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
        return pulling
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!pulling) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val idx = e.findPointerIndex(activePointerId)
                if (idx >= 0) setOffset(((e.getY(idx) - downY) * 0.5f).coerceIn(0f, maxPull))
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val liftedIdx = e.actionIndex
                if (e.getPointerId(liftedIdx) == activePointerId) {
                    val newIdx = if (liftedIdx == 0) 1 else 0
                    if (newIdx < e.pointerCount) {
                        activePointerId = e.getPointerId(newIdx)
                        downY += e.getY(newIdx) - e.getY(liftedIdx)
                    } else {
                        release(false)
                    }
                }
            }
            MotionEvent.ACTION_UP -> release(true)
            MotionEvent.ACTION_CANCEL -> release(false)
        }
        return true
    }

    private fun release(allowRefresh: Boolean) {
        pulling = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        if (allowRefresh && offset >= threshold) startRefresh() else retract()
    }

    private fun setOffset(o: Float) {
        offset = o
        content.translationY = o
        badge.translationY = o - badgeSize - context.dp(4)
        badge.alpha = (o / threshold).coerceIn(0f, 1f)
        if (!refreshing) icon.rotation = o * 3f
    }

    private fun animateOffset(to: Float, ms: Long, then: () -> Unit = {}) {
        move?.cancel()
        val a = ValueAnimator.ofFloat(offset, to)
        a.duration = ms
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener { setOffset(it.animatedValue as Float) }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) { if (!cancelled) then() }
        })
        move = a
        a.start()
    }

    private fun startRefresh() {
        refreshing = true
        removeCallbacks(finishRun)
        animateOffset(threshold, 120)
        spin = ValueAnimator.ofFloat(icon.rotation, icon.rotation + 360f).apply {
            duration = 800
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { icon.rotation = it.animatedValue as Float }
            start()
        }
        onRefresh()
        // the refresh itself shows its own loading state (cards, folder list); this only keeps the spinner up long enough to be seen
        postDelayed(finishRun, 700)
    }

    private fun finishRefresh() {
        spin?.cancel()
        spin = null
        refreshing = false
        retract()
    }

    private fun retract() {
        animateOffset(0f, 200) { icon.rotation = 0f }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(finishRun)
        spin?.cancel()
        move?.cancel()
        super.onDetachedFromWindow()
    }
}
