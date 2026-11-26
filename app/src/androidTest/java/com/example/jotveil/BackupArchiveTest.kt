package com.example.jotveil

import android.content.Context
import android.content.ContextWrapper
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class BackupArchiveTest {
    @Test
    fun readsLegacyAndNewImageRowsWithoutChangingTheOriginalBytes() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val alias = newId()
            val directory = File(context.cacheDir, "image-storage-$alias").apply { mkdir() }
            val bytes = sampleImage()
            val legacyId = newId()
            val newNoteId = newId()
            val legacyImage = Attachment(newId(), digest(bytes))
            try {
                NoteStore(isolated(context, directory), alias).use { store ->
                    store.putNote(Note(legacyId, legacyId, images = listOf(legacyImage)))
                    val crypto = VaultCrypto.device(true, alias)
                    val chunkSize = 256 * 1024
                    val legacyStart = SystemClock.elapsedRealtime()
                    store.transaction {
                        for (offset in bytes.indices step chunkSize) {
                            val part = offset / chunkSize
                            val chunk = bytes.copyOfRange(offset, minOf(bytes.size, offset + chunkSize))
                            store.writableDatabase.insertOrThrow("images", null, ContentValues().apply {
                                put("note", legacyId)
                                put("image", legacyImage.id)
                                put("part", part)
                                put("value", crypto.seal(chunk, "image:$legacyId:${legacyImage.id}:$part"))
                            })
                        }
                    }
                    val legacyWrite = SystemClock.elapsedRealtime() - legacyStart
                    val newStart = SystemClock.elapsedRealtime()
                    val stored = store.saveNote(Note(newNoteId, newNoteId), emptyList(), listOf({ bytes })).single()
                    val newWrite = SystemClock.elapsedRealtime() - newStart
                    val legacyReadStart = SystemClock.elapsedRealtime()
                    assertArrayEquals(bytes, store.image(legacyId, legacyImage))
                    val legacyRead = SystemClock.elapsedRealtime() - legacyReadStart
                    val newReadStart = SystemClock.elapsedRealtime()
                    assertArrayEquals(bytes, store.image(newNoteId, stored))
                    val newRead = SystemClock.elapsedRealtime() - newReadStart
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                        putString("imageTiming", "${bytes.size} bytes, write $legacyWrite → $newWrite ms, " +
                            "read $legacyRead → $newRead ms")
                    })
                }
            } finally {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun transfersImagesWithIndependentKeysAndRollsBackTamperedArchive() {
        ActivityScenario.launch(MainActivity::class.java).use { verifyMigration() }
    }

    private fun verifyMigration() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = newId()
        val directory = File(context.cacheDir, "migration-test-$id").apply { mkdir() }
        val aliases = listOf("$id-source", "$id-target")
        val sourceContext = isolated(context, File(directory, "source"))
        val targetContext = isolated(context, File(directory, "target"))
        val password = "jotveil-test-password".toCharArray()
        val originalTitle = "JotVeil test private title $id"
        val originalBody = "JotVeil test private body $id"
        val group = Category(newId(), "Private category $id", pinnedAt = 123L)
        val bytes = sampleImage()
        val backup = File(directory, "backup.zip")
        try {
            NoteStore(sourceContext, aliases[0]).use { source ->
                source.saveCategory(group)
                val noteId = newId()
                val note = Note(noteId, noteId, title = originalTitle, body = originalBody, category = group.id,
                    pinnedAt = 234L, imageOffsets = listOf(3))
                source.saveNote(note, emptyList(), listOf({ bytes }))
                backup.outputStream().use { BackupArchive(source).export(it, password) }
            }
            val raw = File(sourceContext.noBackupFilesDir, "jotveil.db").readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(raw.contains(originalTitle))
            assertFalse(raw.contains(originalBody))
            assertFalse(raw.contains(group.name))
            assertFalse(raw.contains(bytes.copyOf(251).toString(Charsets.ISO_8859_1)))
            assertFalse(backup.readBytes().toString(Charsets.ISO_8859_1).contains(originalTitle))

            NoteStore(sourceContext, aliases[0]).use { reopened ->
                val note = reopened.notes().single()
                assertArrayEquals(bytes, reopened.image(note.id, note.images.single()))
            }
            NoteStore(targetContext, aliases[1]).use { target ->
                val restore = BackupArchive(target)
                val localId = newId()
                val local = Note(localId, localId, title = "Existing local note")
                target.saveNote(local, emptyList(), emptyList())
                val damaged = File(directory, "damaged.zip")
                ZipFile(backup).use { input ->
                    ZipOutputStream(damaged.outputStream()).use { output ->
                        input.entries().asSequence().forEach { entry ->
                            output.putNextEntry(ZipEntry(entry.name))
                            val data = input.getInputStream(entry).use { it.readBytes() }
                            if (entry.name.startsWith("images/")) data[12] = (data[12].toInt() xor 1).toByte()
                            output.write(data)
                            output.closeEntry()
                        }
                    }
                }
                assertTrue(runCatching { restore.restore(backup, "wrong-password".toCharArray()) }.isFailure)
                assertTrue(runCatching { restore.restore(damaged, password) }.isFailure)
                assertEquals(listOf(local), target.notes())
                assertEquals(emptyList<Category>(), target.categories())

                assertEquals(RestoreResult(1, 1), restore.restore(backup, password))
                assertEquals(listOf(group), target.categories())
                assertEquals(RestoreResult(0, 0), restore.restore(backup, password))
                val imported = target.notes().single { it.id != localId }
                assertEquals(originalTitle, imported.title)
                assertEquals(originalBody, imported.body)
                assertEquals(group.id, imported.category)
                assertEquals(234L, imported.pinnedAt)
                assertEquals(listOf(3), imported.imageOffsets)
                assertArrayEquals(bytes, target.image(imported.id, imported.images.single()))

                target.putNote(imported.copy(title = "edited"))
                assertEquals(RestoreResult(1, 0), restore.restore(backup, password))
                assertEquals(RestoreResult(0, 0), restore.restore(backup, password))
                assertEquals(setOf(originalTitle, "edited", local.title), target.notes().map { it.title }.toSet())
                target.deleteCategory(group.id)
                assertTrue(target.notes().all { it.category == null })
                target.deleteNote(imported.id)
                assertEquals(setOf(originalTitle, local.title), target.notes().map { it.title }.toSet())
            }
        } finally {
            password.fill('\u0000')
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            aliases.forEach(keys::deleteEntry)
            directory.deleteRecursively()
        }
    }

    private fun isolated(context: Context, path: File): Context = object : ContextWrapper(context) {
        override fun getNoBackupFilesDir(): File = path.apply { mkdirs() }
    }

    private fun sampleImage(): ByteArray {
        val side = 1024
        val random = java.util.Random(7)
        val pixels = IntArray(side * side) { random.nextInt() or 0xff000000.toInt() }
        val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        return try {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray().also { check(it.size > 2 * 1024 * 1024) }
        } finally {
            bitmap.recycle()
        }
    }
}
