// Path: android/app/src/main/java/app/stash/android/Ui.kt
package app.stash.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.WindowCompat

fun Context.dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

/**
 * Native screens are built in code (no XML layouts to keep in sync). The colours, corner radii and spacing here
 * mirror the website (index.html): soft grey page, white rounded cards with a hairline border, indigo accent.
 * Light/dark follows the phone's setting.
 */
object Ui {
    class Palette(
        val bg: Int, val panel: Int, val ink: Int, val muted: Int, val line: Int,
        val accent: Int, val accentInk: Int, val accentSoft: Int, val danger: Int,
        val ok: Int, val warn: Int, val dark: Boolean,
    )

    // same values as the :root / [data-theme=dark] variables in index.html
    private val LIGHT = Palette(
        0xFFF5F6F9.toInt(), 0xFFFFFFFF.toInt(), 0xFF14171F.toInt(), 0xFF6A7384.toInt(), 0xFFE4E7EE.toInt(),
        0xFF5B5BF0.toInt(), 0xFFFFFFFF.toInt(), 0xFFECECFE.toInt(), 0xFFE5484D.toInt(),
        0xFF10B981.toInt(), 0xFFD97706.toInt(), false,
    )
    private val DARK = Palette(
        0xFF0D0F14.toInt(), 0xFF161920.toInt(), 0xFFE8EBF2.toInt(), 0xFF8A92A5.toInt(), 0xFF262A35.toInt(),
        0xFF8080FF.toInt(), 0xFF0D0F14.toInt(), 0xFF23254D.toInt(), 0xFFFF6B70.toInt(),
        0xFF34D399.toInt(), 0xFFFBBF24.toInt(), true,
    )

    fun pal(c: Context): Palette =
        if ((c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) DARK else LIGHT

    /** Page background; also used by the "can't reach the server" overlay. */
    fun themeBackground(c: Context): Int = pal(c).bg

    // ---- shapes ------------------------------------------------------------------------------------------

    fun shape(c: Context, fill: Int, stroke: Int?, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = c.dp(radiusDp).toFloat()
        if (stroke != null) setStroke(c.dp(1), stroke)
    }

    /** A rounded drawable with a ripple that is clipped to the same corners. */
    fun pressable(c: Context, base: Drawable, radiusDp: Int, ripple: Int): Drawable {
        val mask = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = c.dp(radiusDp).toFloat() }
        return RippleDrawable(ColorStateList.valueOf(ripple), base, mask)
    }

