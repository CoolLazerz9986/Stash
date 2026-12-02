// Path: android/app/src/main/java/app/stash/android/StatsView.kt
package app.stash.android

import android.app.Activity
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Typeface
import android.os.Environment
import android.os.StatFs
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Section 2 (right of Stash): Vault, phone backup, and device storage statistics.
 * Shows local phone stats in both Local and Online mode, plus live server stats when Online.
 */
class StatsView(
    private val act: Activity,
    private val prefs: Prefs,
    private val db: BackupDb,
    private val onModeClick: () -> Unit,
    private val onOpenBackup: () -> Unit,
    private val onOpenChats: () -> Unit,
    private val onGoToVault: () -> Unit,
) : LinearLayout(act) {

    private val exec = Executors.newSingleThreadExecutor()
    private var token = 0
    private var loadingServer = false
    private var serverError = ""
    private var serverStats: StashApi.ServerStats? = null
    private var chatSnapshot: StashApi.ChatSnapshotInfo? = null

    private val modeSlot = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val body = LinearLayout(act).apply {
        orientation = VERTICAL
        setPadding(act.dp(16), act.dp(6), act.dp(16), act.dp(24))
    }

    /** One holder per card. A card that changes size grows or shrinks inside its holder instead of popping (see [swap]). */
    private fun slot() = LinearLayout(act).apply {
        orientation = VERTICAL
        clipChildren = true
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }
    private val connSlot = slot()
    private val serverSlot = slot()
    private val phoneSlot = slot()
    private val storageSlot = slot()
    private val growing = HashMap<View, ValueAnimator>()

    /**
     * Puts [next] in [holder]. If it is taller or shorter than what was there (say "Loading…" becoming the full stats), the
     * holder's height slides to the new size while the new content fades in, and the cards below move with it.
     * Same size: replaced at once, so a plain refresh does not flicker. The first fill never animates.
     */
    private fun swap(holder: LinearLayout, next: View) {
        growing.remove(holder)?.cancel()
        val old = holder.height
        holder.removeAllViews()
        holder.addView(next)
        val lp = holder.layoutParams
        lp.height = WRAP_CONTENT
        if (old <= 0 || holder.width <= 0 || !holder.isLaidOut) {
            holder.layoutParams = lp
            return
        }
        val m = next.layoutParams as ViewGroup.MarginLayoutParams
        next.measure(
            View.MeasureSpec.makeMeasureSpec(holder.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val target = next.measuredHeight + m.topMargin + m.bottomMargin
        if (kotlin.math.abs(target - old) < act.dp(2)) {
            holder.layoutParams = lp
            return
        }
        Ui.fadeIn(next, riseDp = 0)
        lp.height = old
        holder.layoutParams = lp
        val a = ValueAnimator.ofInt(old, target)
        a.duration = 260
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            lp.height = it.animatedValue as Int
            holder.layoutParams = lp
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (growing[holder] === a) {
                    growing.remove(holder)
                    lp.height = WRAP_CONTENT
                    holder.layoutParams = lp
                }
            }
        })
        growing[holder] = a
        a.start()
    }

    init {
        val p = Ui.pal(act)
        orientation = VERTICAL
        setBackgroundColor(p.bg)

        // three-dot menu; more actions will be added to this list later
        val moreBtn = LinearLayout(act).apply {
            gravity = Gravity.CENTER
            setPadding(act.dp(8), act.dp(8), act.dp(8), act.dp(8))
            background = Ui.pressable(act, Ui.shape(act, p.panel, p.line, 10), 10, (p.ink and 0x00FFFFFF) or 0x22000000)
            addView(Ui.iconView(act, Ui.NavIcon.MORE, 18, p.ink))
            layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = act.dp(8) }
            contentDescription = "More"
            setOnClickListener {
                Ui.popupMenu(this, listOf("Refresh" to { refresh(fetchRemote = true) }))
            }
        }

        val headerRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(act.dp(16), act.dp(14), act.dp(16), act.dp(8))
            addView(LinearLayout(act).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
                addView(Ui.title(act, "Stats"))
                addView(Ui.muted(act, "Vault & phone overview").apply { setPadding(0, 0, 0, 0) })
            })
            addView(moreBtn)
            addView(modeSlot)
        }

        val scroll = ScrollView(act).apply {
            isFillViewport = true
            layoutParams = LayoutParams(MATCH_PARENT, 0, 1f)
            addView(body)
        }

        body.addView(connSlot)
        body.addView(serverSlot)
        body.addView(phoneSlot)
        body.addView(storageSlot)
        addView(headerRow)
        addView(PullRefresh(act, scroll) { refresh(fetchRemote = true) }.apply { layoutParams = LayoutParams(MATCH_PARENT, 0, 1f) })
        refresh(fetchRemote = !prefs.localMode && prefs.serverUrl.isNotEmpty())
    }

    fun refresh(fetchRemote: Boolean = false) {
        modeSlot.removeAllViews()
        modeSlot.addView(Ui.modePill(act, prefs.localMode, onModeClick))

        if (prefs.localMode || prefs.serverUrl.isEmpty()) {
            loadingServer = false
            serverError = ""
            serverStats = null
            chatSnapshot = null
            render()
            return
        }
        render()
        if (fetchRemote) fetchServerStats()
    }

    fun destroy() {
        growing.values.toList().forEach { it.cancel() }
        exec.shutdownNow()
    }

    private fun fetchServerStats() {
        val base = prefs.serverUrl
        if (base.isEmpty() || prefs.localMode) return
        val my = ++token
        loadingServer = true
        serverError = ""
        render()
        val cookie = CookieManager.getInstance().getCookie("$base/")
        exec.execute {
            var st: StashApi.ServerStats? = null
            var cs: StashApi.ChatSnapshotInfo? = null
            var err = ""
            try {
                val sess = StashApi.session(base)
                if (sess.authRequired && prefs.apiKey.isEmpty() && cookie.isNullOrEmpty()) {
                    err = "Log in on the Stash tab to view server stats."
                } else {
                    st = StashApi.fetchStats(base, prefs.apiKey, cookie)
                    cs = try { StashApi.fetchChatSnapshot(base, prefs.apiKey, cookie) } catch (_: Exception) { null }
                }
            } catch (e: StashApi.ApiException) {
                err = if (e.status == 401) "Log in on the Stash tab to view server stats." else (e.message ?: "Server error")
            } catch (e: Exception) {
                err = e.message ?: "Can't reach the server"
            }
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed || my != token) return@runOnUiThread
                loadingServer = false
                serverStats = st
                chatSnapshot = cs
                serverError = err
                render()
            }
        }
    }

    private fun heading(text: String) = Ui.body(act, text).apply { setTypeface(typeface, Typeface.BOLD) }

    private fun kvRow(label: String, value: String): LinearLayout {
        val p = Ui.pal(act)
        return LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, act.dp(3), 0, act.dp(3))
            addView(TextView(act).apply {
                text = label
                textSize = 14f
                setTextColor(p.muted)
                layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
            })
            addView(TextView(act).apply {
                text = value
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(p.ink)
            })
        }
    }

    private fun render() {
        val p = Ui.pal(act)

        // ---- Mode & connection card ----
        val modeLabel = if (prefs.localMode) "Local mode (offline)" else "Online mode"
        val serverLabel = prefs.serverUrl.ifEmpty { "Not configured" }
        swap(connSlot,
            Ui.card(
                act,
                heading("Connection"),
                kvRow("Mode", modeLabel),
                kvRow("Server", serverLabel),
                Ui.button(act, if (prefs.localMode) "Switch to Online mode" else "Switch to Local mode") { onModeClick() },
                Ui.gap(act, 2),
            )
        )

        // ---- Server vault stats (Online mode) ----
        if (!prefs.localMode && prefs.serverUrl.isNotEmpty()) {
            val st = serverStats
            if (loadingServer && st == null) {
                swap(serverSlot, Ui.card(act, heading("Stash Server"), Ui.muted(act, "Loading server stats…"), Ui.busyBar(act)))
            } else if (serverError.isNotEmpty()) {
                val btn = if (serverError.contains("Log in", ignoreCase = true)) {
                    Ui.button(act, "Go to Stash login", Ui.Kind.PRIMARY) { onGoToVault() }
                } else {
                    Ui.button(act, "Retry") { fetchServerStats() }
                }
                swap(serverSlot, Ui.card(act, heading("Stash Server"), Ui.muted(act, serverError), btn, Ui.gap(act, 2)))
            } else if (st != null) {
                val diskUsed = (st.diskTotal - st.diskFree).coerceAtLeast(0L)
                val diskFrac = if (st.diskTotal > 0L) diskUsed.toFloat() / st.diskTotal.toFloat() else 0f
                val cardViews = ArrayList<View>()
                cardViews.add(heading("Stash Server"))
                cardViews.add(kvRow("Total files", st.fileCount.toString()))
                cardViews.add(kvRow("Stored data", Formatter.formatShortFileSize(act, st.usedBytes)))
                cardViews.add(kvRow("Server disk free", "${Formatter.formatShortFileSize(act, st.diskFree)} of ${Formatter.formatShortFileSize(act, st.diskTotal)}"))
                cardViews.add(Ui.progressBar(act, diskFrac))
                if (st.whatsappCount > 0L) {
                    cardViews.add(kvRow("WhatsApp media", "${st.whatsappCount} (${Formatter.formatShortFileSize(act, st.whatsappBytes)})"))
                }
                if (st.byType.isNotEmpty()) {
                    cardViews.add(Ui.gap(act, 6))
                    cardViews.add(Ui.muted(act, "By file type").apply { setTypeface(null, Typeface.BOLD) })
                    for ((t, pair) in st.byType.entries.sortedByDescending { it.value.second }) {
                        cardViews.add(kvRow(t.label, "${pair.first} · ${Formatter.formatShortFileSize(act, pair.second)}"))
                    }
                }
                val cs = chatSnapshot
                if (cs != null) {
                    cardViews.add(Ui.gap(act, 6))
                    cardViews.add(Ui.muted(act, "WhatsApp chat snapshot").apply { setTypeface(null, Typeface.BOLD) })
                    cardViews.add(kvRow("Chats / messages", "${cs.chats} / ${cs.messages}"))
                    cardViews.add(kvRow("Snapshot size", Formatter.formatShortFileSize(act, cs.size)))
                    if (cs.ts > 0L) {
                        cardViews.add(kvRow("Backed up", DateFormat.getDateTimeInstance().format(Date(cs.ts * 1000L))))
                    }
                    cardViews.add(Ui.button(act, "Open WhatsApp chats") { onOpenChats() })
                }
                cardViews.add(Ui.gap(act, 2))
                swap(serverSlot, Ui.card(act, *cardViews.toTypedArray()))
            }
        } else {
            swap(serverSlot,
                Ui.card(
                    act,
                    heading("Stash Server"),
                    Ui.muted(act, "Server stats are paused while in Local mode."),
                )
            )
        }

        // ---- Local phone & backup stats (always available) ----
        val byStatus = db.countsByStatus()
        val totalDone = db.count()
        val sched = when (prefs.backupHours) {
            0 -> "Off"
            1 -> "Every hour"
            else -> "Every ${prefs.backupHours} hours"
        }
        val phoneViews = ArrayList<View>()
        phoneViews.add(heading("Phone & Backup"))
        phoneViews.add(kvRow("Files recorded", totalDone.toString()))
        if ((byStatus["uploaded"] ?: 0L) > 0L) phoneViews.add(kvRow("Uploaded by phone", byStatus["uploaded"].toString()))
        if ((byStatus["present"] ?: 0L) > 0L) phoneViews.add(kvRow("Already on server", byStatus["present"].toString()))
        phoneViews.add(kvRow("Backup schedule", sched))
        phoneViews.add(kvRow("Backup folders", prefs.fileTrees.size.toString()))
        phoneViews.add(kvRow("Browsed folders", prefs.browseTrees.size.toString()))
        if (prefs.lastRun > 0L) {
            phoneViews.add(kvRow("Last photo backup", DateFormat.getDateTimeInstance().format(Date(prefs.lastRun))))
        }
        if (prefs.status.isNotEmpty()) {
            phoneViews.add(Ui.muted(act, "Photo status: ${prefs.status}"))
        }
        phoneViews.add(kvRow("WhatsApp chat backup", if (prefs.chatEnabled) "On (every 6 hours)" else "Off"))
        if (prefs.chatLastRun > 0L) {
            phoneViews.add(kvRow("Last chat backup", DateFormat.getDateTimeInstance().format(Date(prefs.chatLastRun))))
        }
        if (prefs.chatStatus.isNotEmpty()) {
            phoneViews.add(Ui.muted(act, "Chat status: ${prefs.chatStatus}"))
        }
        phoneViews.add(Ui.button(act, "Backup & WhatsApp settings") { onOpenBackup() })
        phoneViews.add(Ui.gap(act, 2))
        swap(phoneSlot, Ui.card(act, *phoneViews.toTypedArray()))

        // ---- Phone internal storage ----
        val stat = StatFs(Environment.getDataDirectory().path)
        val total = stat.totalBytes
        val free = stat.availableBytes
        val used = (total - free).coerceAtLeast(0L)
        val frac = if (total > 0L) used.toFloat() / total.toFloat() else 0f
        swap(storageSlot,
            Ui.card(
                act,
                heading("Phone storage"),
                kvRow("Available", "${Formatter.formatShortFileSize(act, free)} of ${Formatter.formatShortFileSize(act, total)}"),
                Ui.progressBar(act, frac, if (frac > 0.9f) p.danger else p.accent),
                Ui.gap(act, 2),
            )
        )
    }
}
