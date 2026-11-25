package com.example.jotveil

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.inspector.WindowInspector
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class NoteEditorTest {
    @Test
    fun insertsPicturesAtTheCursorAndDeletesAnInlinePictureWithBackspace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = Category(newId(), "Inline ${newId()}")
        val title = "Inline images ${newId()}"
        val photos = listOf(android.graphics.Color.RED, android.graphics.Color.BLUE).map { color ->
            File.createTempFile("inline-test-", ".png", context.cacheDir).also { file ->
                val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(color)
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    bitmap.recycle()
                }
            }
        }
        NoteStore(context).use { store ->
            try {
                store.saveCategory(folder)
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    await(scenario) { it.text(folder.name)?.performClick() == true }
                    await(scenario) { it.control("新建笔记")?.performClick() == true }
                    scenario.onActivity { activity ->
                        val root = activity.window.decorView
                        root.field("标题")!!.setText(title)
                        val field = root.field("写下你的笔记")!!
                        field.setText("前文后文")
                        field.setSelection(2)
                        activity.insertPhotos(photos.map(Uri::fromFile))
                    }
                    await(scenario) { root ->
                        val field = root.field("写下你的笔记") ?: return@await false
                        val spans = field.text.getSpans(0, field.length(), InlineImageSpan::class.java)
                        if (spans.size != 2 || spans.any { it.bitmap == null } || field.isLayoutRequested) {
                            return@await false
                        }
                        assertEquals(listOf(2, 3), spans.map(field.text::getSpanStart).sorted())
                        val layout = field.layout ?: return@await false
                        assertTrue(layout.getLineForOffset(2) < layout.getLineForOffset(3))
                        root.control("保存")?.performClick() == true
                    }
                    await(scenario) { it.tapListItem(title) }
                    val saved = store.notes().single { it.title == title }
                    assertEquals("前文后文", saved.body)
                    assertEquals(listOf(2, 2), saved.imageOffsets)
                    assertEquals(photos.map { digest(it.readBytes()) }, saved.images.map { it.hash })
                    await(scenario) { root ->
                        val field = root.field("写下你的笔记") ?: return@await false
                        val spans = field.text.getSpans(0, field.length(), InlineImageSpan::class.java)
                        if (spans.size != 2 || spans.any { it.bitmap == null }) return@await false
                        field.requestFocus()
                        field.setSelection(3)
                        val keyboard = field.onCreateInputConnection(EditorInfo()) ?: return@await false
                        assertTrue(keyboard.deleteSurroundingText(1, 0))
                        assertEquals(1, field.text.getSpans(0, field.length(), InlineImageSpan::class.java).size)
                        root.control("保存")?.performClick() == true
                    }
                    await(scenario) { it.text(title) != null }
                    val remaining = store.notes().single { it.title == title }
                    assertEquals("前文后文", remaining.body)
                    assertEquals(listOf(2), remaining.imageOffsets)
                    assertEquals(listOf(saved.images.last()), remaining.images)
                    assertTrue(runCatching { store.image(remaining.id, saved.images.first()) }.isFailure)
                }
            } finally {
                store.deleteNotes(store.notes().filter { it.title == title }.mapTo(mutableSetOf()) { it.id })
                store.deleteCategory(folder.id)
                photos.forEach(File::delete)
            }
        }
    }

    @Test
    fun savesAndReopensNoteThroughTheEditor() {
        val title = "JotVeil editor test ${newId()}"
        val body = "Saved by the editor"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { root -> root.control("新建笔记")?.performClick() == true }
                await(scenario) { root ->
                    val titleField = root.views().filterIsInstance<EditText>().firstOrNull { it.hint == "标题" }
                    val bodyField = root.views().filterIsInstance<EditText>().firstOrNull { it.hint == "写下你的笔记" }
                    if (titleField == null || bodyField == null) return@await false
                    titleField.setText(title)
                    bodyField.setText(body)
                    root.control("保存")?.performClick() == true
                }
                await(scenario) { it.control("新建笔记") != null }
            }
            NoteStore(context).use { store ->
                assertEquals(null, store.notes().single { it.title == title }.category)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { root ->
                    root.tapListItem(title)
                }
                await(scenario) { root ->
                    root.views().filterIsInstance<EditText>().any { it.text.toString() == body }
                }
            }
        } finally {
            NoteStore(context).use { store ->
                store.notes().filter { it.title == title && it.body == body }.forEach { store.deleteNote(it.id) }
            }
        }
    }

    @Test
    fun folderShowsEqualWidthCardsWithATrailingThumbnail() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = Category(newId(), "Folder ${newId()}")
        val plainId = newId()
        val photoId = newId()
        val titles = listOf("Plain $plainId", "Photo $photoId")
        val newTitle = "Created in ${folder.id}"
        val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val png = try {
            image.eraseColor(android.graphics.Color.RED)
            ByteArrayOutputStream().use { output ->
                check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            image.recycle()
        }
        NoteStore(context).use { store ->
            try {
                store.saveCategory(folder)
                store.saveNote(Note(plainId, plainId, titles[0], category = folder.id), emptyList(), emptyList())
                store.saveNote(Note(photoId, photoId, titles[1], category = folder.id), emptyList(), listOf({ png }))
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    await(scenario) { root ->
                        val all = root.text("全部") ?: return@await false
                        assertTrue(all.isSelected)
                        root.text(folder.name)?.performClick() == true
                    }
                    await(scenario) { root ->
                        val list = root.views().filterIsInstance<RecyclerView>().firstOrNull() ?: return@await false
                        val plain = root.text(titles[0]) ?: return@await false
                        val photo = root.text(titles[1]) ?: return@await false
                        val plainCard = list.findContainingItemView(plain) ?: return@await false
                        val photoCard = list.findContainingItemView(photo) ?: return@await false
                        val thumbnail = photoCard.views().filterIsInstance<ImageView>().first { it.contentDescription == null }
                        if (thumbnail.drawable !is BitmapDrawable) return@await false
                        assertEquals(2, list.adapter!!.itemCount)
                        assertEquals(plainCard.width, photoCard.width)
                        assertEquals(View.GONE, plainCard.views().filterIsInstance<ImageView>()
                            .first { it.contentDescription == null }.visibility)
                        assertTrue(thumbnail.isShown && thumbnail.width > 0)
                        val textLocation = IntArray(2).also(photo::getLocationOnScreen)
                        val photoLocation = IntArray(2).also(thumbnail::getLocationOnScreen)
                        assertTrue(photoLocation[0] > textLocation[0])
                        root.control("新建笔记")?.performClick() == true
                    }
                    await(scenario) { root ->
                        val title = root.views().filterIsInstance<EditText>().firstOrNull { it.hint == "标题" }
                            ?: return@await false
                        assertTrue(root.views().none { it.contentDescription?.startsWith("选择文件夹") == true })
                        title.setText(newTitle)
                        root.control("保存")?.performClick() == true
                    }
                    await(scenario) { it.text(newTitle) != null }
                }
                assertEquals(folder.id, store.notes().single { it.title == newTitle }.category)
            } finally {
                store.deleteNote(plainId)
                store.deleteNote(photoId)
                store.deleteNotes(store.notes().filter { it.title == newTitle }.mapTo(mutableSetOf()) { it.id })
                store.deleteCategory(folder.id)
            }
        }
    }

    @Test
    fun pinsFoldersAndDeletesSelectedFoldersWithoutDeletingNotes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = newId().take(8)
        val first = Category(newId(), "A-$suffix")
        val second = Category(newId(), "Z-$suffix")
        val ids = setOf(first.id, second.id)
        val noteId = newId()
        NoteStore(context).use { store ->
            try {
                store.saveCategory(first)
                store.saveCategory(second)
                store.saveNote(Note(noteId, noteId, "Folder selection $suffix", category = second.id), emptyList(), emptyList())
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    await(scenario) { it.control("管理文件夹")?.performClick() == true }
                    await(scenario) { it.control("置顶 ${second.name}")?.performClick() == true }
                    await(scenario) { root ->
                        if (root.control("取消置顶 ${second.name}") == null) return@await false
                        val names = root.views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
                        assertTrue(names.indexOf(second.name) in 0 until names.indexOf(first.name))
                        root.control("返回")?.performClick() == true
                    }
                    await(scenario) { root ->
                        val names = root.views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
                        assertTrue(names.indexOf("全部") in 0 until names.indexOf(second.name))
                        assertTrue(names.indexOf(second.name) in 0 until names.indexOf(first.name))
                        root.control("管理文件夹")?.performClick() == true
                    }
                    await(scenario) { it.control("重命名文件夹 ${first.name}")?.performLongClick() == true }
                    await(scenario) { it.control("${second.name}，未选中")?.performClick() == true }
                    await(scenario) { root ->
                        assertTrue(root.text("已选 2 项") != null)
                        root.control("删除所选文件夹")?.performClick() == true
                    }
                    await(scenario) {
                        WindowInspector.getGlobalWindowViews().any { it.text("删除")?.performClick() == true }
                    }
                    await(scenario) { root ->
                        root.control("新建文件夹") != null && root.text(second.name) == null && root.text(first.name) == null
                    }
                }
                assertTrue(store.categories().none { it.id in ids })
                assertEquals(null, store.notes(noteId).single().category)
            } finally {
                store.deleteNote(noteId)
                store.deleteCategories(ids)
            }
        }
    }

    @Test
    fun selectsNotesToPinUnpinMoveAndDelete() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = newId().take(8)
        val source = Category(newId(), "Source-$suffix")
        val target = Category(newId(), "Target-$suffix")
        val older = newId()
        val newer = newId()
        val other = newId()
        val olderTitle = "Older-$suffix"
        val newerTitle = "Newer-$suffix"
        val otherTitle = "Other-$suffix"
        val ids = setOf(older, newer)
        NoteStore(context).use { store ->
            try {
                store.saveCategory(source)
                store.saveCategory(target)
                store.saveNote(Note(older, older, olderTitle, category = source.id, updated = 100L), emptyList(), emptyList())
                store.saveNote(Note(newer, newer, newerTitle, category = source.id, updated = 200L), emptyList(), emptyList())
                store.saveNote(Note(other, other, otherTitle, category = source.id, updated = 300L), emptyList(), emptyList())
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    var originalList: View? = null
                    var moved = false
                    var removed = 0
                    await(scenario) { it.text(source.name)?.performClick() == true }
                    await(scenario) { root ->
                        if (root.text(otherTitle) == null) return@await false
                        val list = root.views().filterIsInstance<RecyclerView>().single()
                        originalList = list
                        val card = list.findContainingItemView(root.text(otherTitle)!!)!!
                        val mask = (card.foreground as RippleDrawable)
                            .findDrawableByLayerId(android.R.id.mask) as GradientDrawable
                        assertTrue(card.clipToOutline && mask.cornerRadius > 0)
                        list.adapter!!.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) {
                                moved = true
                            }

                            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                                removed += itemCount
                            }
                        })
                        true
                    }
                    selectTwoNotes(scenario, olderTitle, newerTitle)
                    await(scenario) { root ->
                        val actions = listOf("置顶", "取消置顶", "移动", "删除").map {
                            root.control(it) as? ViewGroup ?: return@await false
                        }
                        if (actions.any { it.getChildAt(1).width == 0 }) return@await false
                        actions.forEach { action ->
                            val icon = action.getChildAt(0)
                            val label = action.getChildAt(1) as TextView
                            assertEquals(Gravity.CENTER_HORIZONTAL, label.gravity and Gravity.HORIZONTAL_GRAVITY_MASK)
                            assertTrue(kotlin.math.abs((icon.left + icon.right) - (label.left + label.right)) <= 2)
                        }
                        true
                    }
                    await(scenario) { it.control("置顶")?.performClick() == true }
                    await(scenario) { root ->
                        if (root.control("新建笔记") == null || root.text(otherTitle) == null || !moved) return@await false
                        val list = root.views().filterIsInstance<RecyclerView>().single()
                        if (list.hasPendingAdapterUpdates()) return@await false
                        assertTrue("批量置顶时应保留原来的列表", list === originalList)
                        assertEquals(listOf(newerTitle, olderTitle, otherTitle), list.cardTitles())
                        true
                    }
                    assertTrue(store.notes().filter { it.id in ids }.all { it.pinnedAt > 0L })
                    selectTwoNotes(scenario, olderTitle, newerTitle)
                    await(scenario) { it.control("取消置顶")?.performClick() == true }
                    await(scenario) { root ->
                        if (root.control("新建笔记") == null || root.text(otherTitle) == null) return@await false
                        val list = root.views().filterIsInstance<RecyclerView>().single()
                        !list.hasPendingAdapterUpdates() && list.cardTitles().firstOrNull() == otherTitle
                    }
                    selectTwoNotes(scenario, olderTitle, newerTitle)
                    await(scenario) { it.control("移动")?.performClick() == true }
                    await(scenario) { root ->
                        WindowInspector.getGlobalWindowViews().any { sheet ->
                            sheet !== root && sheet.text("已选 2 条笔记") != null &&
                                sheet.control("关闭移动面板")?.performClick() == true
                        }
                    }
                    await(scenario) { root ->
                        root.text("已选 2 条") != null && root.control("移动")?.performClick() == true
                    }
                    await(scenario) { root ->
                        WindowInspector.getGlobalWindowViews()
                            .any { it !== root && it.control("移动到${target.name}")?.performClick() == true }
                    }
                    await(scenario) { root ->
                        removed == 2 && root.text(otherTitle) != null && root.text(olderTitle) == null &&
                            root.text(target.name)?.performClick() == true
                    }
                    assertTrue(store.notes().filter { it.id in ids }.all { it.category == target.id && it.pinnedAt == 0L })
                    selectTwoNotes(scenario, olderTitle, newerTitle)
                    await(scenario) { it.control("删除")?.performClick() == true }
                    await(scenario) { root ->
                        WindowInspector.getGlobalWindowViews().any {
                            it !== root && it.findViewById<View>(android.R.id.button1)?.performClick() == true
                        }
                    }
                    await(scenario) { it.text("这个文件夹还没有笔记") != null }
                }
                assertTrue(store.notes().none { it.id in ids })
                assertEquals(otherTitle, store.notes(other).single().title)
            } finally {
                store.deleteNotes(ids + other)
                store.deleteCategories(setOf(source.id, target.id))
            }
        }
    }

    private fun selectTwoNotes(scenario: ActivityScenario<MainActivity>, first: String, second: String) {
        await(scenario) { it.tapListItem(first, longPress = true) }
        await(scenario) { it.tapListItem(second) }
        await(scenario) { it.text("已选 2 条") != null }
    }

    private fun View.tapListItem(value: String, longPress: Boolean = false): Boolean {
        val text = text(value) ?: return false
        val recycler = generateSequence(text.parent) { it.parent }
            .filterIsInstance<RecyclerView>().firstOrNull() ?: return false
        val card = recycler.findContainingItemView(text) ?: return false
        return if (longPress) card.performLongClick() else card.performClick()
    }

    private fun RecyclerView.cardTitles(): List<String> = List(adapter!!.itemCount) { index ->
        findViewHolderForAdapterPosition(index)?.itemView?.views()?.filterIsInstance<TextView>()
            ?.firstOrNull()?.text?.toString().orEmpty()
    }

    private fun await(scenario: ActivityScenario<MainActivity>, action: (View) -> Boolean) {
        repeat(100) {
            var complete = false
            scenario.onActivity { complete = action(it.window.decorView) }
            if (complete) return
            SystemClock.sleep(50)
        }
        error("Expected JotVeil screen or action was unavailable")
    }

    private fun View.text(value: String): TextView? =
        views().filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == value }

    private fun View.field(hint: String): EditText? =
        views().filterIsInstance<EditText>().firstOrNull { it.hint == hint }

    private fun View.control(description: String): View? =
        views().firstOrNull { it.isShown && it.contentDescription == description }

    private fun View.views(): Sequence<View> = sequence {
        yield(this@views)
        if (this@views is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).views())
        }
    }
}
