// Path: android/app/src/main/java/app/stash/android/Banner.kt
package app.stash.android

import android.content.Context
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar

/** In-app status messages. The screen that is visible registers a listener; delivery is on the main thread. */
object Events {
    enum class Kind { INFO, PROGRESS, SUCCESS, ERROR }

    class Msg(val tag: String, val kind: Kind, val text: String, val pct: Int = -1, val ttlMs: Long = 4_000)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var listener: ((Msg) -> Unit)? = null
    private var last: Msg? = null // main thread only

    fun hasListener(): Boolean = listener != null

    /** A screen that starts listening in the middle of a job is told its latest progress at once. */
    fun listen(l: (Msg) -> Unit) {
        listener = l
        main.post { last?.let { if (it.kind == Kind.PROGRESS && listener === l) l(it) } }
    }

    /** Only removes [l], so a screen that stops late does not remove the next screen's listener. */
    fun unlisten(l: (Msg) -> Unit) { if (listener === l) listener = null }

    fun post(m: Msg) {
        main.post {
            last = m
            listener?.invoke(m)
        }
    }
}

/** The in-app message strip above the bottom bar: one message at a time, with a bar for progress. Tap to hide it. */
class Banner(ctx: Context) : LinearLayout(ctx) {
    private val p = Ui.pal(ctx)
    private val label = Ui.body(ctx)
    private val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
    private val expire = Runnable { hide() }

    init {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(8))
        background = Ui.shape(ctx, p.panel, p.line, 12)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(6))
        }
        label.maxLines = 3
        bar.progressTintList = ColorStateList.valueOf(p.accent)
        bar.indeterminateTintList = ColorStateList.valueOf(p.accent)
        addView(label)
        addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(4)).apply { topMargin = ctx.dp(8) })
        setOnClickListener { hide() }
    }

    fun show(m: Events.Msg) {
        removeCallbacks(expire)
        label.text = m.text
        label.setTextColor(
            when (m.kind) {
                Events.Kind.ERROR -> p.danger
                Events.Kind.SUCCESS -> p.ok
                else -> p.ink
            }
        )
        bar.visibility = if (m.kind == Events.Kind.PROGRESS) View.VISIBLE else View.GONE
        bar.isIndeterminate = m.pct < 0
        if (m.pct >= 0) bar.progress = m.pct
        visibility = View.VISIBLE
        postDelayed(expire, if (m.kind == Events.Kind.ERROR) 8_000L else m.ttlMs)
    }

    fun hide() {
        removeCallbacks(expire)
        visibility = View.GONE
    }
}
