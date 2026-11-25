package com.example.jotveil

import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal data class RestoreResult(val notes: Int, val categories: Int)

internal class BackupArchive(private val store: NoteStore) {
    fun export(output: OutputStream, password: CharArray) = store.transaction {
        val categories = store.categories()
        val notes = store.notes()
        val salt = ByteArray(SALT_BYTES).apply { SecureRandom().nextBytes(this) }
        val crypto = crypto(password, salt)
        ZipOutputStream(output).use { zip ->
            fun write(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }

            fun writeSecret(name: String, bytes: ByteArray) = write(name, crypto.seal(bytes, name))

            write(SALT, salt)
            writeSecret(INDEX, JSONObject().put("categories", categories.size)
                .put("notes", notes.size).toString().toByteArray())
            categories.forEachIndexed { index, category ->
                writeSecret("categories/$index", JSONObject().put("id", category.id)
                    .put("name", category.name).put("pinnedAt", category.pinnedAt).toString().toByteArray())
            }
            notes.forEachIndexed { index, note ->
                writeSecret("notes/$index", note.encode())
                note.images.forEachIndexed { part, image ->
                    writeSecret("images/$index/$part", store.image(note.id, image))
                }
            }
        }
    }

    fun restore(file: File, password: CharArray): RestoreResult = ZipFile(file).use { zip ->
        val entries = zip.entries()
        fun read(name: String, limit: Int): ByteArray {
            require(entries.hasMoreElements())
            val entry = entries.nextElement()
            require(entry.name == name && entry.size in 0..limit.toLong())
            return zip.getInputStream(entry).use { it.readLimited(limit) }.also {
                require(it.size.toLong() == entry.size)
            }
        }

        val salt = read(SALT, SALT_BYTES)
        require(salt.size == SALT_BYTES)
        val crypto = crypto(password, salt)
        fun readSecret(name: String, limit: Int) = crypto.open(read(name, limit + 28), name)

        val index = JSONObject(readSecret(INDEX, 512).decodeToString())
        val categories = index.getInt("categories")
        val notes = index.getInt("notes")
        require(categories >= 0 && notes >= 0 && categories.toLong() + notes <= zip.size() - 2L)

        store.transaction {
            val existingCategories = store.categories().toMutableList()
            val categoryMap = mutableMapOf<String, String>()
            var addedCategories = 0
            repeat(categories) { position ->
                val json = JSONObject(readSecret("categories/$position", 1024).decodeToString())
                val id = checkedId(json.getString("id"))
                val name = json.getString("name")
                val pinnedAt = json.optLong("pinnedAt", 0L)
                require(name.isNotBlank() && name.length <= MAX_CATEGORY)
                require(pinnedAt >= 0)
                require(id !in categoryMap)
                val category = existingCategories.firstOrNull { it.name.equals(name, true) }
                    ?: Category(if (existingCategories.any { it.id == id }) newId() else id, name, pinnedAt)
                        .also {
                            store.saveCategory(it)
                            existingCategories.add(it)
                            addedCategories++
                        }
                categoryMap[id] = category.id
            }
            val seen = hashSetOf<String>()
            val used = store.notes().mapTo(hashSetOf()) { it.id }
            var addedNotes = 0
            repeat(notes) { position ->
                val source = Note.decode(readSecret("notes/$position", 1024 * 1024))
                require(seen.add(source.id))
                val note = source.copy(category = source.category?.let { categoryMap.getValue(it) })
                val duplicate = store.notes(note.origin).any { existing ->
                    existing.title == note.title && existing.body == note.body &&
                        existing.category == note.category &&
                        existing.inlineImageOffsets == note.inlineImageOffsets &&
                        existing.images.map { it.hash } == note.images.map { it.hash }
                }
                val id = if (note.id in used) newId() else note.id
                if (!duplicate) {
                    store.putNote(note.copy(id = id))
                    used.add(id)
                    addedNotes++
                }
                note.images.forEachIndexed { part, image ->
                    val bytes = readSecret("images/$position/$part", MAX_IMAGE_BYTES)
                    require(bytes.isNotEmpty() && digest(bytes) == image.hash)
                    if (!duplicate) store.putImage(id, image, bytes)
                }
            }
            require(!entries.hasMoreElements())
            RestoreResult(addedNotes, addedCategories)
        }
    }

    private fun crypto(password: CharArray, salt: ByteArray): VaultCrypto {
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try {
                VaultCrypto(SecretKeySpec(bytes, "AES"))
            } finally {
                bytes.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private const val SALT = "jotveil-v1.salt"
        private const val INDEX = "index"
        private const val SALT_BYTES = 16
    }
}
