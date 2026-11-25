package com.example.jotveil

import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.nio.ByteBuffer
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var root: LinearLayout
    private lateinit var progress: FrameLayout
    private lateinit var store: NoteStore
    private var notes = emptyList<Note>()
    private var categories = emptyList<Category>()
    private var filter: String? = null
    private lateinit var editorState: EditorState
    private var draft: Draft?
        get() = editorState.draft
        set(value) { editorState.draft = value }
    private var titleField: EditText? = null
    private var bodyField: EditText? = null
    private var images: LinearLayout? = null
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
        var body = original.body
        var category = original.category
        val retained = original.images.toMutableList()
        val added = mutableListOf<Uri>()

        fun changed() = title != original.title || body != original.body ||
            category != original.category || retained != original.images || added.isNotEmpty()
    }

    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { uris ->
        val current = draft ?: return@registerForActivityResult
        val available = MAX_IMAGES - current.retained.size - current.added.size
        val unique = uris.distinct().filterNot { it in current.added }
        current.added.addAll(unique.take(available))
        if (unique.size > available) message("一条笔记最多添加 ${MAX_IMAGES} 张图片")
        showImages()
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
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = NoteStore(applicationContext)
        editorState = ViewModelProvider(this)[EditorState::class.java]
        filter = savedInstanceState?.getString("filter")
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
                if (draft != null) leaveEditor() else finish()
            }
        })
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        captureDraft()
        outState.putString("filter", filter)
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
            if (draft == null) showHome() else showEditor()
        }
    }

    private fun showHome() {
        titleField = null
        bodyField = null
        images = null
        root.removeAllViews()
        val header = row()
        header.addView(label("JotVeil", 32, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(button("备份") { showBackup() })
        root.addView(header)

        val filters = row()
        val currentFilter = when (filter) {
            null -> "全部笔记"
            UNCATEGORIZED -> "未分类"
            else -> categories.find { it.id == filter }?.name ?: "全部笔记"
        }
        filters.addView(button("$currentFilter ▾") { pickCategory(true, filter) { filter = it; showHome() } },
            LinearLayout.LayoutParams(0, -2, 1f))
        filters.addView(button("管理分类") { manageCategories() })
        root.addView(filters)

        val visible = notes.filter { filter == null || it.category.orEmpty() == filter }
        if (visible.isEmpty()) {
            val empty = column().apply {
                gravity = Gravity.CENTER
                addView(label(if (filter == null) "还没有笔记" else "这个分类还没有笔记", 20, true))
            }
            root.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            val list = ListView(this).apply {
                divider = null
                setPadding(0, dp(8), 0, dp(8))
                clipToPadding = false
                adapter = object : ArrayAdapter<Note>(this@MainActivity, android.R.layout.simple_list_item_1, visible) {
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val note = getItem(position)!!
                        val category = categories.find { it.id == note.category }?.name ?: "未分类"
                        val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(note.updated))
                        return column().apply {
                            setPadding(0, 0, 0, dp(10))
                            addView(column().apply {
                                background = panel()
                                setPadding(dp(16), dp(14), dp(16), dp(14))
                                addView(label(note.title.ifBlank { "无标题" }, 21, true).apply { maxLines = 2 })
                                if (note.body.isNotBlank()) addView(label(note.body.take(200), 15).apply {
                                    maxLines = 2
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                    setPadding(0, dp(6), 0, 0)
                                })
                                val attachments = if (note.images.isEmpty()) "" else "  ·  ${note.images.size} 张图片"
                                addView(label("$category  ·  $date$attachments", 13).apply {
                                    setPadding(0, dp(8), 0, 0)
                                })
                            })
                        }
                    }
                }
                setOnItemClickListener { _, _, position, _ -> edit(visible[position]) }
            }
            root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        root.addView(primary("新建笔记") {
            val id = newId()
            edit(Note(id, id, category = filter?.takeIf { it != UNCATEGORIZED }))
        })
    }

    private fun edit(note: Note) {
        draft = Draft(note)
        showEditor()
    }

    private fun showEditor() {
        val current = draft ?: return
        root.removeAllViews()
        val header = row()
        header.addView(button("返回") { leaveEditor() })
        header.addView(label("笔记", 23, true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(primary("保存") { saveDraft() })
        root.addView(header)

        val content = column()
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        titleField = input("标题", MAX_TITLE, current.title).also { content.addView(it) }
        val category = button("") {}
        fun updateCategory() {
            category.text = categories.find { it.id == current.category }?.name ?: "未分类"
        }
        updateCategory()
        category.contentDescription = "选择笔记分类"
        category.setOnClickListener {
            pickCategory(false, current.category) { current.category = it; updateCategory() }
        }
        content.addView(category)
        bodyField = input("写下你的笔记", MAX_BODY, current.body, multiline = true).also { content.addView(it) }
        content.addView(button("添加图片") {
            if (current.retained.size + current.added.size >= MAX_IMAGES) {
                message("一条笔记最多添加 ${MAX_IMAGES} 张图片")
            } else {
                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        })
        images = column().also { content.addView(it) }
        showImages()
        if (notes.any { it.id == current.original.id }) {
            content.addView(button("删除笔记") {
                confirm("删除这条笔记？", "笔记中的图片也会一起删除。", "删除") {
                    runWork("删除失败") { store.deleteNote(current.original.id) }.then {
                        discardDraft()
                        load()
                    }
                }
            })
        }
        root.isFocusableInTouchMode = true
        root.requestFocus()
    }

    private fun showImages() {
        val current = draft ?: return
        val container = images ?: return
        container.removeAllViews()
        current.retained.toList().forEach { attachment ->
            imageRow(container, { ImageDecoder.createSource(ByteBuffer.wrap(store.image(current.original.id, attachment))) }) {
                current.retained.remove(attachment)
                showImages()
            }
        }
        current.added.toList().forEach { uri ->
            imageRow(container, { ImageDecoder.createSource(contentResolver, uri) }) {
                current.added.remove(uri)
                showImages()
            }
        }
    }

    private fun imageRow(container: LinearLayout, source: () -> ImageDecoder.Source, remove: () -> Unit) {
        val item = row()
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = panel()
            contentDescription = "预览图片"
        }
        item.addView(preview, LinearLayout.LayoutParams(0, dp(124), 1f))
        item.addView(button("移除") { remove() })
        container.addView(item)
        preview.setOnClickListener {
            runWork("无法预览图片") { decode(source(), 1600) }.then { bitmap ->
                val full = ImageView(this).apply {
                    adjustViewBounds = true
                    setImageBitmap(bitmap)
                    maxHeight = (resources.displayMetrics.heightPixels * 0.65).toInt()
                }
                MaterialAlertDialogBuilder(this).setTitle("图片预览").setView(full)
                    .setPositiveButton("关闭", null).show()
            }
        }
        worker.execute {
            if (isDestroyed) return@execute
            val bitmap = runCatching { decode(source(), 360) }.getOrNull()
            runOnUiThread {
                if (preview.isAttachedToWindow) {
                    if (bitmap != null) preview.setImageBitmap(bitmap)
                    else preview.contentDescription = "图片读取失败"
                }
            }
        }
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
        bodyField?.let { current.body = it.text.toString() }
    }

    private fun saveDraft() {
        captureDraft()
        val current = draft ?: return
        val note = current.original.copy(
            title = current.title.trim(), body = current.body, category = current.category,
            updated = System.currentTimeMillis()
        )
        if (note.title.isBlank() && note.body.isBlank() && current.retained.isEmpty() && current.added.isEmpty()) {
            message("请先写点内容或添加图片")
            return
        }
        val inputs = current.added.map { uri ->
            {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readLimited(MAX_IMAGE_BYTES) }
                    ?: error("无法读取所选图片")
                decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), 64).recycle()
                bytes
            }
        }
        runWork("保存失败") { store.saveNote(note, current.retained.toList(), inputs) }.then {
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

    private fun pickCategory(forFilter: Boolean, selected: String?, choose: (String?) -> Unit) {
        val options = buildList<Pair<String?, String>> {
            if (forFilter) add(null to "全部笔记")
            add((if (forFilter) UNCATEGORIZED else null) to "未分类")
            categories.forEach { add(it.id to it.name) }
        }
        MaterialAlertDialogBuilder(this).setTitle("选择分类")
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), options.indexOfFirst { it.first == selected }) { dialog, which ->
                choose(options[which].first)
                dialog.dismiss()
            }.setNegativeButton("取消", null).show()
    }

    private fun manageCategories() {
        MaterialAlertDialogBuilder(this).setTitle("管理分类")
            .setItems(categories.map { it.name }.toTypedArray()) { _, which ->
                val category = categories[which]
                MaterialAlertDialogBuilder(this).setTitle(category.name)
                    .setItems(arrayOf("重命名", "删除分类")) { _, action ->
                        if (action == 0) nameCategory(category) else {
                            confirm("删除分类？", "此分类中的笔记将移到「未分类」。", "删除") {
                                runWork("删除分类失败") { store.deleteCategory(category.id) }.then {
                                    if (filter == category.id) filter = UNCATEGORIZED
                                    load()
                                }
                            }
                        }
                    }.show()
            }.setPositiveButton("新建分类") { _, _ -> nameCategory(null) }
            .setNegativeButton("关闭", null).show()
    }

    private fun nameCategory(category: Category?) {
        val field = input("分类名称", MAX_CATEGORY, category?.name.orEmpty())
        val dialog = MaterialAlertDialogBuilder(this).setTitle(if (category == null) "新建分类" else "重命名分类")
            .setView(dialogContent(field)).setNegativeButton("取消", null)
            .setPositiveButton("保存", null).show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            when {
                name.isEmpty() -> field.error = "请输入分类名称"
                categories.any { it.id != category?.id && it.name.equals(name, true) } -> field.error = "已有同名分类"
                else -> {
                    dialog.dismiss()
                    runWork("保存分类失败") {
                        store.saveCategory(Category(category?.id ?: newId(), name))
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

    private fun <T> runWork(error: String, task: () -> T) = Work(error, task)

    private inner class Work<T>(private val error: String, private val task: () -> T) {
        fun then(success: (T) -> Unit) {
            if (busy) return
            busy = true
            progress.visibility = View.VISIBLE
            worker.execute {
                val result = runCatching(task)
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    busy = false
                    progress.visibility = View.GONE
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

    private fun panel() = GradientDrawable().apply {
        setColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface))
        cornerRadius = dp(16).toFloat()
    }

    private fun button(text: String, action: () -> Unit) =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
            setOnClickListener { action() }
        }

    private fun primary(text: String, action: () -> Unit) = MaterialButton(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val UNCATEGORIZED = ""
        private val worker = Executors.newSingleThreadExecutor()
    }
}
