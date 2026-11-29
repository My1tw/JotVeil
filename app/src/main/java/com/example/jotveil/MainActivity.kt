package com.example.jotveil

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.LruCache
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.io.File
import java.nio.ByteBuffer
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

class MainActivity : AppCompatActivity() {
    private lateinit var root: LinearLayout
    private lateinit var progress: FrameLayout
    private lateinit var store: NoteStore
    private var notes = emptyList<Note>()
    private var categories = emptyList<Category>()
    private var filter: String? = null
    private var folderScroll = 0
    private var folderBar: HorizontalScrollView? = null
    private val selectedNotes = mutableSetOf<String>()
    private var notesHome: NotesHome? = null
    private var searching = false
    private var searchEditorJump: (() -> Unit)? = null
    private val interfacePreferences by lazy { getSharedPreferences("interface", MODE_PRIVATE) }
    private val automaticSave get() = interfacePreferences.getBoolean("automaticSave", false)
    private val pendingSave = Runnable { saveAutomatically() }
    private var leavingEditor = false
    private var editedLabel: TextView? = null

    override fun onPause() {
        if (automaticSave && draft != null && !leavingEditor && bodyField != null) {
            root.removeCallbacks(pendingSave)
            saveAutomatically()
        }
        super.onPause()
    }

    private var sortByModified = false
    private var settingsOpen = false
    private var managingFolders = false
    private val selectedFolders = mutableSetOf<String>()
    private var folderList: ScrollView? = null
    private val thumbnails = LruCache<Pair<String, Attachment>, Bitmap>(48)
    private val editorPreviews = object : LruCache<EditorImage, Bitmap>(24 * 1024) {
        override fun sizeOf(key: EditorImage, value: Bitmap) = (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
    private lateinit var editorState: EditorState
    private var draft: Draft?
        get() = editorState.draft
        set(value) { editorState.draft = value }
    private var titleField: EditText? = null
    private var bodyField: EditText? = null
    private var exportPassword: CharArray?
        get() = editorState.exportPassword
        set(value) { editorState.exportPassword = value }
    private var busy = false

    internal class EditorState : ViewModel() {
        var draft: Draft? = null
        var searchQuery = ""
        var exportPassword: CharArray? = null

        override fun onCleared() {
            exportPassword?.fill('\u0000')
        }
    }

    internal data class EditStep(val title: String, val body: EditorBody, val inTitle: Boolean, val start: Int, val end: Int)

    internal class Draft(val original: Note, val isNew: Boolean = false) {
        // These snapshots are accessed only on the serial database worker.
        var storedNote: Note? = original.takeUnless { isNew }
        var storedBody = EditorBody.fromNote(original)
        val undo = ArrayDeque<EditStep>()
        val redo = ArrayDeque<EditStep>()
        val sessionImages = original.images.toMutableSet()
        var title = original.title
        private val originalBody = EditorBody.fromNote(original)
        var body = originalBody
        var selectionStart = -1
        var selectionEnd = selectionStart
        var pendingPhotos = emptyList<Uri>()

        fun changed(title: String = this.title, body: EditorBody = this.body) =
            title != original.title || body != originalBody
    }

    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { uris ->
        insertPhotos(uris)
    }

    private val createZip = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val password = exportPassword
        exportPassword = null
        when {
            uri == null -> password?.fill('\u0000')
            password == null -> askPassword(true) { export(uri, it) }
            else -> export(uri, password)
        }
    }

    private val openZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) askPassword(false) { restore(uri, it) }
    }

    override fun attachBaseContext(base: android.content.Context) {
        val scale = base.getSharedPreferences("interface", MODE_PRIVATE).getFloat("fontScale", 1f)
        val context = if (scale == 1f) base else base.createConfigurationContext(
            android.content.res.Configuration().apply {
                fontScale = base.resources.configuration.fontScale * scale
            }
        )
        super.attachBaseContext(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = NoteStore(applicationContext)
        editorState = ViewModelProvider(this)[EditorState::class.java]
        searching = savedInstanceState?.getBoolean("searching") ?: false
        sortByModified = interfacePreferences.getBoolean("sortByModified", false)
        filter = savedInstanceState?.getString("filter")
        folderScroll = savedInstanceState?.getInt("folderScroll") ?: 0
        settingsOpen = savedInstanceState?.getBoolean("settingsOpen") ?: false
        managingFolders = savedInstanceState?.getBoolean("managingFolders") ?: false
        selectedFolders.addAll(savedInstanceState?.getStringArrayList("selectedFolders").orEmpty())
        selectedNotes.addAll(savedInstanceState?.getStringArrayList("selectedNotes").orEmpty())
        val shell = FrameLayout(this)
        root = column()
        shell.addView(root, FrameLayout.LayoutParams(-1, -1))
        progress = FrameLayout(this).apply {
            setBackgroundColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface))
            isClickable = true
            isFocusable = true
            addView(ProgressBar(this@MainActivity), FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
            visibility = View.GONE
        }
        shell.addView(progress, FrameLayout.LayoutParams(-1, -1))
        setContentView(shell)
        ViewCompat.setOnApplyWindowInsetsListener(shell) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) return
                when {
                    draft != null -> leaveEditor()
                    settingsOpen -> showHome()
                    searching -> closeSearch()
                    managingFolders -> leaveFolderManagement()
                    selectedNotes.isNotEmpty() -> clearNoteSelection()
                    else -> finish()
                }
            }
        })
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        captureDraft()
        outState.putString("filter", filter)
        outState.putBoolean("searching", searching)
        outState.putInt("folderScroll", folderBar?.scrollX ?: folderScroll)
        outState.putBoolean("settingsOpen", settingsOpen)
        outState.putBoolean("managingFolders", managingFolders)
        outState.putStringArrayList("selectedFolders", ArrayList(selectedFolders))
        outState.putStringArrayList("selectedNotes", ArrayList(selectedNotes))
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        captureDraft()
        worker.execute { imageWorker.execute { store.close() } }
        super.onDestroy()
    }

    private fun load() {
        runWork("无法读取本机笔记") {
            if (!imagesReconciled) {
                store.reconcileImages()
                imagesReconciled = true
            }
            store.categories() to store.notes()
        }.then { (groups, all) ->
            notes = all
            categories = groups
            when {
                draft != null -> showEditor()
                settingsOpen -> showSettings()
                searching -> showSearch()
                managingFolders -> showFolderManagement()
                else -> showHome()
            }
        }
    }

    private fun showHome() {
        settingsOpen = false
        searchEditorJump = null
        folderList = null
        folderScroll = folderBar?.scrollX ?: folderScroll
        titleField = null
        bodyField = null
        root.removeAllViews()
        val home = NotesHome()
        notesHome = home
        home.updateNotes()
    }

    private fun homeHeader(): LinearLayout {
        val header = row()
        header.setPadding(dp(4), dp(4), 0, dp(8))
        header.addView(label("JotVeil", 31, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(iconButton(R.drawable.ic_note_search, "搜索") {
            searching = true
            showSearch(focusInput = true)
        })
        header.addView(iconButton(R.drawable.ic_note_folder, "管理文件夹") {
            managingFolders = true
            showFolderManagement()
        })
        val more = iconButton(R.drawable.ic_note_more, "更多") {}
        more.setOnClickListener { showHomeMenu(more) }
        header.addView(more)
        return header
    }

    private fun showHomeMenu(anchor: View) {
        val content = column().apply { setPadding(dp(6), dp(6), dp(6), dp(6)) }
        val popup = PopupWindow(content, dp(220), -2, true).apply {
            setBackgroundDrawable(rounded(R.color.note_surface, 18, outline = true))
            elevation = dp(10).toFloat()
            isOutsideTouchable = true
        }
        fun menuItem(name: String, checked: Boolean? = null, action: () -> Unit) {
            content.addView(row().apply {
                minimumHeight = dp(44)
                setPadding(dp(12), dp(4), dp(10), dp(4))
                background = touchBackground(
                    if (checked == true) R.color.note_selection else R.color.note_surface, 12
                )
                contentDescription = name
                if (checked != null) ViewCompat.setStateDescription(this, if (checked) "已选中" else "未选中")
                addView(label(name, 15, checked == true), LinearLayout.LayoutParams(0, -2, 1f))
                if (checked == true) addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_note_save)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.note_action))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                setOnClickListener {
                    popup.dismiss()
                    action()
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        menuItem("设置") { showSettings() }
        menuItem("备份与恢复") { showBackup() }
        content.addView(View(this).apply { setBackgroundColor(getColor(R.color.note_line)) },
            LinearLayout.LayoutParams(-1, dp(1)).apply {
                setMargins(dp(10), dp(5), dp(10), dp(5))
            })
        menuItem("按创建时间排序", !sortByModified) { selectSortOrder(false) }
        menuItem("按修改时间排序", sortByModified) { selectSortOrder(true) }
        popup.showAsDropDown(anchor, 0, dp(4), Gravity.END)
    }

    private fun showSettings() {
        settingsOpen = true
        notesHome = null
        folderScroll = folderBar?.scrollX ?: folderScroll
        folderBar = null
        root.removeAllViews()
        root.addView(row().apply {
            addView(iconButton(R.drawable.ic_note_back, "返回") { showHome() })
            addView(label("设置", 22, true))
        })
        val content = column().apply { setPadding(dp(8), dp(16), dp(8), dp(12)) }
        root.addView(ScrollView(this).apply { addView(content) })
        content.addView(label("保存方式", 14, true).apply {
            setPadding(dp(12), 0, 0, dp(10))
            setTextColor(getColor(R.color.note_muted))
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val group = android.widget.RadioGroup(this).apply {
            background = rounded(R.color.note_surface, 16)
            clipToOutline = true
        }
        content.addView(group)
        fun option(title: String, detail: String, automatic: Boolean) {
            val text = android.text.SpannableString("$title\n$detail").apply {
                setSpan(android.text.style.RelativeSizeSpan(0.82f), title.length + 1, length, 0)
                setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.note_muted)), title.length + 1, length, 0)
            }
            group.addView(android.widget.RadioButton(this).apply {
                id = View.generateViewId()
                tag = automatic
                this.text = text
                textSize = 16f
                setTextColor(getColor(R.color.note_ink))
                setPadding(dp(12), dp(15), dp(12), dp(15))
                isChecked = automaticSave == automatic
            }, android.widget.RadioGroup.LayoutParams(-1, -2))
        }
        group.setPadding(dp(14), dp(2), dp(8), dp(2))
        option("手动保存", "点击编辑页右上角的勾号保存", false)
        group.addView(View(this).apply { setBackgroundColor(getColor(R.color.note_line)) },
            android.widget.RadioGroup.LayoutParams(-1, dp(1)).apply { marginStart = dp(44); marginEnd = dp(10) })
        option("即时保存", "输入后自动保存，返回时也会保存", true)
        group.setOnCheckedChangeListener { _, id ->
            val choice = group.findViewById<View>(id)?.tag as? Boolean ?: return@setOnCheckedChangeListener
            interfacePreferences.edit().putBoolean("automaticSave", choice).apply()
        }
        content.addView(label("字体大小", 14, true).apply {
            setPadding(dp(12), dp(22), 0, dp(10))
            setTextColor(getColor(R.color.note_muted))
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val sizes = android.widget.RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(R.color.note_surface, 16)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val currentScale = interfacePreferences.getFloat("fontScale", 1f)
        for ((name, scale) in listOf("小" to 0.88f, "中" to 1f, "大" to 1.15f)) {
            sizes.addView(android.widget.RadioButton(this).apply {
                id = View.generateViewId()
                tag = scale
                text = name
                textSize = 16f
                minimumHeight = dp(48)
                setTextColor(getColor(R.color.note_ink))
                isChecked = currentScale == scale
            }, android.widget.RadioGroup.LayoutParams(0, -2, 1f))
        }
        sizes.setOnCheckedChangeListener { _, id ->
            val scale = sizes.findViewById<View>(id)?.tag as? Float ?: return@setOnCheckedChangeListener
            if (scale != currentScale) {
                interfacePreferences.edit().putFloat("fontScale", scale).apply()
                recreate()
            }
        }
        content.addView(sizes)
    }

    private fun selectSortOrder(byModified: Boolean) {
        if (sortByModified == byModified) return
        sortByModified = byModified
        interfacePreferences.edit().putBoolean("sortByModified", byModified).apply()
        notesHome?.updateNotes()
    }

    private fun noteSortOrder(): Comparator<Note> =
        compareByDescending<Note> { it.pinnedAt != 0L }
            .thenByDescending { if (sortByModified) it.updated else it.created }
            .thenByDescending { it.created }
            .thenBy { it.id }

    private fun showSearch(focusInput: Boolean = false) {
        searchEditorJump = null
        folderScroll = folderBar?.scrollX ?: folderScroll
        folderBar = null
        notesHome = null
        titleField = null
        bodyField = null
        selectedNotes.clear()
        root.removeAllViews()

        val field = input("搜索标题或正文", MAX_BODY, editorState.searchQuery).apply {
            styleEditorField(16)
            imeOptions = (imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION.inv()) or
                android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val searchBox = row().apply {
            background = rounded(R.color.note_surface, 20, outline = true)
            minimumHeight = dp(48)
            setPadding(dp(13), 0, dp(13), 0)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_note_search)
                imageTintList = ColorStateList.valueOf(getColor(R.color.note_muted))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(9) })
            addView(field, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(row().apply {
            addView(iconButton(R.drawable.ic_note_back, "退出搜索") { closeSearch() })
            addView(searchBox, LinearLayout.LayoutParams(0, -2, 1f))
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val adapter = NoteAdapter(allowSelection = false)
        val empty = label("", 16).apply { setTextColor(getColor(R.color.note_muted)) }
        root.addView(FrameLayout(this).apply {
            addView(RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context)
                this.adapter = adapter
                itemAnimator = null
            }, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }, LinearLayout.LayoutParams(-1, 0, 1f))

        fun updateResults(value: String) {
            editorState.searchQuery = value
            val query = value.trim()
            val order = noteSortOrder()
            val matches = if (query.isEmpty()) emptyList() else notes.mapNotNull { note ->
                val relevance = when {
                    note.title.equals(query, ignoreCase = true) -> 3
                    note.title.contains(query, ignoreCase = true) -> 2
                    note.body.contains(query, ignoreCase = true) -> 1
                    else -> return@mapNotNull null
                }
                note to relevance
            }.sortedWith(compareByDescending<Pair<Note, Int>> { it.second }
                .thenComparator { a, b -> order.compare(a.first, b.first) })
                .map { it.first }
            empty.text = if (query.isEmpty()) "输入文字搜索笔记" else "没有找到匹配的笔记"
            empty.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
            adapter.submitList(matches.map { NoteRow(it, query) })
        }
        updateResults(field.text.toString())
        field.doAfterTextChanged { updateResults(it?.toString().orEmpty()) }
        field.setOnEditorActionListener { _, _, _ ->
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0)
            true
        }
        if (focusInput) {
            field.requestFocus()
            field.setSelection(field.length())
            field.post { getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            root.isFocusableInTouchMode = true
            root.requestFocus()
        }
    }

    private fun closeSearch() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
        searching = false
        editorState.searchQuery = ""
        showHome()
    }

    private fun showFolderTabs() {
        val tabs = row()
        val folders = listOf(null to "全部") + categories.map { it.id to it.name } +
            (UNCATEGORIZED to "未分类")
        folders.forEach { (id, name) ->
            val selected = filter == id
            val tab = label(name, 14, selected).apply {
                gravity = Gravity.CENTER
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(132)
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(getColor(if (selected) R.color.note_ink else R.color.note_muted))
                background = touchBackground(
                    if (selected) R.color.note_selection else R.color.note_surface, 9, !selected
                )
                isSelected = selected
                setOnClickListener {
                    if (!busy && filter != id) {
                        selectedNotes.clear()
                        filter = id
                        showHome()
                    }
                }
            }
            tabs.addView(tab, LinearLayout.LayoutParams(-2, dp(42)).apply { marginEnd = dp(6) })
        }
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        }
        folderBar = scroller
        root.addView(scroller, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        scroller.post { scroller.scrollTo(folderScroll, 0) }
    }

    private inner class NotesHome {
        private val header = homeHeader()
        private val count = label("", 22, true)
        private val selectionHeader = row().apply {
            setPadding(dp(4), dp(4), 0, dp(8))
            addView(iconButton(R.drawable.ic_note_back, "退出笔记多选") { clearNoteSelection() })
            addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        }
        private val noteAdapter = NoteAdapter()
        private val list = RecyclerView(this@MainActivity).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = noteAdapter
            itemAnimator = DefaultItemAnimator().apply {
                supportsChangeAnimations = false
                moveDuration = 220
                removeDuration = 150
                addDuration = 150
            }
            setPadding(0, 0, 0, dp(84))
            clipToPadding = false
        }
        private val empty = label(if (filter == null) "还没有笔记" else "这个文件夹还没有笔记", 16).apply {
            visibility = View.GONE
            setTextColor(getColor(R.color.note_muted))
        }
        private val add = FloatingActionButton(this@MainActivity).apply {
            setImageResource(R.drawable.ic_note_add)
            imageTintList = ColorStateList.valueOf(getColor(R.color.note_accent_ink))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.note_accent))
            contentDescription = "新建笔记"
            setOnClickListener {
                if (busy) return@setOnClickListener
                val id = newId()
                edit(Note(id, id, category = filter?.takeIf { it != UNCATEGORIZED }))
            }
        }
        private val pin = noteAction(R.drawable.ic_note_pin, "置顶") {
            val ids = selectedNotes.toSet()
            applyNoteAction("置顶失败") { store.pinNotes(ids, true) }
        }
        private val unpin = noteAction(R.drawable.ic_note_unpin, "取消置顶") {
            val ids = selectedNotes.toSet()
            applyNoteAction("取消置顶失败") { store.pinNotes(ids, false) }
        }
        private val actions = row().apply {
            background = panel()
            addView(pin)
            addView(unpin)
            addView(noteAction(R.drawable.ic_note_folder, "移动") { moveSelectedNotes() })
            addView(noteAction(R.drawable.ic_note_delete, "删除") { deleteSelectedNotes() })
        }

        init {
            root.addView(FrameLayout(this@MainActivity).apply {
                addView(header, FrameLayout.LayoutParams(-1, -2))
                addView(selectionHeader, FrameLayout.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(-1, -2))
            showFolderTabs()
            val notebook = FrameLayout(this@MainActivity)
            root.addView(notebook, LinearLayout.LayoutParams(-1, 0, 1f))
            notebook.addView(list, FrameLayout.LayoutParams(-1, -1))
            notebook.addView(empty, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            notebook.addView(add, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(16)
                marginEnd = dp(6)
            })
            notebook.addView(actions, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                bottomMargin = dp(8)
            })
        }

        fun updateNotes() {
            val visible = notes.filter { filter == null || it.category.orEmpty() == filter }
                .sortedWith(noteSortOrder())
            if (selectedNotes.isNotEmpty()) {
                selectedNotes.retainAll(visible.map { it.id }.toSet())
            }
            updateSelection()
            if (visible.isNotEmpty()) {
                empty.animate().cancel()
                empty.visibility = View.GONE
            }
            val hadNotes = noteAdapter.currentList.isNotEmpty()
            noteAdapter.submitList(visible.map { NoteRow(it) }) {
                if (visible.isEmpty()) {
                    if (hadNotes) {
                        list.doOnPreDraw {
                            val animator = list.itemAnimator
                            if (animator == null) showEmpty() else animator.isRunning { showEmpty() }
                        }
                    } else {
                        showEmpty()
                    }
                }
            }
        }

        fun updateSelection() {
            val selecting = selectedNotes.isNotEmpty()
            count.text = "已选 ${selectedNotes.size} 条"
            header.visibility = if (selecting) View.INVISIBLE else View.VISIBLE
            selectionHeader.visibility = if (selecting) View.VISIBLE else View.INVISIBLE
            add.visibility = if (selecting) View.GONE else View.VISIBLE
            actions.visibility = if (selecting) View.VISIBLE else View.GONE
            if (selecting) {
                val selected = notes.filter { it.id in selectedNotes }
                pin.isEnabled = selected.any { it.pinnedAt == 0L }
                unpin.isEnabled = selected.any { it.pinnedAt != 0L }
                pin.alpha = if (pin.isEnabled) 1f else 0.55f
                unpin.alpha = if (unpin.isEnabled) 1f else 0.55f
            }
            for (index in 0 until list.childCount) {
                (list.getChildAt(index) as? NoteCard)?.bindSelection()
            }
        }

        private fun showEmpty() {
            if (notesHome !== this || noteAdapter.currentList.isNotEmpty() || empty.visibility == View.VISIBLE) return
            empty.alpha = 0f
            empty.visibility = View.VISIBLE
            empty.animate().alpha(1f).setDuration(150).start()
        }
    }

    private fun toggleNoteSelection(id: String) {
        if (!selectedNotes.add(id)) selectedNotes.remove(id)
        notesHome?.updateSelection()
    }

    private fun clearNoteSelection() {
        if (busy) return
        selectedNotes.clear()
        notesHome?.updateSelection()
    }

    private fun moveSelectedNotes() {
        val ids = selectedNotes.toSet()
        val selected = notes.filter { it.id in ids }
        val destinations = (listOf(null to "未分类") + categories.map { it.id to it.name })
            .filter { (id, _) -> selected.any { it.category != id } }
        if (destinations.isEmpty()) {
            message("请先创建一个文件夹")
            return
        }
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_JotVeil_NoteSheet)
        val content = column().apply {
            setPadding(dp(18), dp(10), dp(18), dp(12))
            ViewCompat.setAccessibilityPaneTitle(this, "移动到文件夹")
        }
        content.addView(View(this).apply {
            background = rounded(R.color.note_line, 2)
        }, LinearLayout.LayoutParams(dp(32), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })
        content.addView(row().apply {
            addView(column().apply {
                setPadding(dp(4), 0, 0, 0)
                addView(label("移动到文件夹", 21, true).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                })
                addView(label("已选 ${ids.size} 条笔记", 14).apply {
                    setTextColor(getColor(R.color.note_muted))
                    setPadding(0, dp(3), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(iconButton(R.drawable.ic_note_close, "关闭移动面板") { dialog.dismiss() })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        content.addView(NestedScrollView(this).apply {
            addView(column().apply {
                destinations.forEach { (id, name) ->
                    val icon = if (id == null) R.drawable.ic_note_inbox else R.drawable.ic_note_folder
                    addView(sheetOption(name, icon, description = "移动到$name") {
                        dialog.dismiss()
                        applyNoteAction("移动笔记失败") { store.moveNotes(ids, id) }
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
                }
            })
        }, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(content)
        dialog.behavior.maxHeight = windowManager.currentWindowMetrics.bounds.height() * 3 / 4
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
    }

    private fun sheetOption(
        name: String, icon: Int, detail: String? = null, description: String = name, action: () -> Unit
    ) = row().apply {
        background = touchBackground(R.color.note_surface, 15)
        minimumHeight = dp(56)
        setPadding(dp(10), dp(8), dp(14), dp(8))
        addView(ImageView(context).apply {
            background = rounded(R.color.note_selection, 10)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(getColor(R.color.note_action))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(12) })
        addView(column().apply {
            addView(label(name, 16, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (detail != null) addView(label(detail, 13).apply { setTextColor(getColor(R.color.note_muted)) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_note_next)
            imageTintList = ColorStateList.valueOf(getColor(R.color.note_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginStart = dp(8) })
        contentDescription = if (detail == null) description else "$description，$detail"
        setOnClickListener { action() }
    }

    private fun deleteSelectedNotes() {
        val ids = selectedNotes.toSet()
        confirm("删除 ${ids.size} 条笔记？", "笔记中的图片也会一起删除。", "删除") {
            applyNoteAction("删除笔记失败") { store.deleteNotes(ids) }
        }
    }

    private fun applyNoteAction(error: String, action: () -> Unit) {
        runWork(error, showOverlay = false) {
            action()
            store.notes()
        }.then { updated ->
            selectedNotes.clear()
            notes = updated
            notesHome?.updateNotes()
        }
    }

    private fun noteAction(icon: Int, name: String, action: () -> Unit) =
        column().apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            minimumHeight = dp(58)
            gravity = Gravity.CENTER
            contentDescription = name
            background = touchBackground(android.R.color.transparent, 14)
            val ink = getColor(R.color.note_ink)
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(ink)
            }, LinearLayout.LayoutParams(dp(21), dp(21)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(label(name, 12).apply {
                setTextColor(ink)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            setOnClickListener { if (!busy && isEnabled) action() }
        }

    private class NoteHolder(val card: NoteCard) : RecyclerView.ViewHolder(card)
    private data class NoteRow(val note: Note, val query: String? = null)

    private inner class NoteAdapter(private val allowSelection: Boolean = true) :
        ListAdapter<NoteRow, NoteHolder>(object : DiffUtil.ItemCallback<NoteRow>() {
        override fun areItemsTheSame(oldItem: NoteRow, newItem: NoteRow) = oldItem.note.id == newItem.note.id
        override fun areContentsTheSame(oldItem: NoteRow, newItem: NoteRow) = oldItem == newItem
    }) {
        private val dateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteHolder {
            val card = NoteCard()
            val holder = NoteHolder(card)
            card.setOnClickListener {
                val index = holder.bindingAdapterPosition
                if (busy || index == RecyclerView.NO_POSITION) return@setOnClickListener
                val note = getItem(index).note
                if (!allowSelection || selectedNotes.isEmpty()) {
                    if (!allowSelection) getSystemService(InputMethodManager::class.java)
                        .hideSoftInputFromWindow(card.windowToken, 0)
                    edit(note)
                } else toggleNoteSelection(note.id)
            }
            if (allowSelection) card.setOnLongClickListener {
                val index = holder.bindingAdapterPosition
                if (busy || index == RecyclerView.NO_POSITION) false else {
                    toggleNoteSelection(getItem(index).note.id)
                    true
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: NoteHolder, position: Int) {
            val row = getItem(position)
            holder.card.bind(row, dateFormat.format(Date(row.note.created)))
        }

        override fun onViewRecycled(holder: NoteHolder) {
            holder.card.cancelThumbnail()
            super.onViewRecycled(holder)
        }
    }

    private inner class NoteCard : LinearLayout(this@MainActivity) {
        private val title = previewLine(16, bold = true)
        private val summary = previewLine(13)
        private val timestamp = previewLine(11)
        private val pin = ImageView(context).apply {
            setImageResource(R.drawable.ic_note_pin)
            imageTintList = ColorStateList.valueOf(getColor(R.color.note_action))
            contentDescription = "已置顶"
        }
        private val thumbnail = ImageView(context)
        private val check = CheckBox(context).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            buttonTintList = ColorStateList.valueOf(getColor(R.color.note_action))
        }
        private val fill = panel()
        private var noteId: String? = null
        private var previewNote: NoteRow? = null
        private var imageKey: Pair<String, Attachment>? = null
        private var imageJob: Future<*>? = null

        init {
            val scale = interfacePreferences.getFloat("fontScale", 1f)
            val compact = scale < 1f
            val large = scale > 1f
            val vertical = dp(if (compact) 8 else if (large) 14 else 11)
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                bottomMargin = dp(if (compact) 6 else if (large) 11 else 8)
            }
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (compact) 76 else if (large) 102 else 88)
            setPadding(dp(16), vertical, dp(14), vertical)
            background = fill
            foreground = touchBackground(android.R.color.transparent, 18)
            clipToOutline = true
            addView(column().apply {
                addView(title)
                addView(summary)
                addView(row().apply {
                    addView(timestamp)
                    addView(pin, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(4) })
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (compact) 7 else if (large) 10 else 8) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(thumbnail.apply {
                background = rounded(R.color.note_selection, 10)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginStart = dp(12) })
            addView(check, LinearLayout.LayoutParams(dp(32), -2).apply { marginStart = dp(6) })
            title.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft) {
                    title.post { previewNote?.let(::bindPreview) }
                }
            }
        }

        fun bindSelection() {
            val selecting = selectedNotes.isNotEmpty()
            val selected = noteId in selectedNotes
            fill.setColor(getColor(if (selected) R.color.note_selection else R.color.note_surface))
            check.visibility = if (selecting) View.VISIBLE else View.GONE
            check.isChecked = selected
            ViewCompat.setStateDescription(this, if (!selecting) null else if (selected) "已选中" else "未选中")
        }

        private fun bindPreview(row: NoteRow) {
            val (note, query) = row
            val lines = note.body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.iterator()
            val firstLine = if (lines.hasNext()) lines.next() else ""
            var preview = firstLine
            val heading = if (note.title.isBlank() && firstLine.isNotEmpty()) {
                val width = title.width - title.totalPaddingLeft - title.totalPaddingRight
                val count = if (width > 0) title.paint.breakText(firstLine, true, width.toFloat(), null)
                    else firstLine.length
                val boundary = if (count < firstLine.length) {
                    val characters = android.icu.text.BreakIterator.getCharacterInstance()
                    characters.setText(firstLine)
                    characters.preceding(count + 1).takeIf { it > 0 } ?: characters.following(0)
                } else {
                    count
                }
                preview = firstLine.substring(boundary).trimStart()
                if (preview.isEmpty() && lines.hasNext()) preview = lines.next()
                firstLine.substring(0, boundary).trimEnd()
            } else {
                note.title.ifBlank { "图片笔记" }
            }
            val matchPreview = query?.let { keyword ->
                matchingLine(note.body, keyword) ?: run {
                    val width = title.width - title.totalPaddingLeft - title.totalPaddingRight
                    val hit = heading.indexOf(keyword, ignoreCase = true)
                    if (width > 0 && hit >= 0 &&
                        hit + keyword.length > title.paint.breakText(heading, true, width.toFloat(), null)
                    ) matchingLine(heading, keyword) else null
                }
            }
            val subtitle = (matchPreview ?: preview.take(240)).ifEmpty {
                if (note.images.isEmpty()) "无附加内容" else "${note.images.size} 张图片"
            }
            if (query != null) {
                title.text = highlightMatches(heading, query)
                summary.text = highlightMatches(subtitle, query)
            } else {
                if (title.text.toString() != heading) title.text = heading
                if (summary.text.toString() != subtitle) summary.text = subtitle
            }
        }

        private fun matchingLine(body: String, query: String): String? {
            val line = body.lineSequence().firstOrNull { it.contains(query, ignoreCase = true) }?.trim()
                ?: return null
            val hit = line.indexOf(query, ignoreCase = true)
            val width = summary.width - summary.totalPaddingLeft - summary.totalPaddingRight
            val prefixWidth = if (width > 0) width * 0.2f else dp(35).toFloat()
            val before = summary.paint.breakText(line, 0, hit, false, prefixWidth, null)
            var start = hit - before
            if (start in 1 until line.length && line[start].isLowSurrogate()) start++
            val end = (hit + query.length + 120).coerceAtMost(line.length)
            return (if (start > 0) "…" else "") + line.substring(start, end)
        }

        private fun highlightMatches(text: String, query: String): CharSequence {
            if (query.isEmpty()) return text
            var start = text.indexOf(query, ignoreCase = true)
            if (start < 0) return text
            return SpannableString(text).apply {
                while (start >= 0) {
                    val end = start + query.length
                    setSpan(BackgroundColorSpan(getColor(R.color.note_accent)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(getColor(R.color.note_accent_ink)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    start = text.indexOf(query, end, ignoreCase = true)
                }
            }
        }

        fun bind(row: NoteRow, date: String) {
            val note = row.note
            noteId = note.id
            previewNote = row
            bindSelection()
            bindPreview(row)
            timestamp.text = date
            pin.visibility = if (note.pinnedAt == 0L) View.GONE else View.VISIBLE
            val image = note.images.firstOrNull()
            val key = image?.let { note.id to it }
            if (key == imageKey && (key == null || thumbnail.drawable != null)) {
                thumbnail.visibility = if (key == null) View.GONE else View.VISIBLE
                return
            }
            imageJob?.cancel(false)
            imageKey = key
            thumbnail.visibility = if (key == null) View.GONE else View.VISIBLE
            thumbnail.setImageDrawable(null)
            if (key == null) return
            thumbnails.get(key)?.let { showBitmap(it); return }
            thumbnail.scaleType = ImageView.ScaleType.CENTER
            thumbnail.setImageResource(R.drawable.ic_note_photo)
            thumbnail.imageTintList = ColorStateList.valueOf(getColor(R.color.note_muted))
            val size = dp(96).coerceAtMost(384)
            imageJob = imageWorker.submit {
                if (isDestroyed) return@submit
                val bitmap = runCatching {
                    decode(ImageDecoder.createSource(ByteBuffer.wrap(store.image(key.first, key.second))), size)
                }.getOrNull() ?: return@submit
                runOnUiThread {
                    if (!isDestroyed) {
                        thumbnails.put(key, bitmap)
                        if (imageKey == key) showBitmap(bitmap)
                    }
                }
            }
        }

        fun cancelThumbnail() {
            imageKey = null
            imageJob?.cancel(false)
        }

        private fun showBitmap(bitmap: Bitmap) {
            thumbnail.imageTintList = null
            thumbnail.scaleType = ImageView.ScaleType.CENTER_CROP
            thumbnail.setImageBitmap(bitmap)
        }
    }

    private fun edit(note: Note) {
        draft = Draft(note, notes.none { it.id == note.id })
        showEditor()
    }

    private fun showEditor() {
        val current = draft ?: return
        searchEditorJump = null
        val existing = notes.any { it.id == current.original.id }
        notesHome = null
        folderScroll = folderBar?.scrollX ?: folderScroll
        folderBar = null
        root.removeAllViews()
        val header = row()
        header.addView(iconButton(R.drawable.ic_note_back, "返回") { leaveEditor() })
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val undo = iconButton(R.drawable.ic_note_undo, "撤销") {}
        val redo = iconButton(R.drawable.ic_note_redo, "恢复") {}
        header.addView(undo)
        header.addView(redo)
        if (existing) {
            val more = iconButton(R.drawable.ic_note_more, "更多操作") {}
            more.setOnClickListener {
                PopupMenu(this, more).apply {
                    menu.add("删除笔记").setOnMenuItemClickListener {
                        confirm("删除这条笔记？", "笔记中的图片也会一起删除。", "删除") {
                            root.removeCallbacks(pendingSave)
                            runWork("删除失败") { store.deleteNote(current.original.id) }.then {
                                discardDraft()
                                load()
                            }
                        }
                        true
                    }
                }.show()
            }
            header.addView(more)
        }
        val save = iconButton(R.drawable.ic_note_save, "保存", highlighted = true) { saveDraft() }
        header.addView(save)
        root.addView(header)

        val content = column().apply {
            background = panel()
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
        val title = input("标题", MAX_TITLE, current.title).apply {
            styleEditorField(22)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }.also { content.addView(it) }
        titleField = title
        val body = input("写下你的笔记", MAX_BODY + 3 * MAX_IMAGES, "", multiline = true, field = NoteBodyField(this))
        bodyField = body
        configureEditorBody(body, current)
        val created = SimpleDateFormat("yyyy年M月d日", Locale.SIMPLIFIED_CHINESE)
            .format(Date(current.original.created))
        val details = label("", 12).apply {
            setTextColor(getColor(R.color.note_muted))
            setPadding(0, 0, 0, dp(6))
        }
        fun updateDetails(text: CharSequence) {
            details.text = "$created  |  ${editorCharacterCount(text)}字"
        }
        fun updateSave() {
            if (automaticSave) {
                save.visibility = View.GONE
                return
            }
            save.visibility = if (!existing || current.changed(title.text.toString(), EditorBody.fromEditor(body.text))) {
                View.VISIBLE
            } else View.GONE
        }
        updateDetails(body.text)
        updateSave()
        fun inputChanged() {
            updateSave()
            if (automaticSave && !leavingEditor) {
                root.removeCallbacks(pendingSave)
                root.postDelayed(pendingSave, 300)
            }
        }
        title.doAfterTextChanged { inputChanged() }
        body.doAfterTextChanged {
            updateDetails(it ?: "")
            inputChanged()
        }
        var replaying = false
        fun updateHistoryButtons() {
            undo.isEnabled = current.undo.isNotEmpty()
            redo.isEnabled = current.redo.isNotEmpty()
            undo.alpha = if (undo.isEnabled) 1f else 0.32f
            redo.alpha = if (redo.isEnabled) 1f else 0.32f
        }
        fun snapshot(field: EditText) = EditStep(title.text.toString(), EditorBody.fromEditor(body.text),
            field === title, field.selectionStart, field.selectionEnd)
        fun watch(field: EditText) {
            var before: EditStep? = null
            field.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    before = if (replaying) null else snapshot(field)
                }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val previous = before ?: return
                    before = null
                    if (previous.title == title.text.toString() && previous.body == EditorBody.fromEditor(body.text)) return
                    current.undo.addLast(previous)
                    if (current.undo.size > 80) current.undo.removeFirst()
                    current.redo.clear()
                    updateHistoryButtons()
                }
            })
        }
        fun replay(from: ArrayDeque<EditStep>, to: ArrayDeque<EditStep>) {
            val step = from.removeLastOrNull() ?: return
            val field = if (step.inTitle) title else body
            to.addLast(snapshot(field))
            replaying = true
            try {
                if (title.text.toString() != step.title) title.setText(step.title)
                if (EditorBody.fromEditor(body.text) != step.body) {
                    body.setText(step.body.toSpannable { imageSpan(body, it) }.apply { ensureImageLines() },
                        TextView.BufferType.EDITABLE)
                    spansIn(body).forEach { loadInlineImage(body, current.original.id, it) }
                }
                field.requestFocus()
                field.setSelection(step.start.coerceIn(0, field.length()), step.end.coerceIn(0, field.length()))
            } finally {
                replaying = false
                updateHistoryButtons()
            }
        }
        watch(title)
        watch(body)
        undo.setOnClickListener { replay(current.undo, current.redo) }
        redo.setOnClickListener { replay(current.redo, current.undo) }
        updateHistoryButtons()
        content.addView(details)
        content.addView(body, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = -dp(12)
            marginEnd = -dp(12)
        })
        content.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        val lastEdited = SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE)
            .format(Date(current.original.updated))
        content.addView(label("最后编辑于 $lastEdited", 11).apply {
            editedLabel = this
            setTextColor(getColor(R.color.note_muted))
            setPadding(0, dp(12), 0, 0)
        })

        val tools = row().apply {
            background = panel()
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        tools.addView(iconButton(R.drawable.ic_note_photo, "添加图片") {
            captureDraft()
            if (availableImages(body, current.selectionStart, current.selectionEnd) == 0) {
                message("一条笔记最多添加 ${MAX_IMAGES} 张图片")
            } else {
                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        })
        root.addView(tools)
        root.isFocusableInTouchMode = true
        root.requestFocus()
        if (searching) revealEditorMatches(scroll, title, body)
        if (current.pendingPhotos.isNotEmpty()) {
            val photos = current.pendingPhotos
            current.pendingPhotos = emptyList()
            insertPhotos(photos)
        }
    }

    private fun revealEditorMatches(scroll: ScrollView, title: EditText, body: EditText) {
        val query = editorState.searchQuery.trim()
        if (query.isEmpty()) return
        val background = getColor(R.color.note_accent)
        val foreground = getColor(R.color.note_accent_ink)
        val titleMatch = title.text.highlightInEditor(query, background, foreground)
        val bodyMatch = body.text.highlightInEditor(query, background, foreground)
        title.doAfterTextChanged {
            searchEditorJump = null
            it?.highlightInEditor(query, background, foreground)
        }
        body.doAfterTextChanged {
            searchEditorJump = null
            it?.highlightInEditor(query, background, foreground)
        }
        scroll.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) searchEditorJump = null
            false
        }
        if (titleMatch != null) {
            title.setSelection(titleMatch)
            title.doOnPreDraw { title.bringPointIntoView(titleMatch) }
        } else if (bodyMatch != null) {
            body.setSelection(bodyMatch)
            searchEditorJump = {
                if (bodyField === body) {
                    body.layout?.let { lines ->
                        val top = body.top + body.totalPaddingTop + lines.getLineTop(lines.getLineForOffset(bodyMatch))
                        scroll.scrollTo(0, (top - dp(12)).coerceAtLeast(0))
                    }
                }
            }
            scroll.doOnPreDraw { searchEditorJump?.invoke() }
            if (spansIn(body).isNotEmpty()) imageWorker.execute {
                runOnUiThread {
                    if (bodyField === body && !isDestroyed) scroll.doOnPreDraw {
                        searchEditorJump?.invoke()
                        searchEditorJump = null
                    }
                }
            }
        }
    }

    private fun configureEditorBody(field: EditText, draft: Draft) {
        field.styleEditorField(16)
        field.setPadding(dp(16), field.paddingTop, dp(16), field.paddingBottom)
        field.setLineSpacing(dp(5).toFloat(), 1f)
        field.setText(draft.body.toSpannable { imageSpan(field, it) }.apply { ensureImageLines() },
            TextView.BufferType.EDITABLE)
        field.setSelection(
            draft.selectionStart.takeIf { it >= 0 }?.coerceAtMost(field.length()) ?: field.length(),
            draft.selectionEnd.takeIf { it >= 0 }?.coerceAtMost(field.length()) ?: field.length()
        )
        spansIn(field).forEach { loadInlineImage(field, draft.original.id, it) }
        field.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                field.post {
                    val width = editorImageWidth(field)
                    spansIn(field).filter { it.width != width }.forEach {
                        it.width = width
                        redrawInlineImage(field, it)
                    }
                }
            }
        }

        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true

            override fun onDoubleTapEvent(event: MotionEvent): Boolean {
                if (event.actionMasked != MotionEvent.ACTION_UP) return false
                val layout = field.layout ?: return false
                val line = layout.getLineForVertical((event.y + field.scrollY - field.totalPaddingTop).toInt())
                val start = layout.getLineStart(line)
                val end = layout.getLineEnd(line)
                val image = spansIn(field).firstOrNull { field.text.getSpanStart(it) in start until end }
                    ?: return false
                previewInlineImage(draft.original.id, image.image)
                return true
            }
        })
        field.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) searchEditorJump = null
            gestures.onTouchEvent(event)
            false
        }
    }

    internal fun insertPhotos(uris: List<Uri>) {
        val current = draft ?: return
        if (uris.isEmpty()) return
        val field = bodyField
        if (field == null) {
            current.pendingPhotos = uris
            return
        }
        captureDraft()
        val start = minOf(current.selectionStart, current.selectionEnd).coerceIn(0, field.length())
        val end = maxOf(current.selectionStart, current.selectionEnd).coerceIn(start, field.length())
        val distinct = uris.distinct()
        val allowed = distinct.take(availableImages(field, start, end))
        if (allowed.size < distinct.size) message("一条笔记最多添加 ${MAX_IMAGES} 张图片")
        if (allowed.isEmpty()) return
        val newSpans = mutableListOf<InlineImageSpan>()
        val insertion = EditorBody("", allowed.map { PositionedImage(0, EditorImage.Picked(it)) })
            .toSpannable { imageSpan(field, it).also(newSpans::add) }
        field.text.replace(start, end, insertion)
        field.requestFocus()
        val lastEnd = newSpans.maxOfOrNull { field.text.getSpanEnd(it) } ?: -1
        val caret = if (lastEnd >= 0) {
            if (lastEnd < field.length() && field.text[lastEnd] == '\n') lastEnd + 1 else lastEnd
        } else start.coerceAtMost(field.length())
        field.setSelection(caret)
        captureDraft()
        newSpans.filter { field.text.getSpanStart(it) >= 0 }.forEach {
            loadInlineImage(field, current.original.id, it)
        }
    }

    private fun spansIn(field: EditText) =
        field.text.getSpans(0, field.length(), InlineImageSpan::class.java)

    private fun availableImages(field: EditText, start: Int, end: Int) =
        (MAX_IMAGES - spansIn(field).count {
            field.text.getSpanStart(it) !in minOf(start, end) until maxOf(start, end)
        }).coerceAtLeast(0)

    private fun editorImageWidth(field: EditText) =
        (field.width - field.compoundPaddingLeft - field.compoundPaddingRight).takeIf { it > 0 } ?: dp(240)

    private fun imageSpan(field: EditText, image: EditorImage) = InlineImageSpan(
        image, editorImageWidth(field), dp(96), dp(12).toFloat(), dp(5),
        getColor(R.color.note_selection), getColor(R.color.note_muted), field.textSize * 0.8f
    )

    private fun editorImageSource(noteId: String, image: EditorImage): ImageDecoder.Source = when (image) {
        is EditorImage.Saved -> ImageDecoder.createSource(ByteBuffer.wrap(store.image(noteId, image.attachment)))
        is EditorImage.Picked -> ImageDecoder.createSource(contentResolver, image.uri)
    }

    private fun previewInlineImage(noteId: String, image: EditorImage) {
        runWork("无法预览图片") {
            decodeEditorImage(editorImageSource(noteId, image), Int.MAX_VALUE, 16_000_000)
        }.then { bitmap ->
            val full = ImageView(this).apply {
                adjustViewBounds = true
                setImageBitmap(bitmap)
                maxHeight = (resources.displayMetrics.heightPixels * 0.65).toInt()
            }
            MaterialAlertDialogBuilder(this).setTitle("图片预览").setView(full)
                .setPositiveButton("关闭", null).show()
        }
    }

    private fun loadInlineImage(field: EditText, noteId: String, span: InlineImageSpan) {
        editorPreviews.get(span.image)?.let { bitmap ->
            span.bitmap = bitmap
            redrawInlineImage(field, span)
            return
        }
        val width = if (field.width > 0) editorImageWidth(field)
            else (resources.displayMetrics.widthPixels - dp(72)).coerceAtLeast(dp(240))
        imageWorker.execute {
            if (isDestroyed) return@execute
            val bitmap = runCatching {
                decodeEditorImage(editorImageSource(noteId, span.image), width, 2_000_000)
            }.getOrNull()
            if (bitmap != null) editorPreviews.put(span.image, bitmap)
            runOnUiThread {
                if (!isDestroyed && bodyField === field && field.text.getSpanStart(span) >= 0) {
                    span.bitmap = bitmap
                    span.failed = bitmap == null
                    redrawInlineImage(field, span)
                }
            }
        }
    }

    private fun decodeEditorImage(source: ImageDecoder.Source, width: Int, maxPixels: Int): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = info.size
            val scale = minOf(
                1.0,
                width.toDouble() / size.width,
                kotlin.math.sqrt(maxPixels.toDouble() / (size.width.toLong() * size.height))
            )
            if (scale < 1.0) decoder.setTargetSize(
                (size.width * scale).toInt().coerceAtLeast(1),
                (size.height * scale).toInt().coerceAtLeast(1)
            )
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    private fun redrawInlineImage(field: EditText, span: InlineImageSpan) {
        val text = field.text
        val start = text.getSpanStart(span)
        if (start < 0) return
        val end = text.getSpanEnd(span)
        text.removeSpan(span)
        text.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        field.requestLayout()
        field.invalidate()
    }

    private fun decode(source: ImageDecoder.Source, side: Int) = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val size = info.size
        val scale = maxOf(size.width, size.height).toFloat() / side
        if (scale > 1) decoder.setTargetSize(
            (size.width / scale).toInt().coerceAtLeast(1),
            (size.height / scale).toInt().coerceAtLeast(1)
        )
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    private fun captureDraft() {
        val current = draft ?: return
        titleField?.let { current.title = it.text.toString() }
        bodyField?.let {
            current.body = EditorBody.fromEditor(it.text)
            if (it.selectionStart >= 0) current.selectionStart = it.selectionStart
            if (it.selectionEnd >= 0) current.selectionEnd = it.selectionEnd
        }
    }

    private fun saveDraft() {
        captureDraft()
        val current = draft ?: return
        val note = current.original.copy(
            title = current.title.trim(), body = current.body.text,
            imageOffsets = current.body.images.takeIf { it.isNotEmpty() }?.map { it.offset },
            updated = if (current.changed()) System.currentTimeMillis() else current.original.updated
        )
        if (note.body.length > MAX_BODY) {
            message("正文最多可输入 ${MAX_BODY} 字")
            return
        }
        if (note.title.isBlank() && note.body.isBlank() && current.body.images.isEmpty()) {
            message("请先写点内容或添加图片")
            return
        }
        val inputs = imageWrites(current.body)
        val sources = current.body.images.map { it.image }
        runWork("保存失败") { store.saveNote(note, inputs) }.then { attachments ->
            sources.zip(attachments).forEach { (source, attachment) ->
                if (source is EditorImage.Picked) {
                    editorPreviews.remove(source)?.let { editorPreviews.put(EditorImage.Saved(attachment), it) }
                }
            }
            notes = notes.filterNot { it.id == note.id } + note.copy(images = attachments)
            discardDraft()
            if (searching) showSearch() else showHome()
        }
    }

    private fun imageWrites(body: EditorBody, saved: Map<EditorImage, Attachment> = emptyMap()) = body.images.map { (_, image) ->
            saved[image]?.let { return@map NoteImageWrite.Existing(it) }
            when (image) {
                is EditorImage.Saved -> NoteImageWrite.Existing(image.attachment)
                is EditorImage.Picked -> NoteImageWrite.New {
                    val bytes = contentResolver.openInputStream(image.uri)?.use { it.readLimited(MAX_IMAGE_BYTES) }
                        ?: error("无法读取所选图片")
                    decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), 64).recycle()
                    bytes
                }
            }
        }

    private fun saveAutomatically(exit: Boolean = false) {
        val current = draft ?: return
        captureDraft()
        val title = current.title
        val body = current.body
        if (exit) {
            leavingEditor = true
            progress.visibility = View.VISIBLE
            busy = true
        }
        worker.execute {
            val result = runCatching {
                val previous = current.storedNote
                if (current.isNew && title.isBlank() && body.text.isBlank() && body.images.isEmpty()) {
                    if (previous != null) store.deleteNote(current.original.id)
                    current.storedNote = null
                } else if (previous?.title != title || current.storedBody != body || (exit && previous.images.toSet() != current.sessionImages)) {
                    require(body.text.length <= MAX_BODY) { "正文过长" }
                    val known = current.storedBody.images.map { it.image }.zip(previous?.images.orEmpty()).toMap()
                    val note = current.original.copy(title = title, body = body.text,
                        images = if (exit) current.sessionImages.toList() else emptyList(), imageOffsets = body.images.map { it.offset }.ifEmpty { null },
                        updated = if (current.changed(title, body)) System.currentTimeMillis() else current.original.updated)
                    current.storedNote = note.copy(images = store.saveNote(note, imageWrites(body, known)).also { current.sessionImages.addAll(it) })
                }
                current.storedBody = body
                current.storedNote
            }
            runOnUiThread {
                if (isDestroyed || draft !== current) return@runOnUiThread
                if (exit) {
                    leavingEditor = false
                    busy = false
                    progress.visibility = View.GONE
                }
                result.onSuccess { saved ->
                    notes = notes.filterNot { it.id == current.original.id } + listOfNotNull(saved)
                    saved?.let {
                        val time = SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(it.updated))
                        editedLabel?.text = "最后编辑于 $time"
                    }
                    if (exit) {
                        discardDraft()
                        if (searching) showSearch() else showHome()
                    }
                }.onFailure { message("保存失败：${it.localizedMessage}") }
            }
        }
    }

    private fun leaveEditor() {
        if (automaticSave) {
            if (leavingEditor) return
            root.removeCallbacks(pendingSave)
            saveAutomatically(exit = true)
            return
        }
        captureDraft()
        fun returnToList() {
            discardDraft()
            if (searching) showSearch() else showHome()
        }
        if (draft?.changed() == true) {
            confirm("放弃未保存的修改？", "退出后，本次修改会丢失。", "放弃", ::returnToList)
        } else {
            returnToList()
        }
    }

    private fun discardDraft() {
        root.removeCallbacks(pendingSave)
        draft = null
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun showFolderManagement() {
        notesHome = null
        folderScroll = folderBar?.scrollX ?: folderScroll
        folderBar = null
        val previousScroll = folderList?.scrollY ?: 0
        selectedFolders.retainAll(categories.map { it.id }.toSet())
        val selecting = selectedFolders.isNotEmpty()
        root.removeAllViews()

        val header = row().apply { setPadding(0, dp(4), 0, dp(8)) }
        header.addView(iconButton(R.drawable.ic_note_back, if (selecting) "退出多选" else "返回") {
            leaveFolderManagement()
        })
        val heading = if (selecting) "已选 ${selectedFolders.size} 项" else "文件夹"
        header.addView(label(heading, 22, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (selecting) {
            header.addView(iconButton(R.drawable.ic_note_delete, "删除所选文件夹", highlighted = true) {
                deleteSelectedFolders()
            })
        } else {
            header.addView(iconButton(R.drawable.ic_note_folder_add, "新建文件夹", highlighted = true) {
                nameCategory(null)
            })
        }
        root.addView(header)

        if (categories.isEmpty()) {
            folderList = null
            root.addView(label("还没有文件夹", 16).apply {
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.note_muted))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            return
        }

        val rows = column()
        val scroll = ScrollView(this).apply { addView(rows) }
        folderList = scroll
        categories.forEach { initialFolder ->
            var folder = initialFolder
            val selected = folder.id in selectedFolders
            val card = row().apply {
                background = touchBackground(if (selected) R.color.note_selection else R.color.note_surface, 14)
                minimumHeight = dp(56)
                setPadding(dp(12), dp(4), dp(4), dp(4))
                isSelected = selected
                contentDescription = when {
                    selecting && selected -> "${folder.name}，已选中"
                    selecting -> "${folder.name}，未选中"
                    else -> "重命名文件夹 ${folder.name}"
                }
                setOnClickListener {
                    if (selecting) toggleFolderSelection(folder.id) else nameCategory(folder)
                }
                setOnLongClickListener {
                    toggleFolderSelection(folder.id)
                    true
                }
            }
            card.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_note_folder)
                imageTintList = ColorStateList.valueOf(getColor(R.color.note_muted))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })
            card.addView(previewLine(16, bold = true).apply { text = folder.name },
                LinearLayout.LayoutParams(0, -2, 1f))
            if (selecting) {
                card.addView(CheckBox(this).apply {
                    isChecked = selected
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    buttonTintList = ColorStateList.valueOf(getColor(
                        if (selected) R.color.note_action else R.color.note_muted
                    ))
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
            } else {
                fun pinLabel() = (if (folder.pinnedAt == 0L) "置顶 " else "取消置顶 ") + folder.name
                val pin = iconButton(R.drawable.ic_note_pin, pinLabel(), highlighted = folder.pinnedAt != 0L) {
                    val timestamp = if (folder.pinnedAt == 0L) System.currentTimeMillis() else 0L
                    runWork("更新置顶状态失败", showOverlay = false) {
                        store.updateFolderPin(folder.id, timestamp)
                    }.then {
                        folder = folder.copy(pinnedAt = timestamp)
                        categories = categories.map { if (it.id == folder.id) folder else it }.sortedWith(folderOrder)
                        if (!scroll.isAttachedToWindow) {
                            if (managingFolders) showFolderManagement() else if (notesHome != null) showHome()
                            return@then
                        }
                        val button = card.getChildAt(card.childCount - 1) as ImageButton
                        button.contentDescription = pinLabel()
                        button.imageTintList = ColorStateList.valueOf(getColor(
                            if (timestamp == 0L) R.color.note_ink else R.color.note_action
                        ))
                        val index = categories.indexOf(folder)
                        if (rows.indexOfChild(card) != index) {
                            android.transition.TransitionManager.beginDelayedTransition(rows, android.transition.ChangeBounds().setDuration(180))
                            rows.removeView(card)
                            rows.addView(card, index)
                        }
                    }
                }
                card.addView(pin)
            }
            rows.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        scroll.post { scroll.scrollTo(0, previousScroll) }
    }

    private fun toggleFolderSelection(id: String) {
        if (!selectedFolders.add(id)) selectedFolders.remove(id)
        showFolderManagement()
    }

    private fun leaveFolderManagement() {
        if (selectedFolders.isNotEmpty()) {
            selectedFolders.clear()
            showFolderManagement()
        } else {
            managingFolders = false
            showHome()
        }
    }

    private fun deleteSelectedFolders() {
        val ids = selectedFolders.toSet()
        if (ids.isEmpty()) return
        confirm("删除 ${ids.size} 个文件夹？", "其中的笔记将移到「未分类」。", "删除") {
            runWork("删除文件夹失败") { store.deleteCategories(ids) }.then {
                if (filter in ids) filter = UNCATEGORIZED
                selectedFolders.clear()
                load()
            }
        }
    }

    private fun nameCategory(category: Category?) {
        val field = input("文件夹名称", MAX_CATEGORY, category?.name.orEmpty())
        val dialog = MaterialAlertDialogBuilder(this).setTitle(if (category == null) "新建文件夹" else "重命名文件夹")
            .setView(dialogContent(field)).setNegativeButton("取消", null)
            .setPositiveButton("保存", null).show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            when {
                name.isEmpty() -> field.error = "请输入文件夹名称"
                categories.any { it.id != category?.id && it.name.equals(name, true) } -> field.error = "已有同名文件夹"
                else -> {
                    dialog.dismiss()
                    runWork("保存文件夹失败") {
                        store.saveCategory(category?.copy(name = name) ?: Category(newId(), name))
                    }.then { load() }
                }
            }
        }
    }

    private fun showBackup() {
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_JotVeil_NoteSheet)
        val content = column().apply {
            setPadding(dp(18), dp(10), dp(18), dp(16))
            ViewCompat.setAccessibilityPaneTitle(this, "备份与恢复")
            addView(View(context).apply { background = rounded(R.color.note_line, 2) },
                LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(row().apply {
                addView(label("备份与恢复", 21, true).apply {
                    setPadding(dp(4), 0, 0, 0)
                    ViewCompat.setAccessibilityHeading(this, true)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(iconButton(R.drawable.ic_note_close, "关闭备份面板") { dialog.dismiss() })
            }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), 0, dp(10)) })
            addView(sheetOption("导出完整 ZIP", R.drawable.ic_note_export, "将笔记和图片保存为加密备份") {
                dialog.dismiss()
                askPassword(true) {
                    exportPassword = it
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
                    createZip.launch("JotVeil-$stamp.zip")
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            addView(sheetOption("从 ZIP 导入", R.drawable.ic_note_import, "从备份恢复笔记并合并到本机") {
                dialog.dismiss()
                openZip.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed"))
            })
        }
        dialog.setContentView(content)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
    }

    private fun askPassword(export: Boolean, accept: (CharArray) -> Unit) {
        val password = input("备份密码", 256, "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val confirmation = input("再次输入密码", 256, "").apply { inputType = password.inputType }
        val content = column().apply {
            setPadding(dp(22), dp(8), dp(22), dp(8))
            if (export) addView(label("请设置至少 8 个字符的密码，换机导入时会用到。", 14).apply {
                setTextColor(getColor(R.color.note_muted))
                setPadding(0, 0, 0, dp(4))
            })
            (if (export) listOf(password, confirmation) else listOf(password)).forEach { field ->
                field.styleEditorField(16)
                field.background = rounded(R.color.note_canvas, 14, outline = true)
                field.setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(field, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
        }
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_JotVeil_BackupDialog)
            .setTitle(if (export) "设置备份密码" else "输入备份密码")
            .setView(content).setNegativeButton("取消", null)
            .setPositiveButton("继续", null).show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val chars = CharArray(password.length()) { password.text[it] }
            when {
                chars.isEmpty() || (export && chars.size < 8) -> password.error = if (export) "至少输入 8 个字符" else "请输入密码"
                export && (chars.size != confirmation.length() || chars.indices.any { chars[it] != confirmation.text[it] }) ->
                    confirmation.error = "两次密码不一致"
                else -> {
                    password.text.clear()
                    confirmation.text.clear()
                    dialog.dismiss()
                    accept(chars)
                    return@setOnClickListener
                }
            }
            chars.fill('\u0000')
        }
    }

    private fun export(uri: Uri, password: CharArray) {
        runWork("导出失败，请检查可用空间和文件位置") {
            try {
                val output = contentResolver.openOutputStream(uri, "wt") ?: error("无法写入备份")
                output.use { BackupArchive(store).export(it, password) }
            } finally {
                password.fill('\u0000')
            }
        }.then { message("完整备份已导出") }
    }

    private fun restore(uri: Uri, password: CharArray) {
        runWork("导入失败，请检查密码、ZIP 文件和可用空间") {
            var temp: File? = null
            try {
                val file = File.createTempFile("jotveil-import-", ".zip", cacheDir)
                temp = file
                val input = contentResolver.openInputStream(uri) ?: error("无法读取备份")
                input.use { source -> file.outputStream().use { source.copyTo(it) } }
                BackupArchive(store).restore(file, password)
            } finally {
                temp?.delete()
                password.fill('\u0000')
            }
        }.then {
            message("导入完成，新增 ${it.notes} 条笔记、${it.categories} 个分类")
            filter = null
            load()
        }
    }

    private fun <T> runWork(error: String, showOverlay: Boolean = true, task: () -> T) =
        Work(error, showOverlay, task)

    private inner class Work<T>(
        private val error: String,
        private val showOverlay: Boolean,
        private val task: () -> T
    ) {
        fun then(success: (T) -> Unit) {
            if (busy) return
            busy = true
            if (showOverlay) progress.visibility = View.VISIBLE
            worker.execute {
                val result = runCatching(task)
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    busy = false
                    if (showOverlay) progress.visibility = View.GONE
                    result.fold(success) { failure ->
                        val detail = failure.message?.takeIf { it.isNotEmpty() && it.first() in '\u4e00'..'\u9fff' }
                        message(if (detail == null) error else "$error。$detail")
                        if (root.childCount == 0) root.addView(button("重试") { root.removeAllViews(); load() })
                    }
                }
            }
        }
    }

    private fun confirm(title: String, detail: String, action: String, yes: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(detail)
            .setNegativeButton("取消", null).setPositiveButton(action) { _, _ -> yes() }.show()
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun dialogContent(vararg views: View) = column().apply {
        setPadding(dp(22), dp(8), dp(22), 0)
        views.forEach { addView(it) }
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (!::root.isInitialized) setPadding(dp(20), dp(10), dp(20), dp(12))
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
    }

    private fun previewLine(size: Int, bold: Boolean = false) = label("", size, bold).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        if (!bold) setTextColor(getColor(R.color.note_muted))
    }

    private fun input(
        placeholder: String, limit: Int, value: String,
        multiline: Boolean = false, field: EditText = EditText(this)
    ) = field.apply {
        hint = placeholder
        filters = arrayOf(InputFilter.LengthFilter(limit))
        setSingleLine(!multiline)
        if (multiline) {
            minLines = 6
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setText(value)
    }

    private fun EditText.styleEditorField(size: Int) {
        background = null
        setTextColor(getColor(R.color.note_ink))
        setHintTextColor(getColor(R.color.note_muted))
        textSize = size.toFloat()
        setPadding(0, dp(10), 0, dp(10))
    }

    private fun rounded(color: Int, radius: Int, outline: Boolean = false) = GradientDrawable().apply {
        setColor(getColor(color))
        cornerRadius = dp(radius).toFloat()
        if (outline) setStroke(dp(1), getColor(R.color.note_line))
    }

    private fun panel() = rounded(R.color.note_surface, 18)

    private fun touchBackground(color: Int, radius: Int, outline: Boolean = false) = RippleDrawable(
        ColorStateList.valueOf(MaterialColors.getColor(root, android.R.attr.colorControlHighlight, 0x20777777)),
        rounded(color, radius, outline),
        rounded(R.color.note_ink, radius)
    )

    private fun iconButton(icon: Int, description: String, highlighted: Boolean = false, action: () -> Unit) =
        ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(icon)
            contentDescription = description
            imageTintList = ColorStateList.valueOf(getColor(if (highlighted) R.color.note_action else R.color.note_ink))
            background = touchBackground(android.R.color.transparent, 24)
            setOnClickListener { action() }
        }

    private fun button(text: String, action: () -> Unit) =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
            setOnClickListener { action() }
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val UNCATEGORIZED = ""
        private var imagesReconciled = false // Accessed on the serial database worker.
        private val worker = Executors.newSingleThreadExecutor()
        private val imageWorker = Executors.newSingleThreadExecutor()
    }
}
