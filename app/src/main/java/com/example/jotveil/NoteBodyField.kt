package com.example.jotveil

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.text.Editable
import android.text.Layout
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.appcompat.widget.AppCompatEditText
import kotlin.math.abs
import kotlin.math.roundToInt

internal class NoteBodyField(context: Context) : AppCompatEditText(context) {
    internal data class Caret(val offset: Int, val line: Int, val x: Float, val image: InlineImageSpan? = null)

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val cursorPadding = Rect()
    private var downX = 0f
    private var downY = 0f
    private var dragged = false
    private var caretBeforeTouch: Caret? = null
    private var blinkStart = 0L
    internal var tappedCaret: Caret? = null
        private set

    init {
        addTextChangedListener(object : TextWatcher {
            private var normalizing = false
            private var imageToDelete: InlineImageSpan? = null

            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {
                if (normalizing) return
                imageToDelete = null
                if (text is Editable && count == 1 && after == 0 &&
                    selectionStart == start + 1 && selectionEnd == selectionStart &&
                    text.isImageLineBreak(start)
                ) {
                    imageToDelete = text.imageAt(start - 1)
                }
            }

            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(text: Editable) {
                if (normalizing) return
                normalizing = true
                try {
                    imageToDelete?.let { image ->
                        val start = text.getSpanStart(image)
                        if (start >= 0) text.delete(start, text.getSpanEnd(image))
                    }
                    text.ensureImageLines()
                } finally {
                    imageToDelete = null
                    normalizing = false
                }
            }
        })
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                caretBeforeTouch = tappedCaret?.takeIf { it.image != null }
                downX = event.x
                downY = event.y
                dragged = false
            }
            MotionEvent.ACTION_MOVE ->
                dragged = dragged || abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop
        }
        val handled = super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_CANCEL ||
            event.actionMasked == MotionEvent.ACTION_MOVE && dragged
        ) {
            caretBeforeTouch?.let { previous ->
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                if ((cancelled || selectionStart == selectionEnd) && previous.offset in 0..length()) {
                    if (selectionStart != previous.offset || selectionEnd != previous.offset) {
                        setSelection(previous.offset)
                    }
                    tappedCaret = previous
                    invalidate()
                }
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP && !dragged && hasFocus() &&
            event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()
        ) {
            val caret = caretForTap(event.x, event.y)
            if (caret != null) {
                setSelection(caret.offset)
            }
            tappedCaret = caret
            blinkStart = SystemClock.uptimeMillis()
            invalidate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            caretBeforeTouch = null
        }
        return handled
    }

    private fun caretForTap(viewX: Float, viewY: Float): Caret? {
        val lines = layout ?: return null
        val content = text ?: return null
        val x = viewX + scrollX - totalPaddingLeft
        val y = (viewY + scrollY - totalPaddingTop).toInt()
        var line = lines.getLineForVertical(y)
        if ((x < 0 || x > lines.width) && content.imageAt(lines.getLineStart(line)) == null) {
            val radius = (10f * density).roundToInt()
            line = listOf(line - 1, line + 1).firstOrNull { candidate ->
                candidate in 0 until lines.lineCount &&
                    y in (lines.getLineTop(candidate) - radius)..(lines.getLineBottom(candidate) + radius) &&
                    content.imageAt(lines.getLineStart(candidate)) != null
            } ?: line
        }
        val start = lines.getLineStart(line)
        val end = lines.getLineEnd(line)
        val left = lines.getLineLeft(line)
        val right = lines.getLineRight(line)
        val rtl = lines.getParagraphDirection(line) < 0
        val image = content.imageAt(start)
        if (image != null) {
            val leftSide = x <= (left + right) / 2f
            val offset = if (leftSide != rtl) content.getSpanStart(image) else content.getSpanEnd(image)
            return imageCaret(lines, line, offset, image, leftSide)
        }
        val nearEnd = if (rtl) x <= left + 5f * density else x >= right - 5f * density
        if (line + 1 < lines.lineCount && end > start && content[end - 1] != '\n' && nearEnd) {
            return Caret(end, line, if (rtl) left else right)
        }
        return null
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (tappedCaret?.offset != selStart || selStart != selEnd) {
            tappedCaret = null
            blinkStart = SystemClock.uptimeMillis()
        }
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        tappedCaret = null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        tappedCaret = null
        invalidate()
        return super.onKeyDown(keyCode, event)
    }

    override fun onDraw(canvas: Canvas) {
        val lines = layout
        val cursor = textCursorDrawable
        val caret = if (hasFocus() && cursor != null && lines != null && selectionStart == selectionEnd) {
            tappedCaret?.takeIf {
                it.offset == selectionStart && it.line < lines.lineCount &&
                    it.offset in lines.getLineStart(it.line)..lines.getLineEnd(it.line)
            } ?: imageCaretAtSelection(lines)
        } else null
        if (isCursorVisible == (caret != null)) isCursorVisible = caret == null
        super.onDraw(canvas)
        if (caret == null || cursor == null || lines == null) return
        val blink = (SystemClock.uptimeMillis() - blinkStart) % 1_000L
        if (blink < 500L) {
            val bottom = if (caret.image == null) lines.getLineBottom(caret.line) else lines.getLineBaseline(caret.line)
            val top = caret.image?.let { bottom - it.displayHeight() } ?: lines.getLineTop(caret.line)
            val previousBounds = cursor.copyBounds()
            cursorPadding.setEmpty()
            cursor.getPadding(cursorPadding)
            val width = cursor.intrinsicWidth.takeIf { it > 0 } ?: (2f * density).roundToInt()
            val left = totalPaddingLeft + caret.x.roundToInt() - width / 2
            cursor.setBounds(left, totalPaddingTop + top - cursorPadding.top,
                left + width, totalPaddingTop + bottom + cursorPadding.bottom)
            cursor.draw(canvas)
            cursor.bounds = previousBounds
        }
        postInvalidateDelayed(if (blink < 500L) 500L - blink else 1_000L - blink)
    }

    private fun imageCaretAtSelection(lines: Layout): Caret? {
        val offset = selectionStart
        if (offset < 0) return null
        val line = lines.getLineForOffset(offset)
        val start = lines.getLineStart(line)
        val image = text?.imageAt(start) ?: return null
        val rtl = lines.getParagraphDirection(line) < 0
        return imageCaret(lines, line, offset, image, (offset == start) != rtl)
    }

    private fun imageCaret(lines: Layout, line: Int, offset: Int, image: InlineImageSpan, leftSide: Boolean): Caret {
        val gutterCenter = image.horizontalInset / 2f
        val x = if (leftSide) lines.getLineLeft(line) + gutterCenter else lines.getLineRight(line) - gutterCenter
        return Caret(offset, line, x, image)
    }
}
