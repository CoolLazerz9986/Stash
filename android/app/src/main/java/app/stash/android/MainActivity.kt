// Path: android/app/src/main/java/app/stash/android/MainActivity.kt
package app.stash.android

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import kotlin.math.abs

/**
 * Hosts the 3 main sections of Stash in a swipeable [SectionPager] with a native [BottomNavBar]:
 *   0 = Folders ([FoldersView], left)
 *   1 = Stash Vault (WebView host for `/` + layered `/chats`, middle, default)
 *   2 = Stats ([StatsView], right)
 *
 * Also manages Online vs Local mode: if no server is set up or the server is unreachable, the user can switch to
 * Local mode and keep using Folders and Stats offline instead of being locked out of the app.
 */
class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var db: BackupDb
    private lateinit var pager: SectionPager
    private lateinit var bottomBar: BottomNavBar
    private lateinit var foldersView: FoldersView
    private lateinit var statsView: StatsView

    private lateinit var web: WebView
    private lateinit var stack: Stack
    private lateinit var errorBox: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var loadingBox: LinearLayout // "Connecting…" screen over the files page while the server is being reached
    private lateinit var loadingText: TextView
    private lateinit var localBox: LinearLayout
    private lateinit var localSubText: TextView

    private val layers = ArrayList<Page>() // pages on top of the files page, last = the one showing
    private var moving = false // a page slide is running
    private var backDragging = false // the system back gesture is dragging the top page
    private var backGesture = 0 // drops a page's late answer once its Back gesture is over
    private lateinit var banner: Banner
    @Volatile private var webPagerLocked = false // set by index.html while a viewer/dialog/chips drag is active
    private var base = ""
    private var hasError = false
    private var serverOk = false // the last server check succeeded
    private var chatsPending = false // open /chats once the server check succeeds
    private var loadToken = 0
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var chooserDialog: AlertDialog? = null // the "Upload from…" menu, while it is open

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val cb = fileCallback
        fileCallback = null
        cb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
    }

    private val addFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && ::foldersView.isInitialized) {
            foldersView.addPickedFolder(uri)
            statsView.refresh()
        }
    }

    /**
     * Back while a page is on top of the files page: always one page down (chat -> chat list -> files), never to the
     * home page in one go. Enabled only while [layers] is not empty. On Android 14+ (with enableOnBackInvokedCallback)
     * the system gesture reports its progress, so the page follows the finger exactly like the edge swipe below.
     */
    private val pageBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            val c = layers.lastOrNull() ?: return
            if (moving) return
            val gesture = ++backGesture
            // Drag the page only if Back would leave it. With a menu or select mode open, the page handles Back itself.
            c.web.evaluateJavascript("!!(window.stashBackInside&&window.stashBackInside())") { inside ->
                if (gesture != backGesture || moving || inside == "true" || c !== layers.lastOrNull()) return@evaluateJavascript
                backDragging = true
                moving = true
            }
        }

        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            val c = layers.lastOrNull() ?: return
            if (backDragging) drag(c, backEvent.progress * stack.width)
        }

        override fun handleOnBackPressed() {
            backGesture++
            val c = layers.lastOrNull() ?: return
            if (backDragging) {
                backDragging = false
                moving = false
                slideTop(c, false, 220L) // carry on from where the finger left it
            } else if (!moving) {
                pageGoBack(c)
            }
        }

        override fun handleOnBackCancelled() {
            backGesture++
            if (!backDragging) return
            backDragging = false
            moving = false
            layers.lastOrNull()?.let { slideTop(it, true, 220L) } // spring back
        }
    }

    /** While this screen shows, download progress and results appear in the [Banner] instead of result notifications. */
    private val showEvent: (Events.Msg) -> Unit = { m -> if (::banner.isInitialized) banner.show(m) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        db = BackupDb(this)
        if (prefs.serverUrl.isEmpty() && !prefs.localMode) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        buildUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (moving) return // a slide is running; the next press counts
                if (pager.current == 0) {
                    if (foldersView.goBack()) return
                    selectSection(1, true)
                    return
                }
                if (pager.current == 2) {
                    selectSection(1, true)
                    return
                }
                if (prefs.localMode || hasError) {
                    moveTaskToBack(true)
                    return
                }
                // Only reached on the files page (pageBack takes over while a page is on top):
                // 1) close the website's open dialog / menu / search / selection, 2) leave the app.
                web.evaluateJavascript(
                    "(function(){var d=document.querySelector('dialog[open]');if(d){d.close();return 1}" +
                        "if(window.stashBack&&window.stashBack())return 1;return 0})()"
                ) { result ->
                    if (result != "1") moveTaskToBack(true)
                }
            }
        })
        // added last, so it is asked first whenever it is enabled
        onBackPressedDispatcher.addCallback(this, pageBack)

        // Only on a fresh start: a screen restored after process death gets the same intent again.
        val openChats = savedInstanceState == null && intent.getStringExtra(EXTRA_PATH) == "/chats" && prefs.serverUrl.isNotEmpty()
        if (openChats) prefs.localMode = false
        if (prefs.localMode || prefs.serverUrl.isEmpty()) {
            showLocalVault()
        } else {
            chatsPending = openChats
            load("/", true)
        }
    }

    /** Started again with a page to show (the "Open chats" button on the backup screen). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path == "/chats" && ::web.isInitialized && prefs.serverUrl.isNotEmpty()) {
            selectSection(1, false)
            if (!prefs.localMode && serverOk && !hasError) {
                openPage("/chats", false)
            } else {
                chatsPending = true
                if (prefs.localMode) setLocalMode(false) else if (hasError) load()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(isChats: Boolean): WebView { // isChats = a page on top of the files page
        val w = WebView(this)
        w.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.setBackgroundColor(Ui.themeBackground(this)) // no white flash while a page loads or slides in
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true // the site remembers theme / view / sort in localStorage
        w.settings.allowFileAccess = false
        w.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptCookie(true)
        w.addJavascriptInterface(Bridge(), "StashApp")

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val s = request.url.toString()
                if (s == base || s.startsWith("$base/") || s.startsWith("$base?")) {
                    // pages of this app slide natively instead of loading inside the page that links to them
                    val path = request.url.path ?: "/"
                    if (!isChats && path == "/chats") { openPage(s.removePrefix(base)); return true }
                    if (isChats && (path == "/" || path == "/index.html")) { closePage(); return true }
                    return false
                }
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url)) // anything off-server opens in the real browser
                } catch (e: ActivityNotFoundException) {
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view === web) {
                    hasError = false
                    webPagerLocked = false
                } else {
                    pageOf(view)?.failed = false
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                val problem = unreachable(base, error.description.toString())
                if (view === web) {
                    hasError = true
                    showError(problem)
                } else {
                    pageOf(view)?.showFailure(problem) // only this page: the ones under it stay as they are
                }
            }

            /** The page is on screen: drop the "Connecting…" screen now, not when every last image has loaded (onPageFinished). */
            override fun onPageCommitVisible(view: WebView, url: String?) {
                if (view === web && !hasError) hideLoading()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (view === web) {
                    if (!hasError) errorBox.visibility = View.GONE
                    hideLoading()
                } else {
                    pageOf(view)?.let { if (!it.failed) it.clearFailure() }
                }
                CookieManager.getInstance().flush()
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            // the site's "Upload" button / file input
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = try {
                    params.createIntent()
                } catch (e: Exception) {
                    Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                chooserDialog?.dismiss()
                val folders = selectedFolders()
                if (folders.isEmpty()) {
                    launchChooser(intent, null)
                    return true
                }
                // a menu first: any folder (the system picker from the top) or straight into one of the folders chosen in the app
                val names = arrayOf("Choose from all storage") + folders.map { it.first }.toTypedArray()
                val d = AlertDialog.Builder(this@MainActivity)
                    .setTitle("Upload from…")
                    .setItems(names) { _, which -> launchChooser(intent, if (which == 0) null else folders[which - 1].second) }
                    .setOnCancelListener { cancelChooser() }
                    .create()
                chooserDialog = d
                d.show()
                Ui.styleDialog(d)
                return true
            }
        }

        // the site's single-file "Download" links
        w.setDownloadListener { url, _, contentDisposition, _, _ ->
            if (url.startsWith(base)) {
                Downloader.start(
                    this, url, "GET", null, CookieManager.getInstance().getCookie(url),
                    Downloader.fileName(contentDisposition) ?: "download",
                )
            }
        }
        return w
    }

    private fun buildUi() {
        val p = Ui.pal(this)
        Ui.applySystemBars(this, p.panel)

        web = newWebView(false)

        errorText = errorLabel()
        errorBox = errorPanel(errorText) { load() }

        loadingText = Ui.muted(this).apply { gravity = Gravity.CENTER }
        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(p.bg)
            visibility = View.GONE
            isClickable = true // swallow touches so the blank page underneath is not poked while loading
            addView(ProgressBar(this@MainActivity).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(p.accent)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            })
            addView(Ui.gap(this@MainActivity, 14))
            addView(loadingText)
        }

        localSubText = Ui.muted(this).apply { gravity = Gravity.CENTER }
        localBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(p.bg)
            visibility = View.GONE
            val card = Ui.card(
                this@MainActivity,
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(Ui.iconView(this@MainActivity, Ui.NavIcon.PHONE, 22, p.warn).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) }
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = "Local mode"
                        textSize = 20f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.ink)
                    })
                },
                Ui.body(
                    this@MainActivity,
                    "Stash Vault is paused while in Local mode. Swipe left for Folders or right for Stats.",
                ),
                localSubText,
                Ui.button(this@MainActivity, "Go Online", Ui.Kind.PRIMARY) { setLocalMode(false) },
                Ui.button(this@MainActivity, "Browse phone folders") { selectSection(0, true) },
                Ui.button(this@MainActivity, "Phone backup & settings") {
                    startActivity(Intent(this@MainActivity, BackupActivity::class.java))
                },
                Ui.gap(this@MainActivity, 2),
            )
            addView(card)
        }

        stack = Stack(this).apply {
            setBackgroundColor(p.bg)
            addView(web)
            addView(errorBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(loadingBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(localBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        foldersView = FoldersView(
            act = this,
            prefs = prefs,
            db = db,
            onPickFolder = { addFolderPicker.launch(null) },
            onModeClick = { showModeDialog() },
            onUploadDone = {
                statsView.refresh(fetchRemote = !prefs.localMode)
                refreshVaultList()
            },
        )

        statsView = StatsView(
            act = this,
            prefs = prefs,
            db = db,
            onModeClick = { showModeDialog() },
            onOpenBackup = { startActivity(Intent(this, BackupActivity::class.java)) },
            onOpenChats = {
                if (!prefs.localMode && prefs.serverUrl.isNotEmpty()) {
                    selectSection(1, true)
                    openPage("/chats", true)
                }
            },
            onGoToVault = { selectSection(1, true) },
        )

        pager = SectionPager(this, initialPage = 1).apply {
            isSwipeLocked = { layers.isNotEmpty() || moving || webPagerLocked }
            setPages(foldersView, stack, statsView)
            onPageChanged = { idx ->
                bottomBar.setSelected(idx)
                if (idx != 1) chatsPending = false
                refreshSection(idx)
            }
        }

        bottomBar = BottomNavBar(this) { idx ->
            selectSection(idx, true)
        }

        banner = Banner(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
            addView(pager, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(banner)
            addView(bottomBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
    }

    private fun errorLabel(): TextView = Ui.body(this).apply { textSize = 16f; gravity = Gravity.CENTER }

    private fun unreachable(server: String, problem: String) =
        "Can't reach $server\n\n$problem\n\nIs the server running and is this phone on the same network?"

    /** The "can't reach the server" screen, for the files page and for each page on top of it. */
    private fun errorPanel(label: TextView, retry: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(24), dp(24), dp(24), dp(24))
        setBackgroundColor(Ui.pal(this@MainActivity).bg)
        visibility = View.GONE
        addView(label)
        addView(Ui.gap(this@MainActivity, 16))
        addView(Ui.button(this@MainActivity, "Try again", Ui.Kind.PRIMARY) { retry() })
        addView(Ui.button(this@MainActivity, "Switch to Local mode") { setLocalMode(true) })
        addView(Ui.button(this@MainActivity, "Change server") {
            startActivity(Intent(this@MainActivity, SetupActivity::class.java))
        })
    }

    /** The Stash section's file list, fetched again in place (no page reload, so scroll, search and filters stay). */
    private fun refreshVaultList() {
        if (prefs.localMode || hasError || !serverOk) return
        web.evaluateJavascript("if(typeof refresh==='function')refresh()", null)
    }

    private fun selectSection(index: Int, animate: Boolean) {
        if (index != 1) {
            chatsPending = false // the user went elsewhere while the server was still being reached
            if (layers.isNotEmpty()) removeAllPages()
        }
        val sameSection = pager.current == index
        pager.select(index, animate)
        bottomBar.setSelected(index)
        if (sameSection) refreshSection(index) // a change of section is refreshed by onPageChanged, once
    }

    private fun refreshSection(index: Int) {
        if (index == 0) foldersView.refresh()
        else if (index == 2) statsView.refresh(fetchRemote = !prefs.localMode && prefs.serverUrl.isNotEmpty())
    }

    // ---------------------------------------------------------------- Online / Local mode

    private fun showModeDialog() {
        val hasServer = prefs.serverUrl.isNotEmpty()
        val options = arrayOf(
            if (hasServer) "Online mode (${prefs.serverUrl})" else "Online mode (set up server)",
            "Local mode (offline, phone only)",
            "Change / configure server",
        )
        val checked = if (prefs.localMode || !hasServer) 1 else 0
        val d = AlertDialog.Builder(this)
            .setTitle("App mode")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> setLocalMode(false)
                    1 -> setLocalMode(true)
                    2 -> startActivity(Intent(this, SetupActivity::class.java))
                }
            }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun setLocalMode(local: Boolean) {
        if (!local && prefs.serverUrl.isEmpty()) {
            startActivity(Intent(this, SetupActivity::class.java))
            return
        }
        prefs.localMode = local
        if (local) {
            showLocalVault()
        } else {
            localBox.visibility = View.GONE
            load("/", false)
        }
        foldersView.refreshMode()
        statsView.refresh(fetchRemote = !local)
    }

    private fun showLocalVault() {
        webPagerLocked = false // Local mode has no page to own the swipe: never keep the sections locked from the last one
        chatsPending = false
        hasError = false
        errorBox.visibility = View.GONE
        hideLoading()
        removeAllPages()
        if (::web.isInitialized) web.stopLoading()
        localSubText.text = if (prefs.serverUrl.isEmpty()) {
            "No server configured yet. Tap Go Online to connect to a Stash server."
        } else {
            "Saved server: ${prefs.serverUrl}"
        }
        localBox.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- page slides

    /** The files page moves a little the other way while a page slides over it (same 24% as the website's own slide). */
    private val parallax = 0.24f

    /** A page on top of the files page: its WebView, and its own error screen, so a failure here leaves the others alone. */
    private inner class Page(val web: WebView, private val url: String) : FrameLayout(this@MainActivity) {
        var failed = false
        private var error: View? = null
        private val label by lazy { errorLabel() }

        init {
            addView(web)
        }

        fun load() = web.loadUrl(url)

        fun showFailure(message: String) {
            failed = true
            label.text = message
            val box = error ?: errorPanel(label) { retry() }.also {
                it.isClickable = true // swallow touches so the failed page underneath is not poked
                error = it
                addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            box.visibility = View.VISIBLE
        }

        fun clearFailure() {
            error?.visibility = View.GONE
        }

        /** Loads this page again. The error screen stays until the load finishes, so no browser error page flashes. */
        fun retry() {
            failed = false
            label.text = "Connecting to $base…"
            load()
        }
    }

    private fun pageOf(view: WebView): Page? = layers.firstOrNull { it.web === view }

    /** The page under the top one (the files page when only one page is on top). */
    private fun below(): View = if (layers.size >= 2) layers[layers.size - 2] else web

    /** Call after [layers] changed: Back is native while a page is on top, and the edge swipe is protected from the system gesture. */
    private fun layersChanged() {
        pageBack.isEnabled = layers.isNotEmpty()
        if (::stack.isInitialized) stack.updateExclusion()
    }

    /**
     * A page slides in from the right over the current one: [path] is "/chats" or "/chats?c=ID&n=NAME" (one chat).
     * [animate] = false just puts it there (app start, "Open chats").
     */
    private fun openPage(path: String, animate: Boolean = true) {
        if (moving || !::web.isInitialized || prefs.localMode) return
        if (path == "/chats" && layers.isNotEmpty()) return // already open
        val under = layers.lastOrNull() ?: web
        val c = Page(newWebView(true), base + path)
        layers.add(c)
        layersChanged()
        stack.addView(c, stack.indexOfChild(errorBox)) // above the other pages, below the files page's error screen
        c.load()
        val w = stack.width.toFloat()
        if (!animate || w <= 0f) {
            under.translationX = -w * parallax
            return
        }
        moving = true
        var done = false
        val finish = { if (!done) { done = true; moving = false } }
        stack.postDelayed({ finish() }, 280L + 250L) // a cancelled animation never runs its end action: do not stay "moving" for ever
        c.translationX = w
        c.post { // after the new view has been laid out, so the first frame of the slide is not spent on building it
            val ms = 280L
            val ease = DecelerateInterpolator(1.6f)
            under.animate().translationX(-w * parallax).setDuration(ms).setInterpolator(ease).withLayer().start()
            c.animate().translationX(0f).setDuration(ms).setInterpolator(ease).withLayer()
                .withEndAction { finish() }.start()
        }
    }

    /** The Back button: the page first gets to close its menu or leave select mode ([window.stashBack] in chats.html). */
    private fun pageGoBack(c: Page) {
        if (c.failed) {
            closePage()
            return
        }
        c.web.evaluateJavascript("!!(window.stashBack&&window.stashBack())") { handled ->
            if (handled != "true" && c === layers.lastOrNull()) closePage() // still loading, or not a chats page
        }
    }

    /** The top page slides out to the right and is thrown away (opened again, it is built fresh with fresh data). */
    private fun closePage() {
        val c = layers.lastOrNull() ?: return
        if (moving) return
        slideTop(c, false, 260L)
    }

    /** Animate from wherever the drag left it: [open] = back to fully open, otherwise out to the right and gone. */
    private fun slideTop(c: Page, open: Boolean, baseMs: Long) {
        val w = stack.width.toFloat().coerceAtLeast(1f)
        val under = below()
        val remaining = (if (open) c.translationX else w - c.translationX) / w // 0..1 of the screen still to travel
        val ms = (baseMs * remaining.coerceIn(0.35f, 1f)).toLong()
        val ease = DecelerateInterpolator(1.4f)
        moving = true
        var done = false
        val finish = {
            if (!done) {
                done = true
                moving = false
                if (!open && c in layers) removePage(c)
            }
        }
        stack.postDelayed({ finish() }, ms + 200L) // same safety net as in openPage
        under.animate().translationX(if (open) -w * parallax else 0f).setDuration(ms).setInterpolator(ease).withLayer().start()
        c.animate().translationX(if (open) 0f else w).setDuration(ms).setInterpolator(ease).withLayer()
            .withEndAction { finish() }.start()
    }

    private fun removePage(c: Page) {
        layers.remove(c)
        layersChanged()
        stack.removeView(c)
        c.web.stopLoading()
        c.removeView(c.web)
        c.web.destroy()
        if (layers.isEmpty()) web.translationX = 0f
    }

    private fun removeAllPages() {
        while (layers.isNotEmpty()) removePage(layers.last())
        if (::web.isInitialized) web.translationX = 0f
        moving = false // nothing is left to slide
        backDragging = false
    }

    /** Both pages follow the finger: the top one by [dx], the one under it by a fraction of it (parallax). */
    private fun drag(c: Page, dx: Float) {
        val w = stack.width.toFloat().coerceAtLeast(1f)
        val x = dx.coerceIn(0f, w)
        c.translationX = x
        below().translationX = -w * parallax * (1f - x / w)
    }

    /**
     * The layout that holds the pages. It takes over a swipe that starts at the left edge and goes to the right while
     * a page is on top of the files page, so the finger drags that page natively. (On phones with gesture navigation
     * on Android 14+ the system Back gesture does the same through [pageBack]; on Android 10-13 a strip of the left
     * edge is taken out of the system gesture so this swipe wins.)
     */
    private inner class Stack(ctx: Context) : FrameLayout(ctx) {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val edge = ctx.dp(40)
        private var downX = 0f
        private var downY = 0f
        private var tracking = false
        private var dragging = false
        private var vt: VelocityTracker? = null

        private fun end() {
            tracking = false
            dragging = false
            vt?.recycle()
            vt = null
        }

        /** Android 10-13: keep the system Back gesture off a 200 dp strip of the left edge while a page is on top. */
        fun updateExclusion() {
            if (Build.VERSION.SDK_INT !in 29..33) return
            if (layers.isEmpty() || height <= 0) {
                setSystemGestureExclusionRects(emptyList())
                return
            }
            val h = minOf(height, context.dp(200))
            val top = (height - h) / 2
            setSystemGestureExclusionRects(listOf(Rect(0, top, edge, top + h)))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            if (changed) updateExclusion()
        }

        /** A WebView asks its parent not to intercept once it thinks it is scrolling; an edge swipe must not be cancelled by that. */
        override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
            if (tracking || dragging) return
            super.requestDisallowInterceptTouchEvent(disallowIntercept)
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    end()
                    tracking = layers.isNotEmpty() && !moving && e.x <= edge
                    if (tracking) {
                        downX = e.x
                        downY = e.y
                        vt = VelocityTracker.obtain().also { it.addMovement(e) }
                    }
                }
                MotionEvent.ACTION_MOVE -> if (tracking && !dragging) {
                    vt?.addMovement(e)
                    val dx = e.x - downX
                    val dy = e.y - downY
                    if (abs(dy) > slop && abs(dy) > abs(dx)) tracking = false // it is a scroll
                    else if (dx > slop) { // to the right: this layout takes the gesture, the page gets a cancel
                        dragging = true
                        moving = true
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> end()
            }
            return false
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val c = layers.lastOrNull()
            if (!dragging || c == null) {
                end()
                moving = false
                return false
            }
            vt?.addMovement(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> drag(c, e.x - downX)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = e.x - downX
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    val leave = e.actionMasked == MotionEvent.ACTION_UP &&
                        (dx > width * 0.35f || (dx > context.dp(24) && vx > context.dp(400)))
                    end()
                    moving = false
                    slideTop(c, !leave, 220L)
                }
            }
            return true
        }
    }

    // ----------------------------------------------------------------

    /** [start] = a folder to open the picker in; null = the top of the phone's storage (so it does not reopen in the WhatsApp folder). */
    private fun startAtStorageRoot(intent: Intent, start: Uri? = null) {
        intent.action = Intent.ACTION_OPEN_DOCUMENT
        intent.putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            start ?: DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:"),
        )
    }

    private fun launchChooser(intent: Intent, start: Uri?) {
        startAtStorageRoot(intent, start)
        try {
            chooser.launch(intent)
        } catch (e: ActivityNotFoundException) {
            cancelChooser()
        }
    }

    private fun cancelChooser() {
        val cb = fileCallback
        fileCallback = null
        cb?.onReceiveValue(null)
    }

    /** The folders picked in the app (backup folders and Folders-tab folders), as name to the folder's own address. */
    private fun selectedFolders(): List<Pair<String, Uri>> =
        (prefs.fileTrees + prefs.browseTrees).distinct().mapNotNull { t ->
            try {
                val tree = Uri.parse(t)
                val label = Uri.decode(t).substringAfterLast(':').substringAfterLast('/').ifEmpty { "Storage root" }
                label to DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            } catch (e: Exception) {
                null
            }
        }.sortedBy { it.first.lowercase() }

    private fun showError(message: String) {
        webPagerLocked = false // the page behind this screen is not what the finger is on
        hideLoading()
        errorText.text = message
        if (errorBox.visibility != View.VISIBLE) {
            errorBox.visibility = View.VISIBLE
            Ui.fadeIn(errorBox, riseDp = 0)
        }
    }

    /** Shows the spinner right away (after a 120 ms grace so a quick reload does not flash it). */
    private fun showLoading(server: String) {
        loadingText.text = "Connecting to $server…"
        if (loadingBox.visibility != View.VISIBLE) {
            loadingBox.visibility = View.VISIBLE
            Ui.fadeIn(loadingBox, delayMs = 120L, riseDp = 0)
        }
    }

    private fun hideLoading() {
        loadingBox.animate().cancel()
        loadingBox.visibility = View.GONE
    }

    /** Same wording as the setup screen, so an unreachable server reads the same everywhere. */
    private fun friendly(e: Exception): String = when (e) {
        is UnknownHostException -> "Can't find that address."
        is ConnectException -> "The server refused the connection."
        is SocketTimeoutException -> "Timed out."
        else -> e.message ?: "Could not connect"
    }

    private fun load(path: String = "/", keepChats: Boolean = false) {
        base = prefs.serverUrl
        if (base.isEmpty()) {
            showLocalVault()
            return
        }
        hasError = false
        serverOk = false
        errorBox.visibility = View.GONE
        localBox.visibility = View.GONE
        showLoading(base)
        val startedAt = SystemClock.uptimeMillis()
        val server = base
        val target = server + (if (path.startsWith("/")) path else "/")
        val token = ++loadToken
        var settled = false // UI thread only: the first of "answer", "no network" or "deadline" wins, the rest are ignored
        fun fail(problem: String) {
            if (settled) return
            settled = true
            // keep the spinner up for at least 0.5 s, so "Try again" visibly tries instead of looking like nothing happened
            val wait = (500L - (SystemClock.uptimeMillis() - startedAt)).coerceAtLeast(0L)
            stack.postDelayed({
                if (isFinishing || isDestroyed || token != loadToken || prefs.localMode) return@postDelayed
                hasError = true
                web.stopLoading()
                showError(unreachable(server, problem))
            }, wait)
        }
        if (!hasNetwork()) { // Wi-Fi and mobile data both off: nothing to wait for
            fail("No network connection.")
            return
        }
        // Hard stop. The check below has its own timeouts, but the HTTP stack may retry a dead connection and take far longer.
        stack.postDelayed({ if (token == loadToken) fail("Timed out.") }, CHECK_DEADLINE_MS)
        Thread {
            val problem: String? = try {
                StashApi.session(server, 5_000) // gives up sooner than the setup screen
                null
            } catch (e: Exception) {
                friendly(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || token != loadToken || prefs.localMode || settled) return@runOnUiThread
                if (problem == null) {
                    settled = true
                    if (!keepChats) { removeAllPages(); moving = false; backDragging = false }
                    web.loadUrl(target)
                    serverOk = true
                    if (chatsPending) {
                        chatsPending = false
                        openPage("/chats", false)
                    }
                } else {
                    fail(problem)
                }
            }
        }.start()
    }

    private fun hasNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return try { cm.activeNetwork != null } catch (e: SecurityException) { true }
    }

    override fun onResume() {
        if (::banner.isInitialized) banner.hide() // whatever it showed before is old; a running download repaints it
        Events.listen(showEvent)
        super.onResume()
        if (!::web.isInitialized) return
        val url = prefs.serverUrl
        if (url.isEmpty() && !prefs.localMode) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
        } else if (prefs.localMode) {
            showLocalVault()
        } else if (url != base || hasError) {
            load()
        } else {
            layers.filter { it.failed }.forEach { it.retry() } // reconnect only the pages that had failed
        }
        foldersView.refresh()
        statsView.refresh(fetchRemote = !prefs.localMode && url.isNotEmpty() && pager.current == 2)
    }

    override fun onPause() {
        Events.unlisten(showEvent)
        if (::web.isInitialized) CookieManager.getInstance().flush() // keep the 30-day login across restarts
        super.onPause()
    }

    override fun onDestroy() {
        chooserDialog?.dismiss()
        if (::foldersView.isInitialized) foldersView.destroy()
        if (::statsView.isInitialized) statsView.destroy()
        layers.forEach { it.web.destroy() }
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    /** Exposed to the website as window.StashApp (only exists inside this app). */
    private inner class Bridge {
        /** The zip download is a POST, which the WebView can't hand to a downloader, so the page asks us to do it. */
        @JavascriptInterface
        fun downloadZip(ids: String) {
            if (!Regex("^(all|[0-9a-f]{32}(,[0-9a-f]{32})*)$").matches(ids)) return
            Downloader.start(
                this@MainActivity, "$base/api/zip", "POST", "ids=" + URLEncoder.encode(ids, "UTF-8"),
                CookieManager.getInstance().getCookie("$base/"), "stash.zip",
            )
        }

        @JavascriptInterface
        fun openSettings() {
            runOnUiThread { startActivity(Intent(this@MainActivity, BackupActivity::class.java)) }
        }

        @JavascriptInterface
        fun openPage(path: String) {
            if (!Regex("^/chats(\\?[A-Za-z0-9%=&_.~!'()*-]{0,600})?$").matches(path)) return
            runOnUiThread { this@MainActivity.openPage(path) }
        }

        @JavascriptInterface
        fun closePage() {
            runOnUiThread { this@MainActivity.closePage() }
        }

        /** Locks the outer 3-section horizontal swipe while a WebView dialog viewer or horizontal chip bar is active. */
        @JavascriptInterface
        fun lockPager(locked: Boolean) {
            webPagerLocked = locked
        }
    }

    companion object {
        /** Intent extra: which page of the server to open ("/chats"). */
        const val EXTRA_PATH = "path"

        /** The server check is cut off after this long, whatever the HTTP stack is doing (it has its own 5 s timeouts underneath). */
        private const val CHECK_DEADLINE_MS = 6_000L
    }
}