    private fun lp(c: Context, topDp: Int = 0, bottomDp: Int = 0) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = c.dp(topDp); bottomMargin = c.dp(bottomDp) }

    // ---- icons (drawn directly on Canvas; no XML vector assets needed) -----------------------------------

    enum class NavIcon {
        FOLDER, VAULT, STATS, FILE, IMAGE, VIDEO, AUDIO, DOC, ARCHIVE,
        BACK, PLUS, REFRESH, UPLOAD, CHECK, CLOUD, PHONE, SLIDERS, CHAT, MORE
    }

    private class VectorDrawable(
        private val sizePx: Int,
        private val icon: NavIcon,
        private var tint: Int,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tint
        }

        fun setColor(color: Int) {
            if (tint == color) return
            tint = color
            paint.color = color
            invalidateSelf()
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val s = minOf(b.width(), b.height()).coerceAtLeast(1) / 24f
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(s, s)
            paint.strokeWidth = 2f
            val p = Path()
            when (icon) {
                NavIcon.FOLDER -> {
                    p.moveTo(3f, 6f); p.lineTo(3f, 19f); p.lineTo(21f, 19f); p.lineTo(21f, 8f)
                    p.lineTo(11f, 8f); p.lineTo(9f, 5f); p.lineTo(3f, 5f); p.close()
                }
                NavIcon.VAULT -> {
                    p.moveTo(12f, 2f); p.lineTo(20.5f, 6.8f); p.lineTo(20.5f, 17.2f)
                    p.lineTo(12f, 22f); p.lineTo(3.5f, 17.2f); p.lineTo(3.5f, 6.8f); p.close()
                    p.moveTo(3.5f, 7f); p.lineTo(12f, 12f); p.lineTo(20.5f, 7f)
                    p.moveTo(12f, 22f); p.lineTo(12f, 12f)
                }
                NavIcon.STATS -> {
                    p.moveTo(4f, 20f); p.lineTo(4f, 13f)
                    p.moveTo(10f, 20f); p.lineTo(10f, 5f)
                    p.moveTo(16f, 20f); p.lineTo(16f, 10f)
                    p.moveTo(20f, 20f); p.lineTo(20f, 15f)
                }
                NavIcon.FILE, NavIcon.DOC -> {
                    p.moveTo(6f, 3f); p.lineTo(14f, 3f); p.lineTo(19f, 8f); p.lineTo(19f, 21f)
                    p.lineTo(6f, 21f); p.close()
                    p.moveTo(14f, 3f); p.lineTo(14f, 8f); p.lineTo(19f, 8f)
                    if (icon == NavIcon.DOC) {
                        p.moveTo(9f, 13f); p.lineTo(16f, 13f)
                        p.moveTo(9f, 17f); p.lineTo(16f, 17f)
                    }
                }
                NavIcon.IMAGE -> {
                    p.addRoundRect(3f, 3f, 21f, 21f, 2f, 2f, Path.Direction.CW)
                    p.addCircle(8.5f, 8.5f, 1.5f, Path.Direction.CW)
                    p.moveTo(21f, 15f); p.lineTo(16f, 10f); p.lineTo(5f, 21f)
                }
                NavIcon.VIDEO -> {
                    p.addRoundRect(2f, 5f, 15f, 19f, 2f, 2f, Path.Direction.CW)
                    p.moveTo(22f, 7f); p.lineTo(15f, 12f); p.lineTo(22f, 17f); p.close()
                }
                NavIcon.AUDIO -> {
                    p.moveTo(9f, 18f); p.lineTo(9f, 5f); p.lineTo(20f, 3f); p.lineTo(20f, 16f)
                    p.addCircle(6.5f, 18f, 2.5f, Path.Direction.CW)
                    p.addCircle(17.5f, 16f, 2.5f, Path.Direction.CW)
                }
                NavIcon.ARCHIVE -> {
                    p.addRect(3f, 8f, 21f, 21f, Path.Direction.CW)
                    p.addRect(2f, 3f, 22f, 8f, Path.Direction.CW)
                    p.moveTo(10f, 12f); p.lineTo(14f, 12f)
                }
                NavIcon.BACK -> {
                    p.moveTo(15f, 18f); p.lineTo(9f, 12f); p.lineTo(15f, 6f)
                }
                NavIcon.PLUS -> {
                    p.moveTo(12f, 5f); p.lineTo(12f, 19f)
                    p.moveTo(5f, 12f); p.lineTo(19f, 12f)
                }
                NavIcon.REFRESH -> {
                    p.moveTo(21f, 4f); p.lineTo(21f, 10f); p.lineTo(15f, 10f)
                    p.moveTo(3f, 20f); p.lineTo(3f, 14f); p.lineTo(9f, 14f)
                    p.moveTo(4f, 9f); p.cubicTo(6f, 4f, 15f, 3f, 20f, 9f)
                    p.moveTo(20f, 15f); p.cubicTo(18f, 20f, 9f, 21f, 4f, 15f)
                }
                NavIcon.UPLOAD -> {
                    p.moveTo(21f, 15f); p.lineTo(21f, 19f); p.lineTo(3f, 19f); p.lineTo(3f, 15f)
                    p.moveTo(17f, 8f); p.lineTo(12f, 3f); p.lineTo(7f, 8f)
                    p.moveTo(12f, 3f); p.lineTo(12f, 15f)
                }
                NavIcon.CHECK -> {
                    p.moveTo(20f, 6f); p.lineTo(9f, 17f); p.lineTo(4f, 12f)
                }
                NavIcon.CLOUD -> {
                    p.moveTo(18f, 18f); p.lineTo(7f, 18f)
                    p.cubicTo(4f, 18f, 3f, 14.5f, 5f, 12f)
                    p.cubicTo(4.5f, 8f, 8.5f, 5.5f, 12.5f, 6.5f)
                    p.cubicTo(15.5f, 5.5f, 19f, 8.5f, 18.5f, 11.5f)
                    p.cubicTo(21f, 12f, 21f, 18f, 18f, 18f)
                }
                NavIcon.PHONE -> {
                    p.addRoundRect(6f, 2f, 18f, 22f, 2f, 2f, Path.Direction.CW)
                    p.moveTo(11f, 18f); p.lineTo(13f, 18f)
                }
                NavIcon.SLIDERS -> {
                    p.moveTo(4f, 21f); p.lineTo(4f, 14f); p.moveTo(4f, 10f); p.lineTo(4f, 3f)
                    p.moveTo(12f, 21f); p.lineTo(12f, 12f); p.moveTo(12f, 8f); p.lineTo(12f, 3f)
                    p.moveTo(20f, 21f); p.lineTo(20f, 16f); p.moveTo(20f, 12f); p.lineTo(20f, 3f)
                    p.moveTo(2f, 14f); p.lineTo(6f, 14f)
                    p.moveTo(10f, 8f); p.lineTo(14f, 8f)
                    p.moveTo(18f, 16f); p.lineTo(22f, 16f)
                }
                NavIcon.MORE -> { // three dots, one above the other
                    p.addCircle(12f, 5f, 1.2f, Path.Direction.CW)
                    p.addCircle(12f, 12f, 1.2f, Path.Direction.CW)
                    p.addCircle(12f, 19f, 1.2f, Path.Direction.CW)
                }
                NavIcon.CHAT -> {
                    p.moveTo(21f, 15f); p.lineTo(21f, 5f); p.lineTo(3f, 5f); p.lineTo(3f, 21f)
                    p.lineTo(7f, 17f); p.lineTo(21f, 17f)
                }
            }
            canvas.drawPath(p, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    fun iconDrawable(c: Context, icon: NavIcon, sizeDp: Int, color: Int): Drawable =
        VectorDrawable(c.dp(sizeDp), icon, color)

    fun tintIcon(d: Drawable?, color: Int) {
        if (d is VectorDrawable) d.setColor(color)
    }

    fun iconView(c: Context, icon: NavIcon, sizeDp: Int = 20, color: Int = pal(c).ink) = ImageView(c).apply {
        setImageDrawable(iconDrawable(c, icon, sizeDp, color))
        layoutParams = LinearLayout.LayoutParams(c.dp(sizeDp), c.dp(sizeDp))
    }

    // ---- text & bars -------------------------------------------------------------------------------------

    fun title(c: Context, text: String) = TextView(c).apply {
        this.text = text
        textSize = 22f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(pal(c).ink)
    }

    fun body(c: Context, text: String = "") = TextView(c).apply {
        this.text = text
        textSize = 15f
        setTextColor(pal(c).ink)
        setPadding(0, c.dp(4), 0, c.dp(4))
    }

    /** Smaller grey text: hints, status lines, footnotes. */
    fun muted(c: Context, text: String = "") = TextView(c).apply {
        this.text = text
        textSize = 13.5f
        setTextColor(pal(c).muted)
        setPadding(0, c.dp(4), 0, c.dp(4))
    }

    fun gap(c: Context, dpHeight: Int) = View(c).apply {
        layoutParams = LinearLayout.LayoutParams(1, c.dp(dpHeight))
    }

    /** Fades [v] in while it rises a few dp into place. [delayMs] keeps it invisible first (so a fast load never flashes a spinner). */
    fun fadeIn(v: View, delayMs: Long = 0L, riseDp: Int = 6) {
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = v.context.dp(riseDp).toFloat()
        v.animate().alpha(1f).translationY(0f).setStartDelay(delayMs).setDuration(200)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    /** A small dropdown under [anchor]: one row per item, in the app's colours. Tapping a row closes it and runs the action. */
    fun popupMenu(anchor: View, items: List<Pair<String, () -> Unit>>) {
        val c = anchor.context
        val p = pal(c)
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(c.dp(6), c.dp(6), c.dp(6), c.dp(6))
        }
        val w = PopupWindow(col, WRAP_CONTENT, WRAP_CONTENT, true)
        w.setBackgroundDrawable(shape(c, p.panel, p.line, 12))
        w.elevation = c.dp(8).toFloat()
        for ((label, run) in items) {
            col.addView(TextView(c).apply {
                text = label
                textSize = 15f
                setTextColor(p.ink)
                minWidth = c.dp(180)
                setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
                background = pressable(c, shape(c, Color.TRANSPARENT, null, 8), 8, (p.ink and 0x00FFFFFF) or 0x22000000)
                setOnClickListener {
                    w.dismiss()
                    run()
                }
            })
        }
        w.showAsDropDown(anchor, 0, c.dp(4), Gravity.END)
    }

    /** A thin endless progress bar for "loading" cards. */
    fun busyBar(c: Context, color: Int = pal(c).accent) = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(color)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, c.dp(4)).apply { topMargin = c.dp(10); bottomMargin = c.dp(4) }
    }

    /** Pill badge showing Online vs Local mode; tapping opens the mode switcher. */
    fun modePill(c: Context, local: Boolean, onClick: () -> Unit): LinearLayout {
        val p = pal(c)
        val dot = View(c).apply {
            background = shape(c, if (local) p.warn else p.ok, null, 99)
            layoutParams = LinearLayout.LayoutParams(c.dp(8), c.dp(8)).apply { marginEnd = c.dp(6) }
        }
        val label = TextView(c).apply {
            text = if (local) "Local" else "Online"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.ink)
        }
        return LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(10), c.dp(6), c.dp(10), c.dp(6))
            background = pressable(c, shape(c, p.panel, p.line, 99), 99, (p.ink and 0x00FFFFFF) or 0x22000000)
            addView(dot)
            addView(label)
            setOnClickListener { onClick() }
        }
    }

    /** Compact horizontal progress bar used in Stats storage cards. */
    fun progressBar(c: Context, fraction: Float, fillColor: Int = pal(c).accent): FrameLayout {
        val p = pal(c)
        val frac = fraction.coerceIn(0f, 1f)
        return object : FrameLayout(c) {
            private val track = View(c).apply { background = shape(c, p.line, null, 99) }
            private val fill = View(c).apply { background = shape(c, fillColor, null, 99) }
            init {
                addView(track, LayoutParams(MATCH_PARENT, c.dp(6)))
                addView(fill, LayoutParams(0, c.dp(6)))
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                val w = ((r - l) * frac).toInt().coerceAtLeast(if (frac > 0f) c.dp(4) else 0)
                fill.layout(0, 0, w, b - t)
            }
        }.apply {
            layoutParams = lp(c, topDp = 6, bottomDp = 4).apply { height = c.dp(6) }
        }
    }

    // ---- containers --------------------------------------------------------------------------------------

    /** White rounded box with a hairline border, like the website's cards. */
    fun card(c: Context, vararg views: View) = LinearLayout(c).apply {
        val p = pal(c)
        orientation = LinearLayout.VERTICAL
        background = shape(c, p.panel, p.line, 14)
        setPadding(c.dp(16), c.dp(12), c.dp(16), c.dp(12))
        layoutParams = lp(c, bottomDp = 12)
        views.forEach { addView(it) }
    }

    /** Logo tile + title, the same brand block as the website header. */
    fun header(c: Context, heading: String, subtitle: String? = null) = LinearLayout(c).apply {
        val p = pal(c)
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = lp(c, bottomDp = 16)
        addView(ImageView(c).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            background = shape(c, p.accent, null, 12)
            layoutParams = LinearLayout.LayoutParams(c.dp(44), c.dp(44)).apply { marginEnd = c.dp(12) }
        })
        addView(LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            addView(title(c, heading))
            if (subtitle != null) addView(muted(c, subtitle).apply { setPadding(0, 0, 0, 0) })
        })
    }

    /** Applies the app's background color to status and navigation bars. */
    fun applySystemBars(a: Activity, navBarColor: Int = pal(a).bg) {
        val p = pal(a)
        a.window.statusBarColor = p.bg
        a.window.navigationBarColor = navBarColor
        WindowCompat.getInsetsController(a.window, a.window.decorView).apply {
            isAppearanceLightStatusBars = !p.dark
            isAppearanceLightNavigationBars = !p.dark
        }
    }

    /** Scrolling page with the soft grey background; also colours the status and navigation bars to match. */
    fun page(a: Activity, vararg views: View): ScrollView {
        val p = pal(a)
        applySystemBars(a)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(20), a.dp(28), a.dp(20), a.dp(28))
            views.forEach { addView(it) }
        }
        return ScrollView(a).apply {
            setBackgroundColor(p.bg)
            isFillViewport = true
            addView(root)
        }
    }

    // ---- controls ----------------------------------------------------------------------------------------

    enum class Kind { PRIMARY, SECONDARY, DANGER, GHOST }

    /** A Button that greys out when disabled (custom backgrounds don't do that by themselves). */
    private class SoftButton(c: Context) : Button(c) {
        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            alpha = if (enabled) 1f else 0.5f
        }
    }

    fun button(c: Context, text: String, kind: Kind = Kind.SECONDARY, onClick: () -> Unit): Button = SoftButton(c).apply {
        val p = pal(c)
        this.text = text
        isAllCaps = false
        textSize = 15f
        stateListAnimator = null
        elevation = 0f
        minHeight = 0
        minimumHeight = 0
        setPadding(c.dp(16), c.dp(11), c.dp(16), c.dp(11))
        val (fill, stroke, ink) = when (kind) {
            Kind.PRIMARY -> Triple(p.accent, null, p.accentInk)
            Kind.SECONDARY -> Triple(p.panel, p.line, p.ink)
            Kind.DANGER -> Triple(p.danger, null, Color.WHITE)
            Kind.GHOST -> Triple(Color.TRANSPARENT, null, p.ink)
        }
        if (kind == Kind.PRIMARY || kind == Kind.DANGER) setTypeface(typeface, Typeface.BOLD)
        setTextColor(ink)
        background = pressable(c, shape(c, fill, stroke, 10), 10, (p.ink and 0x00FFFFFF) or 0x22000000)
        layoutParams = lp(c, topDp = 8)
        setOnClickListener { onClick() }
    }

    /** Rounded text box that gets the accent border when focused (website `.field`). */
    fun field(c: Context, hint: String) = EditText(c).apply {
        val p = pal(c)
        this.hint = hint
        textSize = 15f
        setTextColor(p.ink)
        setHintTextColor(p.muted)
        setPadding(c.dp(12), c.dp(11), c.dp(12), c.dp(11))
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(c, p.bg, p.accent, 10))
            addState(intArrayOf(), shape(c, p.bg, p.line, 10))
        }
        layoutParams = lp(c, topDp = 8, bottomDp = 4)
    }

    private fun checkedTint(on: Int, off: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(on, off),
    )

    fun toggle(c: Context, text: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(c).apply {
        val p = pal(c)
        this.text = text
        textSize = 15f
        setTextColor(p.ink)
        isChecked = checked
        setPadding(0, c.dp(10), 0, c.dp(10))
        thumbTintList = checkedTint(p.accent, if (p.dark) 0xFFB5BBCB.toInt() else Color.WHITE)
        trackTintList = checkedTint((p.accent and 0x00FFFFFF) or 0x66000000, p.line)
        layoutParams = lp(c)
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    fun check(c: Context, text: String, checked: Boolean, onChange: (Boolean) -> Unit) = CheckBox(c).apply {
        val p = pal(c)
        this.text = text
        textSize = 15f
        setTextColor(p.ink)
        buttonTintList = checkedTint(p.accent, p.muted)
        isChecked = checked
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    /** Call right after `.show()`: rounded panel background and accent-coloured buttons for an AlertDialog. */
    fun styleDialog(d: AlertDialog) {
        val p = pal(d.context)
        d.window?.setBackgroundDrawable(shape(d.context, p.panel, p.line, 18))
        for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            d.getButton(which)?.apply { isAllCaps = false; setTextColor(p.accent) }
        }
    }
}
