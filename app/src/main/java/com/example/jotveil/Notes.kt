package com.example.jotveil

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
internal const val MAX_IMAGES = 20
internal const val MAX_TITLE = 200
internal const val MAX_BODY = 100_000
internal const val MAX_CATEGORY = 60

internal fun newId(): String = UUID.randomUUID().toString()

internal fun checkedId(value: String): String {
    require(UUID.fromString(value).toString() == value)
    return value
}

internal fun InputStream.readLimited(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return out.toByteArray()
        require(count <= limit - out.size()) { "文件过大" }
        out.write(buffer, 0, count)
    }
}

internal fun digest(bytes: ByteArray): String =
    android.util.Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(bytes), android.util.Base64.NO_WRAP
    )

internal data class Category(val id: String, val name: String, val pinnedAt: Long = 0)

internal val folderOrder = compareByDescending<Category> { it.pinnedAt }
    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }

internal data class Attachment(val id: String, val hash: String)

internal data class Note(
    val id: String,
    val origin: String,
    val title: String = "",
    val body: String = "",
    val category: String? = null,
    val created: Long = System.currentTimeMillis(),
    val updated: Long = created,
    val images: List<Attachment> = emptyList(),
    val pinnedAt: Long = 0,
    val imageOffsets: List<Int>? = null
) {
    val inlineImageOffsets: List<Int>
        get() = imageOffsets ?: List(images.size) { body.length }

    fun encode(): ByteArray = JSONObject()
        .put("id", id)
        .put("origin", origin)
        .put("title", title)
        .put("body", body)
        .put("category", category ?: JSONObject.NULL)
        .put("created", created)
        .put("updated", updated)
        .put("pinnedAt", pinnedAt)
        .put("imageOffsets", imageOffsets?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("images", JSONArray().apply {
            images.forEach { put(JSONObject().put("id", it.id).put("hash", it.hash)) }
        })
        .toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray, allowRepeatedImages: Boolean = false): Note {
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            val images = json.getJSONArray("images").let { array ->
                require(array.length() <= MAX_IMAGES)
                List(array.length()) { index ->
                    val image = array.getJSONObject(index)
                    Attachment(checkedId(image.getString("id")), image.getString("hash").also {
                        require(it.length == 44 && android.util.Base64.decode(it, 0).size == 32)
                    })
                }
            }
            require(allowRepeatedImages || images.distinctBy { it.id }.size == images.size)
            val body = json.getString("body").also { require(it.length <= MAX_BODY) }
            val offsets = json.optJSONArray("imageOffsets")?.let { array ->
                require(array.length() == images.size)
                List(array.length()) { index ->
                    array.getInt(index).also { offset ->
                        require(offset in 0..body.length)
                        require(offset == 0 || offset == body.length ||
                            !(body[offset - 1].isHighSurrogate() && body[offset].isLowSurrogate()))
                        if (index > 0) require(offset >= array.getInt(index - 1))
                    }
                }
            }
            return Note(
                checkedId(json.getString("id")),
                checkedId(json.getString("origin")),
                json.getString("title").also { require(it.length <= MAX_TITLE) },
                body,
                if (json.isNull("category")) null else checkedId(json.getString("category")),
                json.getLong("created"),
                json.getLong("updated"),
                images,
                json.optLong("pinnedAt", 0L).also { require(it >= 0) },
                offsets
            )
        }
    }
}
