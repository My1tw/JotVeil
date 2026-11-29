package com.example.jotveil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.ReplacementSpan
import android.text.style.UpdateAppearance

internal sealed interface EditorImage {
    data class Saved(val attachment: Attachment) : EditorImage
    data class Picked(val uri: Uri, val insertionId: String = newId()) : EditorImage
}

internal data class PositionedImage(val offset: Int, val image: EditorImage)

internal data class EditorBody(val text: String, val images: List<PositionedImage>) {
    fun toSpannable(makeSpan: (EditorImage) -> InlineImageSpan) = SpannableStringBuilder().apply {
        var position = 0
        images.forEach { (offset, image) ->
            append(text, position, offset)
            val start = length
            append(IMAGE_CHARACTER)
            setSpan(makeSpan(image), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            position = offset
        }
        append(text, position, text.length)
    }

    companion object {
        fun fromNote(note: Note) = EditorBody(
            note.body,
            note.inlineImageOffsets.zip(note.images) { offset, image ->
                PositionedImage(offset, EditorImage.Saved(image))
            }
        )

        fun fromEditor(text: Spanned): EditorBody {
            val body = StringBuilder()
            val images = mutableListOf<PositionedImage>()
            val spans = text.getSpans(0, text.length, InlineImageSpan::class.java)
                .associateBy { text.getSpanStart(it) }
            val generatedBreaks = text.getSpans(0, text.length, ImageLineBreak::class.java)
                .mapTo(hashSetOf()) { text.getSpanStart(it) }
            for (index in text.indices) {
                when {
                    text[index] == IMAGE_CHARACTER -> spans[index]?.let {
                        images.add(PositionedImage(body.length, it.image))
                    }
                    index !in generatedBreaks -> body.append(text[index])
                }
            }
            return EditorBody(body.toString(), images)
        }
    }
}

private const val IMAGE_CHARACTER = '\uFFFC'

internal class EditorSearchHighlight(private val background: Int, private val foreground: Int) :
    CharacterStyle(), UpdateAppearance {
    override fun updateDrawState(paint: TextPaint) {
        paint.bgColor = background
        paint.color = foreground
    }
}

internal fun Editable.highlightInEditor(query: String, background: Int, foreground: Int): Int? {
    getSpans(0, length, EditorSearchHighlight::class.java).forEach(::removeSpan)
    if (query.isEmpty()) return null
    val offsets = IntArray(length)
    val searchable = buildString {
        for (index in this@highlightInEditor.indices) {
            val char = this@highlightInEditor[index]
            if (char != IMAGE_CHARACTER && !isImageLineBreak(index)) {
                offsets[length] = index
                append(char)
            }
        }
    }
    var hit = searchable.indexOf(query, ignoreCase = true)
    val first = if (hit >= 0) offsets[hit] else null
    while (hit >= 0) {
        val end = hit + query.length
        var start = offsets[hit]
        for (index in hit until end) {
            if (index + 1 == end || offsets[index + 1] != offsets[index] + 1) {
                setSpan(EditorSearchHighlight(background, foreground), start, offsets[index] + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (index + 1 < end) start = offsets[index + 1]
            }
        }
        hit = searchable.indexOf(query, end, ignoreCase = true)
    }
    return first
}

internal class ImageLineBreak

internal fun Editable.imageAt(index: Int): InlineImageSpan? {
    if (index !in indices || this[index] != IMAGE_CHARACTER) return null
    return getSpans(index, index + 1, InlineImageSpan::class.java)
        .firstOrNull { getSpanStart(it) == index }
}

internal fun Editable.isImageLineBreak(index: Int): Boolean =
    index in indices && this[index] == '\n' &&
        getSpans(index, index + 1, ImageLineBreak::class.java).any { getSpanStart(it) == index }

internal fun Editable.ensureImageLines() {
    getSpans(0, length, ImageLineBreak::class.java).forEach { mark ->
        val index = getSpanStart(mark)
        if (index >= 0 && imageAt(index - 1) == null && imageAt(index + 1) == null) {
            delete(index, index + 1)
        }
    }
    val images = getSpans(0, length, InlineImageSpan::class.java)
    images.forEach { image ->
        val start = getSpanStart(image)
        if (start > 0 && this[start - 1] != '\n') insertImageLineBreak(start)
        val end = getSpanEnd(image)
        if (end >= 0 && (end == length || this[end] != '\n')) insertImageLineBreak(end)
    }
}

private fun Editable.insertImageLineBreak(index: Int) {
    val oldLength = length
    insert(index, "\n")
    if (length > oldLength) setSpan(ImageLineBreak(), index, index + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

internal fun editorCharacterCount(text: CharSequence): Long =
    text.codePoints().filter {
        it != IMAGE_CHARACTER.code && !Character.isWhitespace(it) && !Character.isSpaceChar(it)
    }.count()

internal class InlineImageSpan(
    val image: EditorImage,
    var width: Int,
    private val placeholderHeight: Int,
    private val radius: Float,
    private val gap: Int,
    private val background: Int,
    private val foreground: Int,
    private val labelSize: Float
) : ReplacementSpan() {
    var bitmap: Bitmap? = null
    var failed = false
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val clip = Path()

    init {
        contentDescription = "正文图片"
    }

    val horizontalInset: Int
        get() = gap.coerceAtMost((width - 1) / 2)

    fun displayHeight(): Int = bitmap?.let {
        (it.height.toLong() * (width - 2 * horizontalInset) / it.width).toInt().coerceAtLeast(1)
    }
        ?: placeholderHeight

    override fun getSize(
        paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?
    ): Int {
        fm?.apply {
            ascent = -displayHeight() - gap
            descent = gap
            top = ascent
            bottom = descent
        }
        return width
    }

    override fun draw(
        canvas: Canvas, text: CharSequence, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint
    ) {
        val image = bitmap
        bounds.set(x + horizontalInset, y - displayHeight().toFloat(), x + width - horizontalInset, y.toFloat())
        if (image == null) {
            brush.color = background
            canvas.drawRoundRect(bounds, radius, radius, brush)
            brush.color = foreground
            brush.textAlign = Paint.Align.CENTER
            brush.textSize = labelSize
            val caption = if (failed) "图片无法读取" else "正在加载图片"
            val baseline = bounds.centerY() - (brush.ascent() + brush.descent()) / 2f
            canvas.drawText(caption, bounds.centerX(), baseline, brush)
        } else {
            brush.color = android.graphics.Color.WHITE
            clip.rewind()
            clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
            val saved = canvas.save()
            canvas.clipPath(clip)
            canvas.drawBitmap(image, null, bounds, brush)
            canvas.restoreToCount(saved)
        }
    }
}
