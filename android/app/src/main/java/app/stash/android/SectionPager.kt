// Path: android/app/src/main/java/app/stash/android/SectionPager.kt
package app.stash.android

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.graphics.Rect
import android.webkit.WebView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Horizontal 3-section container (0: Folders, 1: Stash Vault, 2: Stats).
 * Animates via translationX on the render thread so switching or swiping stays smooth with zero dependencies.
 */
class SectionPager(ctx: Context, initialPage: Int = 1) : FrameLayout(ctx) {
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val pages = ArrayList<View>(3)
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var settleId = 0
    private var dragDx = 0f
    private var tracking = false
    private var dragging = false
    private var animating = false
    private var vt: VelocityTracker? = null

    var current: Int = initialPage.coerceIn(0, 2)
        private set

    /** External lock (e.g. while a chat layer or WebView modal viewer is open). */
    var isSwipeLocked: () -> Boolean = { false }
    var onPageChanged: (Int) -> Unit = {}

    init {
        clipChildren = true
        clipToPadding = true
    }

    fun setPages(left: View, middle: View, right: View) {
        removeAllViews()
        pages.clear()
        pages.add(left)
        pages.add(middle)
        pages.add(right)
        for (p in pages) addView(p, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        positionIdle()
    }

    /** Switches to [index] (0..2). Ignored if out of range; cancels any ongoing drag cleanly. */
    fun select(index: Int, animate: Boolean = true) {
        val target = index.coerceIn(0, 2)
        if (pages.size < 3) {
            current = target
            return
        }
        if (dragging) {
            endTouch()
        }
        if (target == current && !animating && dragDx == 0f) {
            positionIdle()
            return
        }
        val prev = current
        current = target
        val w = width.toFloat()
        if (!animate || w <= 0f) {
            for (p in pages) p.animate().cancel()
            animating = false
            dragDx = 0f
            positionIdle()
            if (prev != current) onPageChanged(current)
            return
        }
        settleTo(current, prev != current)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!dragging && !animating) positionIdle()
    }

    private fun positionIdle() {
        val w = width.toFloat()
        for ((i, p) in pages.withIndex()) {
            p.translationX = if (w > 0f) (i - current) * w else 0f
            p.visibility = if (i == current) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun showAllForMove() {
        for (p in pages) {
            p.animate().cancel()
            p.visibility = View.VISIBLE
        }
    }

    private fun applyOffset(dx: Float) {
        val w = width.toFloat().coerceAtLeast(1f)
        dragDx = dx
        for ((i, p) in pages.withIndex()) {
            p.translationX = (i - current) * w + dx
        }
    }

    private fun endTouch() {
        tracking = false
        dragging = false
        vt?.recycle()
        vt = null
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (pages.size < 3) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                endTouch()
                if (!animating && !isSwipeLocked()) {
                    tracking = true
                    downX = e.x
                    downY = e.y
                    downRawX = e.rawX
                    downRawY = e.rawY
                    vt = VelocityTracker.obtain().also { it.addMovement(e) }
                }
            }
            MotionEvent.ACTION_MOVE -> if (tracking && !dragging) {
                if (considerDrag(e)) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endTouch()
        }
        return false
    }

    /**
     * Looks at a move while a touch is being tracked: a mostly-vertical move ends the tracking, a mostly-sideways one
     * starts the section drag. Returns true if the drag started. Used both while a child owns the touch
     * ([onInterceptTouchEvent]) and when no child does ([onTouchEvent]).
     */
    private fun considerDrag(e: MotionEvent): Boolean {
        vt?.addMovement(e)
        val dx = e.x - downX
        val dy = e.y - downY
        if (abs(dy) > slop && abs(dy) > abs(dx)) {
            tracking = false
        } else if (abs(dx) > slop && abs(dx) > abs(dy) * 1.15f) {
            // The page may have asked for the lock after this touch began (its touchstart arrives a moment
            // after ACTION_DOWN), so ask again now: a viewer or the scrolling chips own the sideways drag.
            if (isSwipeLocked()) {
                tracking = false
                return false
            }
            // A native list under the finger that can still scroll sideways (e.g. the Folders type chips) keeps the drag.
            if (scrollsSideways(pages[current], downRawX, downRawY, if (dx < 0f) 1 else -1)) {
                tracking = false
                return false
            }
            // At outer edges, let system Back gesture (left edge on page 0) pass through untouched.
            if ((current == 0 && dx > 0f) || (current == 2 && dx < 0f)) {
                tracking = false
                return false
            }
            dragging = true
            downX = e.x // avoid a jump after crossing slop
            showAllForMove()
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        return false
    }

    /** True if the view under the raw point [x],[y] (or a parent of it) can still scroll sideways in [dir]. WebViews decide for themselves, through the lock. */
    private fun scrollsSideways(v: View, x: Float, y: Float, dir: Int): Boolean {
        if (v is WebView || v.visibility != View.VISIBLE) return false
        val r = Rect()
        if (!v.getGlobalVisibleRect(r) || !r.contains(x.toInt(), y.toInt())) return false
        if (v.canScrollHorizontally(dir)) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) if (scrollsSideways(v.getChildAt(i), x, y, dir)) return true
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (pages.size < 3) return false
        if (!dragging) {
            // Nobody under the finger took this touch (an empty part of the Local-mode or error screen, a blank page), and
            // Android then stops asking onInterceptTouchEvent, so the swipe has to be recognised here. Without this a
            // section swipe only worked when the finger happened to start on a button or a scrolling list.
            if (!tracking) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> considerDrag(e)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endTouch()
            }
            return tracking || dragging
        }
        vt?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                var dx = e.x - downX
                if ((current == 0 && dx > 0f) || (current == 2 && dx < 0f)) {
                    dx *= 0.22f // gentle boundary resistance
                }
                applyOffset(dx)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dx = dragDx
                vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f
                val w = width.toFloat().coerceAtLeast(1f)
                var next = current
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val threshold = w * 0.28f
                    val flick = context.dp(360).toFloat()
                    if (dx > threshold || (dx > context.dp(24) && vx > flick)) next = (current - 1).coerceAtLeast(0)
                    else if (dx < -threshold || (dx < -context.dp(24) && vx < -flick)) next = (current + 1).coerceAtMost(2)
                }
                val changed = next != current
                current = next
                endTouch()
                settleTo(current, changed)
            }
        }
        return true
    }

    private fun settleTo(target: Int, notify: Boolean) {
        val w = width.toFloat().coerceAtLeast(1f)
        showAllForMove()
        animating = true
        val ease = DecelerateInterpolator(1.5f)
        val remaining = abs(pages[target].translationX / w).coerceIn(0.35f, 1f) // how far the target page still has to travel
        val ms = (240f * remaining).toLong().coerceIn(120L, 260L)
        var finished = 0
        val id = ++settleId
        var done = false
        // One way to finish. A cancelled animation never runs its end action, which used to leave "animating" stuck on
        // (no more swiping until a tab was tapped), so a timer finishes the settle too, unless a newer one took over.
        val finishAll = {
            if (!done && id == settleId) {
                done = true
                animating = false
                dragDx = 0f
                positionIdle()
                if (notify) onPageChanged(current)
            }
        }
        postDelayed({ finishAll() }, ms + 150L)
        for ((i, p) in pages.withIndex()) {
            val endX = (i - target) * w
            p.animate()
                .translationX(endX)
                .setDuration(ms)
                .setInterpolator(ease)
                .withLayer()
                .withEndAction {
                    finished++
                    if (finished == pages.size) finishAll()
                }
                .start()
        }
    }
}

