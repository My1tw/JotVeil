package com.example.jotveil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan

internal sealed interface EditorImage {
    data class Saved(val attachment: Attachment) : EditorImage
    data class Picked(val uri: Uri) : EditorImage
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
            var position = 0
            text.getSpans(0, text.length, InlineImageSpan::class.java)
                .sortedBy { text.getSpanStart(it) }
                .forEach { span ->
                    val start = text.getSpanStart(span)
                    val end = text.getSpanEnd(span)
                    if (start >= position && end == start + 1 && text[start] == IMAGE_CHARACTER) {
                        body.append(text.subSequence(position, start).filterNot { it == IMAGE_CHARACTER })
                        images.add(PositionedImage(body.length, span.image))
                        position = end
                    }
                }
            body.append(text.subSequence(position, text.length).filterNot { it == IMAGE_CHARACTER })
            return EditorBody(body.toString(), images)
        }
    }
}

private const val IMAGE_CHARACTER = '\uFFFC'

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

    private fun scale(image: Bitmap): Float = minOf(
        width.toFloat() / image.width,
        (width * 1.15f) / image.height
    )

    private fun height(): Int = bitmap?.let { (it.height * scale(it)).toInt().coerceAtLeast(1) }
        ?: placeholderHeight

    override fun getSize(
        paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?
    ): Int {
        fm?.apply {
            ascent = -height() - gap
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
        val displayWidth = image?.let { it.width * scale(it) } ?: width.toFloat()
        val left = x + (width - displayWidth) / 2f
        bounds.set(left, y - height().toFloat(), left + displayWidth, y.toFloat())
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
