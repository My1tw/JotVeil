package com.example.jotveil

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteEditorTest {
    @Test
    fun savesAndReopensNoteThroughTheEditor() {
        val title = "JotVeil editor test ${newId()}"
        val body = "Saved by the editor"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { root -> root.text("新建笔记")?.performClick() == true }
                await(scenario) { root ->
                    val titleField = root.views().filterIsInstance<EditText>().firstOrNull { it.hint == "标题" }
                    val bodyField = root.views().filterIsInstance<EditText>().firstOrNull { it.hint == "写下你的笔记" }
                    if (titleField == null || bodyField == null) return@await false
                    titleField.setText(title)
                    bodyField.setText(body)
                    root.text("保存")?.performClick() == true
                }
                await(scenario) { it.text("新建笔记") != null }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario) { root ->
                    val row = root.text(title) ?: return@await false
                    val list = generateSequence(row.parent) { it.parent }
                        .filterIsInstance<android.widget.ListView>().firstOrNull() ?: return@await false
                    val position = list.getPositionForView(row)
                    list.performItemClick(row, position, list.adapter.getItemId(position))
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
        views().filterIsInstance<TextView>().firstOrNull { it.text.toString() == value }

    private fun View.views(): Sequence<View> = sequence {
        yield(this@views)
        if (this@views is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).views())
        }
    }
}
