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
import android.text.Spanned
import android.text.TextUtils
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
import java.util.Date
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
    private var managingFolders = false
    private val selectedFolders = mutableSetOf<String>()
    private var folderList: ScrollView? = null
    private val thumbnails = LruCache<Pair<String, Attachment>, Bitmap>(48)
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
        var exportPassword: CharArray? = null

        override fun onCleared() {
            exportPassword?.fill('\u0000')
        }
    }

    internal class Draft(val original: Note) {
        var title = original.title
        private val originalBody = EditorBody.fromNote(original)
        var body = originalBody
        var selectionStart = original.body.length + original.images.size
        var selectionEnd = selectionStart
        var pendingPhotos = emptyList<Uri>()

        fun changed() = title != original.title || body != originalBody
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

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = NoteStore(applicationContext)
        editorState = ViewModelProvider(this)[EditorState::class.java]
        filter = savedInstanceState?.getString("filter")
        folderScroll = savedInstanceState?.getInt("folderScroll") ?: 0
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
        outState.putInt("folderScroll", folderBar?.scrollX ?: folderScroll)
        outState.putBoolean("managingFolders", managingFolders)
        outState.putStringArrayList("selectedFolders", ArrayList(selectedFolders))
        outState.putStringArrayList("selectedNotes", ArrayList(selectedNotes))
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        captureDraft()
        worker.execute { store.close() }
        super.onDestroy()
    }

    private fun load() {
        runWork("无法读取本机笔记") { store.categories() to store.notes() }.then { (groups, all) ->
            notes = all
            categories = groups
            when {
                draft != null -> showEditor()
                managingFolders -> showFolderManagement()
                else -> showHome()
            }
        }
    }

    private fun showHome() {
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
        header.addView(label("JotVeil", 34, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(iconButton(R.drawable.ic_note_folder, "管理文件夹") {
            managingFolders = true
            showFolderManagement()
        })
        header.addView(iconButton(R.drawable.ic_note_backup, "备份与迁移") { showBackup() })
        return header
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
                    if (selected) R.color.note_selection else R.color.note_surface, 20, !selected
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
        private val count = label("", 27, true)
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
            if (selectedNotes.isNotEmpty()) {
                selectedNotes.retainAll(visible.map { it.id }.toSet())
            }
            updateSelection()
            if (visible.isNotEmpty()) {
                empty.animate().cancel()
                empty.visibility = View.GONE
            }
            val hadNotes = noteAdapter.currentList.isNotEmpty()
            noteAdapter.submitList(visible) {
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
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_JotVeil_MoveSheet)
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
                addView(label("移动到文件夹", 24, true).apply {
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
                    addView(moveDestination(name, id == null) {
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

    private fun moveDestination(name: String, uncategorized: Boolean, action: () -> Unit) = row().apply {
        background = touchBackground(R.color.note_surface, 15)
        minimumHeight = dp(56)
        setPadding(dp(10), dp(8), dp(14), dp(8))
        addView(ImageView(context).apply {
            background = rounded(R.color.note_selection, 10)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(if (uncategorized) R.drawable.ic_note_inbox else R.drawable.ic_note_folder)
            imageTintList = ColorStateList.valueOf(getColor(R.color.note_action))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(12) })
        addView(label(name, 16, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_note_next)
            imageTintList = ColorStateList.valueOf(getColor(R.color.note_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginStart = dp(8) })
        contentDescription = "移动到$name"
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

    private inner class NoteAdapter : ListAdapter<Note, NoteHolder>(object : DiffUtil.ItemCallback<Note>() {
        override fun areItemsTheSame(oldItem: Note, newItem: Note) = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: Note, newItem: Note) = oldItem == newItem
    }) {
        private val dateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteHolder {
            val card = NoteCard()
            val holder = NoteHolder(card)
            card.setOnClickListener {
                val index = holder.bindingAdapterPosition
                if (busy || index == RecyclerView.NO_POSITION) return@setOnClickListener
                val note = getItem(index)
                if (selectedNotes.isEmpty()) edit(note) else toggleNoteSelection(note.id)
            }
            card.setOnLongClickListener {
                val index = holder.bindingAdapterPosition
                if (busy || index == RecyclerView.NO_POSITION) false else {
                    toggleNoteSelection(getItem(index).id)
                    true
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: NoteHolder, position: Int) {
            val note = getItem(position)
            holder.card.bind(note, dateFormat.format(Date(note.updated)))
        }
    }

    private inner class NoteCard : LinearLayout(this@MainActivity) {
        private val title = previewLine(18, bold = true)
        private val summary = previewLine(14)
        private val timestamp = previewLine(12)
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
        private var imageKey: Pair<String, Attachment>? = null
        private var imageJob: Future<*>? = null

        init {
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(9) }
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(96)
            setPadding(dp(16), dp(12), dp(14), dp(12))
            background = fill
            foreground = touchBackground(android.R.color.transparent, 18)
            clipToOutline = true
            addView(column().apply {
                addView(title)
                addView(summary)
                addView(row().apply {
                    addView(timestamp)
                    addView(pin, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(4) })
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(thumbnail.apply {
                background = rounded(R.color.note_selection, 10)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginStart = dp(12) })
            addView(check, LinearLayout.LayoutParams(dp(32), -2).apply { marginStart = dp(6) })
        }

        fun bindSelection() {
            val selecting = selectedNotes.isNotEmpty()
            val selected = noteId in selectedNotes
            fill.setColor(getColor(if (selected) R.color.note_selection else R.color.note_surface))
            check.visibility = if (selecting) View.VISIBLE else View.GONE
            check.isChecked = selected
            ViewCompat.setStateDescription(this, if (!selecting) null else if (selected) "已选中" else "未选中")
        }

        fun bind(note: Note, date: String) {
            noteId = note.id
            bindSelection()
            title.text = note.title.ifBlank { "无标题" }
            summary.text = note.body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(240)
            summary.visibility = if (summary.text.isNullOrEmpty()) View.GONE else View.VISIBLE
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
            imageJob = worker.submit {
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

        private fun showBitmap(bitmap: Bitmap) {
            thumbnail.imageTintList = null
            thumbnail.scaleType = ImageView.ScaleType.CENTER_CROP
            thumbnail.setImageBitmap(bitmap)
        }
    }

    private fun edit(note: Note) {
        draft = Draft(note)
        showEditor()
    }

    private fun showEditor() {
        val current = draft ?: return
        notesHome = null
        folderScroll = folderBar?.scrollX ?: folderScroll
        folderBar = null
        root.removeAllViews()
        val header = row()
        header.addView(iconButton(R.drawable.ic_note_back, "返回") { leaveEditor() })
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (notes.any { it.id == current.original.id }) {
            val more = iconButton(R.drawable.ic_note_more, "更多操作") {}
            more.setOnClickListener {
                PopupMenu(this, more).apply {
                    menu.add("删除笔记").setOnMenuItemClickListener {
                        confirm("删除这条笔记？", "笔记中的图片也会一起删除。", "删除") {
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
        header.addView(iconButton(R.drawable.ic_note_save, "保存", highlighted = true) { saveDraft() })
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
        titleField = input("标题", MAX_TITLE, current.title).apply {
            styleEditorField(27)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }.also { content.addView(it) }
        val body = input("写下你的笔记", MAX_BODY + MAX_IMAGES, "", multiline = true)
        bodyField = body
        configureEditorBody(body, current)
        content.addView(body)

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
        if (current.pendingPhotos.isNotEmpty()) {
            val photos = current.pendingPhotos
            current.pendingPhotos = emptyList()
            insertPhotos(photos)
        }
    }

    private fun configureEditorBody(field: EditText, draft: Draft) {
        field.styleEditorField(17)
        field.setLineSpacing(dp(5).toFloat(), 1f)
        field.setText(draft.body.toSpannable { imageSpan(field, it) }, TextView.BufferType.EDITABLE)
        field.setSelection(
            draft.selectionStart.coerceIn(0, field.length()),
            draft.selectionEnd.coerceIn(0, field.length())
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

            override fun onDoubleTap(event: MotionEvent): Boolean {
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
        field.setSelection((start + insertion.length).coerceAtMost(field.length()))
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
        runWork("无法预览图片") { decode(editorImageSource(noteId, image), 1600) }.then { bitmap ->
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
        val size = dp(300).coerceAtMost(720)
        worker.execute {
            if (isDestroyed) return@execute
            val bitmap = runCatching { decode(editorImageSource(noteId, span.image), size) }.getOrNull()
            runOnUiThread {
                if (bodyField === field && field.text.getSpanStart(span) >= 0) {
                    span.bitmap = bitmap
                    span.failed = bitmap == null
                    redrawInlineImage(field, span)
                }
            }
        }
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
            updated = System.currentTimeMillis()
        )
        if (note.body.length > MAX_BODY) {
            message("正文最多可输入 ${MAX_BODY} 字")
            return
        }
        if (note.title.isBlank() && note.body.isBlank() && current.body.images.isEmpty()) {
            message("请先写点内容或添加图片")
            return
        }
        val inputs = current.body.images.map { (_, image) ->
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
        runWork("保存失败") { store.saveNote(note, inputs) }.then {
            discardDraft()
            load()
        }
    }

    private fun leaveEditor() {
        captureDraft()
        if (draft?.changed() == true) {
            confirm("放弃未保存的修改？", "退出后，本次修改会丢失。", "放弃") {
                discardDraft()
                showHome()
            }
        } else {
            discardDraft()
            showHome()
        }
    }

    private fun discardDraft() {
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
        header.addView(label(heading, 27, true), LinearLayout.LayoutParams(0, -2, 1f))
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
        categories.forEach { folder ->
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
                val pinned = folder.pinnedAt != 0L
                val pinAction = if (pinned) "取消置顶" else "置顶"
                card.addView(iconButton(R.drawable.ic_note_pin, "$pinAction ${folder.name}", highlighted = pinned) {
                    val timestamp = if (pinned) 0L else System.currentTimeMillis()
                    runWork("更新置顶状态失败") {
                        store.saveCategory(folder.copy(pinnedAt = timestamp))
                    }.then { load() }
                })
            }
            rows.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        scroll.post { scroll.scrollTo(0, previousScroll) }
        if (!selecting) root.addView(label("点击名称可重命名，长按可多选", 13).apply {
            setTextColor(getColor(R.color.note_muted))
            setPadding(dp(4), dp(8), dp(4), dp(4))
        })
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
        MaterialAlertDialogBuilder(this).setTitle("备份与迁移")
            .setItems(arrayOf("导出完整 ZIP", "从 ZIP 导入")) { _, action ->
                if (action == 0) askPassword(true) {
                    exportPassword = it
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(Date())
                    createZip.launch("JotVeil-$stamp.zip")
                } else openZip.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed"))
            }.setNegativeButton("关闭", null).show()
    }

    private fun askPassword(export: Boolean, accept: (CharArray) -> Unit) {
        val password = input("备份密码", 256, "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val confirmation = input("再次输入密码", 256, "").apply { inputType = password.inputType }
        val content = if (export) dialogContent(
            label("请设置至少 8 个字符的密码，换机导入时会用到。", 15), password, confirmation
        ) else dialogContent(password)
        val dialog = MaterialAlertDialogBuilder(this)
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

    private fun input(placeholder: String, limit: Int, value: String, multiline: Boolean = false) = EditText(this).apply {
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
        private val worker = Executors.newSingleThreadExecutor()
    }
}
