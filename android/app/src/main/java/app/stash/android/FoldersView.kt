// Path: android/app/src/main/java/app/stash/android/FoldersView.kt
package app.stash.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
 * lets you navigate subfolders, search and filter (same type chips, extension and sort as the Stash section), open files locally, see backup status ([BackupDb]), and upload a file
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
    private var sortKey = "az"      // same keys as the website's sort menu: new old az za big small
    private var kindFilter = "all"   // same file types as the website's chips
    private var extFilter = ""       // one extension, "" = any
    private var lastTotal = 0                                  // what the current folder holds, for the Sort & filter menu
    private var lastKindCounts: Map<String, Int> = emptyMap()
    private var lastExts: List<Pair<String, Int>> = emptyList()
    private var query = ""
    private var loading = false
    private var loadToken = 0
    private var loadError = ""

    private val modeSlot = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val backBtn = Ui.iconView(act, Ui.NavIcon.BACK, 20, Ui.pal(act).ink)
    private val titleView = Ui.title(act, "Folders")
    private val pathText = Ui.muted(act, "Phone folders")
    /** Sort & filter: a square icon button (sliders), same 44 dp height as the search box and the Add button. */
    private val sortBtn = LinearLayout(act).apply {
        val p = Ui.pal(act)
        gravity = Gravity.CENTER
        background = Ui.pressable(act, Ui.shape(act, p.panel, p.line, 10), 10, (p.ink and 0x00FFFFFF) or 0x22000000)
        contentDescription = "Sort and filter"
        addView(Ui.iconView(act, Ui.NavIcon.SLIDERS, 20, p.ink))
        setOnClickListener { filterMenu() }
    }
    private val chipRow = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val chipScroll = HorizontalScrollView(act).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        setPadding(0, 0, 0, act.dp(8))
        addView(chipRow)
    }

    private val CHIP_H = act.dp(34)

    /** One strip of background colour that fades to nothing, drawn over the end of the chip row (like the website's mask). */
    private fun fadeStrip(fromLeft: Boolean): View {
        val bg = Ui.pal(act).bg
        val clear = bg and 0x00FFFFFF
        return View(act).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                if (fromLeft) intArrayOf(bg, clear) else intArrayOf(clear, bg),
            )
            alpha = 0f
            // A fixed height, the same as a chip's. NOT match_parent: in a wrap_content box that made the box as tall as the
            // whole screen and squeezed the file list below it down to nothing.
            layoutParams = FrameLayout.LayoutParams(act.dp(28), CHIP_H, if (fromLeft) Gravity.START else Gravity.END)
        }
    }
    private val fadeL = fadeStrip(true)
    private val fadeR = fadeStrip(false)

    /**
     * The chip row sits exactly where the list below does (16 dp in from each screen edge) and is clipped there, so the
     * fade is at those edges and not at the screen edge. Each strip shows only on the side that has more chips, and
     * grows smoothly as you scroll away from the end.
     */
    private val chipBox = FrameLayout(act).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = act.dp(16)
            marginEnd = act.dp(16)
        }
        visibility = View.GONE
        addView(chipScroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(fadeL)
        addView(fadeR)
    }

    private fun updateChipFade() {
        val f = act.dp(28).toFloat()
        val max = (chipRow.width - chipScroll.width).coerceAtLeast(0).toFloat()
        val x = chipScroll.scrollX.toFloat()
        fadeL.alpha = (x / f).coerceIn(0f, 1f)
        fadeR.alpha = ((max - x) / f).coerceIn(0f, 1f)
    }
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

        searchField = Ui.field(act, "Search folders/files").apply {
            setSingleLine(true)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            layoutParams = LayoutParams(0, act.dp(44), 1f).apply { marginEnd = act.dp(8) } // same height as the buttons next to it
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
            // No end margin: the search box already leaves 8 dp, so this button's right edge lines up with the list's (16 dp), like Add.
            addView(sortBtn.apply { layoutParams = LayoutParams(act.dp(44), act.dp(44)) })
            addView(addBtn.apply { layoutParams = LayoutParams(WRAP_CONTENT, act.dp(44)) })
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
        chipScroll.setOnScrollChangeListener { _, _, _, _, _ -> updateChipFade() }
        chipScroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateChipFade() }
        chipRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateChipFade() } // chips rebuilt or resized
        addView(chipBox)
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
        resetFilters()
        if (stack.isEmpty()) {
            entries = emptyList()
            loadError = ""
            render(true)
        } else {
            loadCurrent()
        }
        return true
    }

    fun destroy() {
        exec.shutdownNow()
    }

    /** Back to "no search, no type, no extension" (sort stays): a new folder starts clean. */
    private fun resetFilters() {
        query = ""
        searchField.setText("")
        kindFilter = "all"
        extFilter = ""
    }

    /** File types, named and grouped like the website's chips (index.html EXT / kindOf). */
    private object Kinds {
        val ORDER = listOf(
            "image" to "Images", "video" to "Video", "audio" to "Audio", "doc" to "Documents",
            "data" to "Data", "code" to "Code", "archive" to "Archives", "other" to "Other",
        )
        private val BY_EXT: Map<String, String> = buildMap {
            fun add(kind: String, list: String) = list.split(' ').forEach { put(it, kind) }
            add("image", "png jpg jpeg gif webp svg bmp ico avif heic tif tiff")
            add("video", "mp4 mkv mov avi webm m4v wmv flv")
            add("audio", "mp3 wav flac ogg m4a aac opus wma")
            add("doc", "pdf doc docx odt rtf txt md ppt pptx odp epub pages key")
            add("data", "json csv tsv xml yaml yml sql db sqlite sqlite3 parquet ndjson xls xlsx ods ini toml log")
            add("archive", "zip tar gz tgz bz2 xz 7z rar zst iso")
            add("code", "py js ts jsx tsx html css sh c h cpp go rs java kt rb php lua swift")
        }

        fun of(name: String, mime: String): String = when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            else -> BY_EXT[FileFilter.extension(name)] ?: "other"
        }
    }

    private val sorts = listOf(
        "new" to "Newest first", "old" to "Oldest first", "az" to "Name A\u2013Z",
        "za" to "Name Z\u2013A", "big" to "Largest first", "small" to "Smallest first",
    )

    /** Folders always first, then the chosen sort. */
    private fun comparator(): Comparator<WaEntry> {
        val byName = compareBy<WaEntry> { it.name.lowercase() }
        val body: Comparator<WaEntry> = when (sortKey) {
            "new" -> compareByDescending<WaEntry> { it.modified }.then(byName)
            "old" -> compareBy<WaEntry> { it.modified }.then(byName)
            "za" -> byName.reversed()
            "big" -> compareByDescending<WaEntry> { it.size }.then(byName)
            "small" -> compareBy<WaEntry> { it.size }.then(byName)
            else -> byName
        }
        return compareByDescending<WaEntry> { it.dir }.then(body)
    }

    /** The website's view menu without Grid, List and Show: one row each for Sort, Type and Extension, each showing the current choice. */
    private fun filterMenu() {
        val kindName = Kinds.ORDER.firstOrNull { it.first == kindFilter }?.second ?: "All"
        val rows = ArrayList<Pair<String, () -> Unit>>()
        rows.add("Sort: ${sorts.firstOrNull { it.first == sortKey }?.second ?: "Name A\u2013Z"}" to { sortDialog() })
        if (lastTotal > 0) rows.add("Type: $kindName" to { typeDialog() })
        if (lastExts.isNotEmpty()) rows.add("Extension: ${if (extFilter.isEmpty()) "Any" else ".$extFilter"}" to { extDialog(lastExts) })
        val d = AlertDialog.Builder(act)
            .setTitle("Sort & filter")
            .setItems(Array(rows.size) { rows[it].first }) { _, which -> rows[which].second() }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun typeDialog() {
        val kinds = Kinds.ORDER.filter { (lastKindCounts[it.first] ?: 0) > 0 }
        val labels = arrayOf("All ($lastTotal)") + kinds.map { "${it.second} (${lastKindCounts[it.first]})" }
        val d = AlertDialog.Builder(act)
            .setTitle("Type")
            .setSingleChoiceItems(labels, kinds.indexOfFirst { it.first == kindFilter } + 1) { dlg, which ->
                kindFilter = if (which == 0) "all" else kinds[which - 1].first
                dlg.dismiss()
                render()
            }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun sortDialog() {
        val d = AlertDialog.Builder(act)
            .setTitle("Sort")
            .setSingleChoiceItems(
                Array(sorts.size) { sorts[it].second },
                sorts.indexOfFirst { it.first == sortKey }.coerceAtLeast(0),
            ) { dlg, which ->
                sortKey = sorts[which].first
                dlg.dismiss()
                render()
            }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    private fun extDialog(exts: List<Pair<String, Int>>) {
        val shown = exts.take(20)
        val labels = arrayOf("Any extension") + shown.map { ".${it.first} (${it.second})" }
        val d = AlertDialog.Builder(act)
            .setTitle("Extension")
            .setSingleChoiceItems(labels, shown.indexOfFirst { it.first == extFilter } + 1) { dlg, which ->
                extFilter = if (which == 0) "" else shown[which - 1].first
                dlg.dismiss()
                render()
            }
            .setNegativeButton("Close", null)
            .show()
        Ui.styleDialog(d)
    }

    /** The type chips, like the website's: All plus the types present (with counts); a chosen extension shows first, tap to clear. */
    private fun renderChips(p: Ui.Palette, total: Int, counts: Map<String, Int>, exts: List<Pair<String, Int>>) {
        chipRow.removeAllViews()
        if (total == 0) {
            chipBox.visibility = View.GONE
            return
        }
        chipBox.visibility = View.VISIBLE
        fun chip(label: String, on: Boolean, onClick: () -> Unit) {
            chipRow.addView(TextView(act).apply {
                text = label
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTextColor(if (on) p.accent else p.ink)
                if (on) setTypeface(null, Typeface.BOLD)
                setPadding(act.dp(14), act.dp(7), act.dp(14), act.dp(7))
                background = Ui.pressable(
                    act, Ui.shape(act, if (on) p.accentSoft else p.panel, if (on) p.accent else p.line, 99), 99,
                    (p.ink and 0x00FFFFFF) or 0x1A000000,
                )
                layoutParams = LayoutParams(WRAP_CONTENT, CHIP_H).apply { marginEnd = act.dp(6) }
                setOnClickListener { onClick() }
            })
        }
        if (extFilter.isNotEmpty()) chip(".$extFilter  \u2715", true) { extFilter = ""; render() }
        chip("All  $total", kindFilter == "all") { kindFilter = "all"; render() }
        for ((k, label) in Kinds.ORDER) {
            val n = counts[k] ?: 0
            if (n > 0) chip("$label  $n", kindFilter == k) { kindFilter = k; render() }
        }
        if (extFilter.isEmpty() && exts.isNotEmpty()) chip("Extension\u2026", false) { extDialog(exts) }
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
        resetFilters()
        loadCurrent()
    }

    private fun openSubfolder(entry: WaEntry) {
        val top = stack.lastOrNull() ?: return
        stack.add(Crumb(top.tree, entry.id, entry.name))
        resetFilters()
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
                render(true)
            }
        }
    }

    /** [animate] = the folder's content just arrived (opened, loaded, went back): fade it in. Search/filter changes stay instant. */
    private fun render(animate: Boolean = false) {
        listContainer.animate().cancel()
        listContainer.alpha = 1f
        listContainer.translationY = 0f
        chipBox.animate().cancel()
        chipBox.alpha = 1f
        chipBox.translationY = 0f
        renderBody()
        if (animate && !loading) {
            Ui.fadeIn(listContainer)
            if (chipBox.visibility == View.VISIBLE) Ui.fadeIn(chipBox)
        }
    }

    private fun renderBody() {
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
        chipBox.visibility = View.GONE // shown again below once the folder's files are known
        lastTotal = 0
        lastKindCounts = emptyMap()
        lastExts = emptyList()

        listContainer.removeAllViews()

        if (stack.isEmpty()) {
            renderRoot(p)
            return
        }

        if (loading) {
            val loader = Ui.card(act, Ui.muted(act, "Loading folder contents…"), Ui.busyBar(act))
            listContainer.addView(loader)
            Ui.fadeIn(loader, delayMs = 150L) // a fast folder never shows it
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
        val visible = entries.filter { !it.name.startsWith(".") }
        val files = visible.filter { !it.dir }
        val kindCounts = HashMap<String, Int>()
        for (f in files) kindCounts.merge(Kinds.of(f.name, f.mime), 1, Int::plus)
        if (kindFilter != "all" && (kindCounts[kindFilter] ?: 0) == 0) kindFilter = "all"
        val ofKind = if (kindFilter == "all") files else files.filter { Kinds.of(it.name, it.mime) == kindFilter }
        val extCounts = ofKind.map { FileFilter.extension(it.name) }.filter { it.isNotEmpty() }
            .groupingBy { it }.eachCount().toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        if (extFilter.isNotEmpty() && extCounts.none { it.first == extFilter }) extFilter = ""
        lastTotal = files.size
        lastKindCounts = kindCounts
        lastExts = extCounts
        renderChips(p, files.size, kindCounts, extCounts)

        // a type or extension only matches files, so folders hide while one is chosen; the search text matches both
        val typed = kindFilter != "all" || extFilter.isNotEmpty()
        val filtered = visible
            .filter { e ->
                (q.isEmpty() || e.name.lowercase().contains(q)) &&
                    (!typed || (!e.dir &&
                        (kindFilter == "all" || Kinds.of(e.name, e.mime) == kindFilter) &&
                        (extFilter.isEmpty() || FileFilter.extension(e.name) == extFilter)))
            }
            .sortedWith(comparator())

        if (filtered.isEmpty()) {
            listContainer.addView(
                Ui.card(
                    act,
                    Ui.muted(
                        act,
                        when {
                            q.isNotEmpty() -> "No files or folders match \"$query\"."
                            typed -> "No files of that type here."
                            else -> "This folder is empty."
                        },
                    ),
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
