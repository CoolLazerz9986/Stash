// Path: android/app/src/main/java/app/stash/android/FoldersView.kt
package app.stash.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Section 0 (left of Stash): Local folder browsing via SAF.
 * Works offline in Local mode and online in Online mode. Lists folders from [Prefs.browseTrees] and [Prefs.fileTrees],
 * lets you navigate subfolders, filter by name, open files locally, see backup status ([BackupDb]), and upload a file
 * straight to Stash when online.
 */
class FoldersView(
    private val act: Activity,
    private val prefs: Prefs,
    private val db: BackupDb,
    private val onPickFolder: () -> Unit,
    private val onModeClick: () -> Unit,
    private val onUploadDone: () -> Unit,
) : LinearLayout(act) {

    private data class Crumb(val tree: Uri, val docId: String, val label: String)
    private data class RootFolder(val treeText: String, val label: String, val isBackup: Boolean, val isBrowse: Boolean)

    private val exec = Executors.newSingleThreadExecutor()
    private val stack = ArrayList<Crumb>() // empty = root folder list
    private var entries: List<WaEntry> = emptyList()
    private var sortByDate = false
    private var query = ""
    private var loading = false
    private var loadToken = 0
    private var loadError = ""

    private val modeSlot = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val backBtn = Ui.iconView(act, Ui.NavIcon.BACK, 20, Ui.pal(act).ink)
    private val titleView = Ui.title(act, "Folders")
    private val pathText = Ui.muted(act, "Phone folders")
    private val sortBtn = Ui.button(act, "Name", Ui.Kind.SECONDARY) { toggleSort() }
    private val addBtn = Ui.button(act, "+ Add", Ui.Kind.PRIMARY) { onPickFolder() }
    private val searchField: EditText
    private val listContainer = LinearLayout(act).apply { orientation = VERTICAL }

    init {
        val p = Ui.pal(act)
        orientation = VERTICAL
        setBackgroundColor(p.bg)

        val backWrap = LinearLayout(act).apply {
            gravity = Gravity.CENTER
            setPadding(act.dp(6), act.dp(6), act.dp(6), act.dp(6))
            background = Ui.pressable(act, Ui.shape(act, p.panel, p.line, 10), 10, (p.ink and 0x00FFFFFF) or 0x22000000)
            addView(backBtn)
            setOnClickListener { goBack() }
            visibility = View.GONE
            layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = act.dp(10) }
        }
        backBtn.tag = backWrap

        val headerRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(act.dp(16), act.dp(14), act.dp(16), act.dp(6))
            addView(backWrap)
            addView(LinearLayout(act).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
                addView(titleView)
                addView(pathText.apply { setPadding(0, 0, 0, 0) })
            })
            addView(modeSlot)
        }

        searchField = Ui.field(act, "Filter this folder…").apply {
            setSingleLine(true)
            layoutParams = LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = act.dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim().orEmpty()
                    render()
                }
            })
        }

        val controlsRow = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(act.dp(16), act.dp(4), act.dp(16), act.dp(8))
            addView(searchField)
            addView(sortBtn.apply {
                layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = act.dp(8) }
            })
            addView(addBtn.apply { layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT) })
        }

        val scroll = ScrollView(act).apply {
            isFillViewport = true
            layoutParams = LayoutParams(MATCH_PARENT, 0, 1f)
            addView(listContainer.apply {
                setPadding(act.dp(16), act.dp(4), act.dp(16), act.dp(20))
            })
        }

        addView(headerRow)
        addView(controlsRow)
        addView(scroll)
        refreshMode()
        render()
    }

    fun refreshMode() {
        modeSlot.removeAllViews()
        modeSlot.addView(Ui.modePill(act, prefs.localMode, onModeClick))
    }

    fun refresh() {
        refreshMode()
        if (stack.isEmpty()) render() else loadCurrent()
    }

    fun addPickedFolder(uri: Uri) {
        try {
            act.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs.browseTrees = prefs.browseTrees + uri.toString()
            refresh()
        } catch (e: SecurityException) {
            Toast.makeText(act, "Could not keep access to that folder: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Goes up one subfolder if inside a folder. Returns true if handled. */
    fun goBack(): Boolean {
        if (stack.isEmpty()) return false
        stack.removeAt(stack.lastIndex)
        query = ""
        searchField.setText("")
        if (stack.isEmpty()) {
            entries = emptyList()
            loadError = ""
            render()
        } else {
            loadCurrent()
        }
        return true
    }

    fun destroy() {
        exec.shutdownNow()
    }

    private fun toggleSort() {
        sortByDate = !sortByDate
        sortBtn.text = if (sortByDate) "Newest" else "Name"
        render()
    }

    private fun treeLabel(tree: String): String =
        Uri.decode(tree).substringAfterLast(':').substringAfterLast('/').ifEmpty { "Storage root" }

    private fun rootFolders(): List<RootFolder> {
        val backup = prefs.fileTrees
        val browse = prefs.browseTrees
        val all = (backup + browse).distinct()
        return all.map { RootFolder(it, treeLabel(it), it in backup, it in browse) }
            .sortedBy { it.label.lowercase() }
    }

    private fun openRoot(rf: RootFolder) {
        val tree = Uri.parse(rf.treeText)
        stack.clear()
        stack.add(Crumb(tree, DocumentsContract.getTreeDocumentId(tree), rf.label))
        query = ""
        searchField.setText("")
        loadCurrent()
    }

    private fun openSubfolder(entry: WaEntry) {
        val top = stack.lastOrNull() ?: return
        stack.add(Crumb(top.tree, entry.id, entry.name))
        query = ""
        searchField.setText("")
        loadCurrent()
    }

    private fun loadCurrent() {
        val top = stack.lastOrNull() ?: return
        val token = ++loadToken
        loading = true
        loadError = ""
        render()
        exec.execute {
            val loaded: Result<List<WaEntry>> = try {
                Result.success(WaSource.children(act, top.tree, top.docId))
            } catch (e: SecurityException) {
                Result.failure(SecurityException("Permission to read this folder was lost. Remove it and add it again."))
            } catch (e: Exception) {
                Result.failure(e)
            }
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed || token != loadToken) return@runOnUiThread
                loading = false
                loaded.onSuccess {
                    entries = it
                    loadError = ""
                }.onFailure {
                    entries = emptyList()
                    loadError = it.message ?: "Could not read folder"
                }
                render()
            }
        }
    }

    private fun render() {
        val p = Ui.pal(act)
        val backWrap = backBtn.tag as View
        backWrap.visibility = if (stack.isEmpty()) View.GONE else View.VISIBLE
        titleView.text = stack.lastOrNull()?.label ?: "Folders"
        pathText.text = if (stack.isEmpty()) {
            "Phone folders (${rootFolders().size})"
        } else {
            stack.joinToString(" / ") { it.label }
        }
        addBtn.visibility = if (stack.isEmpty()) View.VISIBLE else View.GONE
        sortBtn.visibility = if (stack.isEmpty()) View.GONE else View.VISIBLE

        listContainer.removeAllViews()

        if (stack.isEmpty()) {
            renderRoot(p)
            return
        }

        if (loading) {
            listContainer.addView(Ui.card(act, Ui.muted(act, "Loading folder contents…")))
            return
        }
        if (loadError.isNotEmpty()) {
            listContainer.addView(
                Ui.card(
                    act,
                    Ui.body(act, loadError),
                    Ui.button(act, "Try again") { loadCurrent() },
                )
            )
            return
        }

        val q = query.lowercase()
        val filtered = entries
            .filter { !it.name.startsWith(".") && (q.isEmpty() || it.name.lowercase().contains(q)) }
            .sortedWith(
                compareByDescending<WaEntry> { it.dir }.let { cmp ->
                    if (sortByDate) cmp.thenByDescending { it.modified }.thenBy { it.name.lowercase() }
                    else cmp.thenBy { it.name.lowercase() }
                }
            )

        if (filtered.isEmpty()) {
            listContainer.addView(
                Ui.card(
                    act,
                    Ui.muted(act, if (q.isNotEmpty()) "No files or folders match \"$query\"." else "This folder is empty."),
                )
            )
            return
        }

        for (entry in filtered) {
            listContainer.addView(entryRow(entry, p))
        }
    }

    private fun renderRoot(p: Ui.Palette) {
        val q = query.lowercase()
        val roots = rootFolders().filter { q.isEmpty() || it.label.lowercase().contains(q) }
        if (roots.isEmpty()) {
            listContainer.addView(
                Ui.card(
                    act,
                    Ui.body(act, if (q.isNotEmpty()) "No folders match \"$query\"." else "No phone folders added yet."),
                    Ui.muted(
                        act,
                        "Add a folder to browse files offline in Local mode, inspect backup status, open files, or upload straight to Stash when online.",
                    ),
                    Ui.button(act, "Choose a folder", Ui.Kind.PRIMARY) { onPickFolder() },
                )
            )
            return
        }

        for (rf in roots) {
            val tag = when {
                rf.isBackup && rf.isBrowse -> "Backup + Browsed"
                rf.isBackup -> "Backup folder"
                else -> "Browsed folder"
            }
            val row = LinearLayout(act).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.pressable(act, Ui.shape(act, p.panel, p.line, 14), 14, (p.ink and 0x00FFFFFF) or 0x1A000000)
                setPadding(act.dp(14), act.dp(12), act.dp(14), act.dp(12))
                layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = act.dp(10) }

                val iconBox = LinearLayout(act).apply {
                    gravity = Gravity.CENTER
                    background = Ui.shape(act, p.accentSoft, null, 10)
                    layoutParams = LayoutParams(act.dp(40), act.dp(40)).apply { marginEnd = act.dp(12) }
                    addView(Ui.iconView(act, Ui.NavIcon.FOLDER, 20, p.accent))
                }
                val textCol = LinearLayout(act).apply {
                    orientation = VERTICAL
                    layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
                    addView(TextView(act).apply {
                        text = rf.label
                        textSize = 15.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.ink)
                    })
                    addView(TextView(act).apply {
                        text = tag
                        textSize = 12.5f
                        setTextColor(p.muted)
                    })
                }
                addView(iconBox)
                addView(textCol)
                setOnClickListener { openRoot(rf) }
                setOnLongClickListener {
                    rootMenu(rf)
                    true
                }
            }
            listContainer.addView(row)
        }
    }

    private fun rootMenu(rf: RootFolder) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add("Open folder" to { openRoot(rf) })
        if (rf.isBrowse) {
            actions.add("Remove from Folders" to {
                prefs.browseTrees = prefs.browseTrees - rf.treeText
                if (rf.treeText !in prefs.fileTrees && rf.treeText != prefs.chatTree) {
                    try {
                        act.contentResolver.releasePersistableUriPermission(
                            Uri.parse(rf.treeText),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    } catch (_: SecurityException) {
                    }
                }
                render()
            })
        }
        val d = AlertDialog.Builder(act)
            .setTitle(rf.label)
            .setItems(Array(actions.size) { actions[it].first }) { _, which -> actions[which].second() }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun iconFor(entry: WaEntry): Pair<Ui.NavIcon, Int> {
        val p = Ui.pal(act)
        if (entry.dir) return Ui.NavIcon.FOLDER to p.accent
        return when (FileFilter.typeOf(entry.name, entry.mime)) {
            FileFilter.Type.PHOTOS -> Ui.NavIcon.IMAGE to p.accent
            FileFilter.Type.VIDEOS -> Ui.NavIcon.VIDEO to p.accent
            FileFilter.Type.AUDIO -> Ui.NavIcon.AUDIO to p.warn
            FileFilter.Type.DOCUMENTS -> Ui.NavIcon.DOC to p.ok
            FileFilter.Type.ARCHIVES -> Ui.NavIcon.ARCHIVE to p.muted
            else -> Ui.NavIcon.FILE to p.muted
        }
    }

    private fun entryRow(entry: WaEntry, p: Ui.Palette): LinearLayout {
        val (icon, tint) = iconFor(entry)
        val backedUp = !entry.dir && db.isDone(entry.uri.toString(), entry.size, entry.modified)
        return LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.pressable(act, Ui.shape(act, p.panel, p.line, 12), 12, (p.ink and 0x00FFFFFF) or 0x1A000000)
            setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10))
            layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = act.dp(8) }

            val iconBox = LinearLayout(act).apply {
                gravity = Gravity.CENTER
                background = Ui.shape(act, p.bg, null, 10)
                layoutParams = LayoutParams(act.dp(38), act.dp(38)).apply { marginEnd = act.dp(12) }
                addView(Ui.iconView(act, icon, 19, tint))
            }
            val textCol = LinearLayout(act).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
                addView(TextView(act).apply {
                    text = entry.name
                    textSize = 15f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextColor(p.ink)
                })
                val sub = if (entry.dir) {
                    "Folder"
                } else {
                    val sz = Formatter.formatShortFileSize(act, entry.size)
                    val dt = if (entry.modified > 0) " · " + DateFormat.getDateInstance(DateFormat.SHORT).format(Date(entry.modified)) else ""
                    sz + dt
                }
                addView(TextView(act).apply {
                    text = sub
                    textSize = 12.5f
                    setTextColor(p.muted)
                })
            }
            addView(iconBox)
            addView(textCol)
            if (backedUp) {
                addView(TextView(act).apply {
                    text = "Backed up"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(p.ok)
                    setPadding(act.dp(8), act.dp(4), act.dp(4), act.dp(4))
                })
            }
            setOnClickListener {
                if (entry.dir) openSubfolder(entry) else showFileActions(entry, backedUp)
            }
        }
    }

    private fun showFileActions(entry: WaEntry, backedUp: Boolean) {
        val online = !prefs.localMode && prefs.serverUrl.isNotEmpty()
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add("Open file" to { openLocalFile(entry) })
        if (online) {
            actions.add((if (backedUp) "Verify / re-upload to Stash" else "Upload to Stash") to { uploadSingleFile(entry) })
        }
        actions.add("Details" to { showDetails(entry, backedUp) })

        val d = AlertDialog.Builder(act)
            .setTitle(entry.name)
            .setItems(Array(actions.size) { actions[it].first }) { _, which -> actions[which].second() }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun openLocalFile(entry: WaEntry) {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(entry.uri, entry.mime.ifEmpty { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            act.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(act, "No app installed to open this file type", Toast.LENGTH_LONG).show()
        }
    }

    private fun showDetails(entry: WaEntry, backedUp: Boolean) {
        val mod = if (entry.modified > 0) DateFormat.getDateTimeInstance().format(Date(entry.modified)) else "Unknown"
        val msg = buildString {
            append("Size: ").append(Formatter.formatShortFileSize(act, entry.size)).append(" (").append(entry.size).append(" bytes)\n")
            append("Type: ").append(entry.mime.ifEmpty { "application/octet-stream" }).append('\n')
            append("Modified: ").append(mod).append('\n')
            append("Backup status: ").append(if (backedUp) "Recorded in backup database" else "Local only")
        }
        val d = AlertDialog.Builder(act)
            .setTitle(entry.name)
            .setMessage(msg)
            .setPositiveButton("Open") { _, _ -> openLocalFile(entry) }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun uploadSingleFile(entry: WaEntry) {
        val base = prefs.serverUrl
        if (base.isEmpty() || prefs.localMode) {
            Toast.makeText(act, "Switch to Online mode to upload", Toast.LENGTH_LONG).show()
            return
        }
        val cookie = CookieManager.getInstance().getCookie("$base/")
        Toast.makeText(act, "Uploading ${entry.name}…", Toast.LENGTH_SHORT).show()
        exec.execute {
            val outcome = try {
                val sess = StashApi.session(base)
                if (sess.maxBytes > 0 && entry.size > sess.maxBytes) {
                    "Too big for server limit (${sess.maxBytes / 1048576} MB)"
                } else {
                    val md = MessageDigest.getInstance("SHA-256")
                    var bytes = 0L
                    val buf = ByteArray(64 * 1024)
                    val stream = act.contentResolver.openInputStream(entry.uri)
                        ?: throw SourceException("Could not open file")
                    stream.use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                            bytes += n
                        }
                    }
                    val sha = md.digest().joinToString("") { "%02x".format(it) }
                    val key = prefs.apiKey
                    if (StashApi.exists(base, key, sha, cookie)) {
                        db.mark(entry.uri.toString(), entry.size, entry.modified, sha, "present")
                        "Already in Stash (matched by hash)"
                    } else {
                        val mime = entry.mime.ifEmpty { "application/octet-stream" }
                        StashApi.upload(
                            base = base,
                            key = key,
                            name = entry.name,
                            mime = mime,
                            length = bytes,
                            sha256 = sha,
                            open = { act.contentResolver.openInputStream(entry.uri) ?: throw SourceException("Could not open file") },
                            onProgress = {},
                            cancelled = { false },
                            cookie = cookie,
                        )
                        try {
                            Thumbs.make(act, entry.uri, mime)?.let { StashApi.putThumb(base, key, sha, it, cookie) }
                        } catch (_: Exception) {
                        }
                        db.mark(entry.uri.toString(), entry.size, entry.modified, sha, "uploaded")
                        "Uploaded ${entry.name}"
                    }
                }
            } catch (e: StashApi.ApiException) {
                if (e.status == 401) "Please log in on the Stash tab first" else "Upload failed: ${e.message}"
            } catch (e: Exception) {
                "Upload failed: ${e.message}"
            }
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                Toast.makeText(act, outcome, Toast.LENGTH_LONG).show()
                render()
                onUploadDone()
            }
        }
    }
}
