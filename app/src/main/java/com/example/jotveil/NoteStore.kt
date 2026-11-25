package com.example.jotveil

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.ByteArrayOutputStream
import java.io.File

internal sealed interface NoteImageWrite {
    data class Existing(val attachment: Attachment) : NoteImageWrite
    data class New(val load: () -> ByteArray) : NoteImageWrite
}

internal class NoteStore(context: Context, keyAlias: String = "JotVeil.device.v1") : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "jotveil.db").absolutePath, null, 2
) {
    private val vault by lazy {
        VaultCrypto.device(File(context.noBackupFilesDir, "jotveil.db").exists(), keyAlias)
    }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE categories (id TEXT PRIMARY KEY, value BLOB NOT NULL, pinned BLOB)")
        db.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, origin TEXT NOT NULL, value BLOB NOT NULL)")
        db.execSQL("CREATE INDEX notes_origin ON notes(origin)")
        db.execSQL("""
            CREATE TABLE images (
                note TEXT NOT NULL REFERENCES notes(id) ON DELETE CASCADE,
                image TEXT NOT NULL,
                part INTEGER NOT NULL,
                value BLOB NOT NULL,
                PRIMARY KEY(note, image, part)
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) { "不支持的数据库版本" }
        db.execSQL("ALTER TABLE categories ADD COLUMN pinned BLOB")
    }

    fun <T> transaction(action: () -> T): T {
        // Initialize the key before SQLite can create the first database file.
        vault
        val db = writableDatabase
        db.beginTransaction()
        try {
            return action().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    fun categories(): List<Category> {
        val crypto = vault
        return readableDatabase.rawQuery("SELECT id, value, pinned FROM categories", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = crypto.open(cursor.getBlob(1), "category:$id").decodeToString()
                    val pinnedAt = if (cursor.isNull(2)) 0L else {
                        crypto.open(cursor.getBlob(2), "category-pin:$id").decodeToString().toLong()
                    }
                    add(Category(id, name, pinnedAt))
                }
            }.sortedWith(compareByDescending<Category> { it.pinnedAt }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
    }

    fun saveCategory(category: Category) {
        require(category.name.isNotBlank() && category.name.length <= MAX_CATEGORY)
        require(categories().none { it.id != category.id && it.name.equals(category.name, true) }) {
            "已有同名分类"
        }
        val values = ContentValues().apply {
            put("id", category.id)
            put("value", vault.seal(category.name.toByteArray(), "category:${category.id}"))
            if (category.pinnedAt == 0L) putNull("pinned") else {
                put("pinned", vault.seal(category.pinnedAt.toString().toByteArray(), "category-pin:${category.id}"))
            }
        }
        if (writableDatabase.update("categories", values, "id = ?", arrayOf(category.id)) == 0) {
            writableDatabase.insertOrThrow("categories", null, values)
        }
    }

    fun deleteCategory(id: String) = deleteCategories(setOf(id))

    fun deleteCategories(ids: Set<String>) = transaction {
        notes().filter { it.category in ids }.forEach {
            putNote(it.copy(category = null))
        }
        ids.forEach { writableDatabase.delete("categories", "id = ?", arrayOf(it)) }
    }

    fun notes(origin: String? = null): List<Note> {
        val crypto = vault
        val selection = if (origin == null) "" else " WHERE origin = ?"
        return readableDatabase.rawQuery(
            "SELECT id, value FROM notes$selection", origin?.let { arrayOf(it) }
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val note = Note.decode(crypto.open(cursor.getBlob(1), "note:${cursor.getString(0)}"))
                    check(note.id == cursor.getString(0))
                    add(note)
                }
            }.sortedWith(compareByDescending<Note> { it.pinnedAt }.thenByDescending { it.updated })
        }
    }

    fun putNote(note: Note) {
        val value = vault.seal(note.encode(), "note:${note.id}")
        val values = ContentValues().apply {
            put("id", note.id)
            put("origin", note.origin)
            put("value", value)
        }
        if (writableDatabase.update("notes", values, "id = ?", arrayOf(note.id)) == 0) {
            writableDatabase.insertOrThrow("notes", null, values)
        }
    }

    fun deleteNote(id: String) = deleteNotes(setOf(id))

    fun deleteNotes(ids: Set<String>) = transaction {
        ids.forEach { writableDatabase.delete("notes", "id = ?", arrayOf(it)) }
    }

    fun pinNotes(ids: Set<String>, pin: Boolean) = transaction {
        val timestamp = System.currentTimeMillis()
        updateNotes(ids) { note ->
            when {
                !pin -> note.copy(pinnedAt = 0)
                note.pinnedAt == 0L -> note.copy(pinnedAt = timestamp)
                else -> note
            }
        }
    }

    fun moveNotes(ids: Set<String>, category: String?) = transaction {
        require(category == null || categories().any { it.id == category }) { "文件夹已删除" }
        updateNotes(ids) { it.copy(category = category) }
    }

    private fun updateNotes(ids: Set<String>, transform: (Note) -> Note) {
        ids.forEach { id ->
            val note = writableDatabase.rawQuery("SELECT value FROM notes WHERE id = ?", arrayOf(id)).use { cursor ->
                if (cursor.moveToFirst()) Note.decode(vault.open(cursor.getBlob(0), "note:$id")) else null
            }
            if (note != null) {
                val updated = transform(note)
                if (updated != note) putNote(updated)
            }
        }
    }

    fun saveNote(note: Note, retained: List<Attachment>, inputs: List<() -> ByteArray>) =
        saveNote(note, retained.map { NoteImageWrite.Existing(it) } + inputs.map { NoteImageWrite.New(it) })

    fun saveNote(note: Note, images: List<NoteImageWrite>) = transaction {
        require(images.size <= MAX_IMAGES)
        require(note.imageOffsets == null || note.imageOffsets.size == images.size)
        require(note.category == null || categories().any { it.id == note.category }) { "分类已删除" }
        putNote(note.copy(images = emptyList(), imageOffsets = null))
        val keep = images.filterIsInstance<NoteImageWrite.Existing>().mapTo(hashSetOf()) { it.attachment.id }
        note.images.filter { it.id !in keep }.forEach {
            writableDatabase.delete("images", "note = ? AND image = ?", arrayOf(note.id, it.id))
        }
        val attachments = images.map { image ->
            when (image) {
                is NoteImageWrite.Existing -> image.attachment
                is NoteImageWrite.New -> {
                    val bytes = image.load()
                    Attachment(newId(), digest(bytes)).also { putImage(note.id, it, bytes) }
                }
            }
        }
        if (attachments.isNotEmpty()) putNote(note.copy(images = attachments))
    }

    fun putImage(note: String, image: Attachment, bytes: ByteArray) {
        require(bytes.isNotEmpty() && bytes.size <= MAX_IMAGE_BYTES)
        var offset = 0
        var part = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + IMAGE_PART_BYTES)
            val encrypted = vault.seal(bytes.copyOfRange(offset, end), "image:$note:${image.id}:$part")
            writableDatabase.insertOrThrow("images", null, ContentValues().apply {
                put("note", note)
                put("image", image.id)
                put("part", part)
                put("value", encrypted)
            })
            offset = end
            part++
        }
    }

    fun image(note: String, image: Attachment): ByteArray {
        val crypto = vault
        val output = ByteArrayOutputStream()
        readableDatabase.rawQuery(
            "SELECT part, value FROM images WHERE note = ? AND image = ? ORDER BY part",
            arrayOf(note, image.id)
        ).use { cursor ->
            var part = 0
            while (cursor.moveToNext()) {
                check(cursor.getInt(0) == part)
                val bytes = crypto.open(cursor.getBlob(1), "image:$note:${image.id}:$part")
                check(bytes.size <= MAX_IMAGE_BYTES - output.size())
                output.write(bytes)
                part++
            }
        }
        return output.toByteArray().also { check(it.isNotEmpty() && digest(it) == image.hash) }
    }

    companion object {
        private const val IMAGE_PART_BYTES = 256 * 1024
    }
}