/**
 * Native 3-tab bottom navigation bar:
 * 0 = Folders (left), 1 = Stash (middle), 2 = Stats (right).
 */
class BottomNavBar(ctx: Context, private val onSelect: (Int) -> Unit) : LinearLayout(ctx) {
    private data class TabViews(val root: LinearLayout, val pill: FrameLayout, val icon: ImageView, val label: TextView)

    private val tabs = ArrayList<TabViews>(3)
    private var selectedIndex = 1

    init {
        val p = Ui.pal(ctx)
        orientation = VERTICAL
        setBackgroundColor(p.panel)
        addView(View(ctx).apply {
            setBackgroundColor(p.line)
            layoutParams = LayoutParams(MATCH_PARENT, ctx.dp(1).coerceAtLeast(1))
        })

        val row = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(MATCH_PARENT, ctx.dp(58))
        }
        val specs = listOf(
            Ui.NavIcon.FOLDER to "Folders",
            Ui.NavIcon.VAULT to "Stash",
            Ui.NavIcon.STATS to "Stats",
        )
        for ((idx, spec) in specs.withIndex()) {
            val icon = Ui.iconView(ctx, spec.first, 20, p.muted)
            val pill = FrameLayout(ctx).apply {
                setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(14), ctx.dp(4))
                addView(icon, FrameLayout.LayoutParams(ctx.dp(20), ctx.dp(20), Gravity.CENTER))
            }
            val label = TextView(ctx).apply {
                text = spec.second
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(0, ctx.dp(2), 0, 0)
            }
            val tab = LinearLayout(ctx).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LayoutParams(0, MATCH_PARENT, 1f)
                background = Ui.pressable(ctx, Ui.shape(ctx, Color.TRANSPARENT, null, 12), 12, (p.ink and 0x00FFFFFF) or 0x18000000)
                addView(pill, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                addView(label, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                setOnClickListener { onSelect(idx) }
            }
            tabs.add(TabViews(tab, pill, icon, label))
            row.addView(tab)
        }
        addView(row)
        setSelected(1)
    }

    fun setSelected(index: Int) {
        selectedIndex = index.coerceIn(0, 2)
        val p = Ui.pal(context)
        for ((i, t) in tabs.withIndex()) {
            val on = i == selectedIndex
            t.pill.background = if (on) Ui.shape(context, p.accentSoft, null, 99) else null
            Ui.tintIcon(t.icon.drawable, if (on) p.accent else p.muted)
            t.label.setTextColor(if (on) p.accent else p.muted)
            t.label.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }
}
