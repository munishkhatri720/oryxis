package dev.oryxisandroid

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import uniffi.oryxis_mobile.KeyModifiers
import uniffi.oryxis_mobile.ScreenCursorShape
import uniffi.oryxis_mobile.ScreenFrame
import uniffi.oryxis_mobile.TerminalKey
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A screen as the engine sent it, unpacked for drawing. */
class Screen(val frame: ScreenFrame, streamer: Streamer? = null) {
    /** Three to a cell: character and flags, text colour, background. */
    val cells = IntArray(frame.cells.size / Int.SIZE_BYTES).also {
        ByteBuffer.wrap(frame.cells).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(it)
    }
    val cols = frame.cols.toInt()
    val rows = frame.rows.toInt()

    init {
        streamer?.hide(cells, cols)
    }

    val isLight = Color.luminance(frame.background.toInt()) > 0.5f

    /** Accents by cell index. */
    val marks = frame.combining.associate { it.row.toInt() * cols + it.col.toInt() to it.marks }
}

/**
 * Draws a shell's screen and turns touch, the on-screen keyboard and a
 * hardware one into calls on its [Tab]. A plain view, because Compose has
 * no way to receive raw keyboard input.
 */
@SuppressLint("ViewConstructor") // Made in code, never from a layout.
class TerminalView(context: Context, private val settings: Settings, private val clipboard: Clipboard) : View(context) {
    interface Clipboard {
        fun copy(text: String)
        fun paste()
    }

    var tab: Tab? = null
        set(value) {
            if (field === value) return
            field = value
            screen = null
            composing = ""
            asked = null
            fit()
            invalidate()
        }

    private var screen: Screen? = null

    /** Also for what is being typed; the screen comes covered. */
    var streamer: Streamer? = null

    /** The lines as they are drawn, for the tests. */
    fun shown(): List<String> = screen?.run {
        (0 until rows).map { row ->
            (0 until cols).joinToString("") { String(Character.toChars(cells[(row * cols + it) * 3] and 0x1fffff)) }
        }
    }.orEmpty()

    /** What the keyboard is still composing; the server gets it whole. */
    private var composing = ""

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
        typeface = Typeface.createFromAsset(context.assets, "SauceCodeProNerdFont-Regular.ttf")
    }
    private val fill = Paint()
    private var cellWidth = 1f
    private var cellHeight = 1
    private var baseline = 0f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        measureFont()
    }

    private fun measureFont() {
        paint.textSize = settings.textSize.value * resources.displayMetrics.scaledDensity()
        cellWidth = paint.measureText("M")
        val metrics = paint.fontMetrics
        cellHeight = ceil(metrics.descent - metrics.ascent).toInt()
        baseline = -metrics.ascent
    }

    @Suppress("DEPRECATION") // Its replacement needs Android 14 to be exact.
    private fun android.util.DisplayMetrics.scaledDensity() = scaledDensity

    fun show(new: Screen) {
        screen = new
        invalidate()
    }

    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
    }

    // Size.

    private var asked: Pair<Int, Int>? = null
    private val fitNow = Runnable {
        val session = tab?.session?.value ?: return@Runnable
        if (width == 0 || height == 0) return@Runnable
        val size = (width / cellWidth).toInt() to height / cellHeight
        if (size == asked) return@Runnable
        asked = size
        session.resize(size.first.coerceAtMost(1000).toUShort(), size.second.coerceAtMost(1000).toUShort())
    }

    /** Ask the server for the size that fits, once the keyboard's own
     *  animation or a pinch has settled. */
    fun fit() {
        removeCallbacks(fitNow)
        postDelayed(fitNow, 80)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fit()

    override fun onDetachedFromWindow() {
        removeCallbacks(fitNow)
        super.onDetachedFromWindow()
    }

    // Drawing.

    private val run = StringBuilder()

    override fun onDraw(canvas: Canvas) {
        val screen = screen ?: return
        canvas.drawColor(screen.frame.background.toInt())
        for (row in 0 until screen.rows) {
            if (row * cellHeight >= height) break
            drawBackgrounds(canvas, screen, row)
            drawText(canvas, screen, row)
        }
        drawCursor(canvas, screen)
        drawScrollBar(canvas, screen)
    }

    private fun x(col: Int) = (col * cellWidth).roundToInt().toFloat()

    private fun fillCells(canvas: Canvas, row: Int, from: Int, until: Int, color: Int) {
        fill.color = color
        val top = (row * cellHeight).toFloat()
        canvas.drawRect(x(from), top, x(until), top + cellHeight, fill)
    }

    private fun drawBackgrounds(canvas: Canvas, screen: Screen, row: Int) {
        val plain = screen.frame.background.toInt()
        var from = 0
        var color = background(screen, row, 0)
        for (col in 1..screen.cols) {
            val next = if (col < screen.cols) background(screen, row, col) else 0
            if (col < screen.cols && next == color) continue
            if (color != plain) fillCells(canvas, row, from, col, color)
            from = col
            color = next
        }
    }

    private fun background(screen: Screen, row: Int, col: Int): Int {
        val at = (row * screen.cols + col) * 3
        return if (screen.cells[at] and SELECTED == 0) screen.cells[at + 2] else if (screen.isLight) LIGHT_SELECTION else SELECTION
    }

    private fun drawText(canvas: Canvas, screen: Screen, row: Int) {
        var from = 0
        var style = 0
        var color = 0
        run.setLength(0)
        for (col in 0 until screen.cols) {
            val at = (row * screen.cols + col) * 3
            val cell = screen.cells[at]
            val code = cell and CHARACTER
            val cellStyle = cell and STYLE
            val cellColor = screen.cells[at + 1]
            // Letters of the terminal font are drawn together. Anything a
            // fallback font may draw goes one by one, at its own cell.
            val simple = code in 0x20..0x7e && cell and WIDE == 0
            if (run.isNotEmpty() && (!simple || cellStyle != style || cellColor != color)) {
                drawRun(canvas, row, from, style, color)
            }
            if (!simple) {
                run.appendCodePoint(code)
                screen.marks[row * screen.cols + col]?.let(run::append)
                drawRun(canvas, row, col, cellStyle, cellColor, if (cell and WIDE != 0) 2 else 1)
                continue
            }
            if (run.isEmpty()) {
                if (code == ' '.code && cellStyle == 0) continue
                from = col
                style = cellStyle
                color = cellColor
            }
            run.append(code.toChar())
            val marks = screen.marks[row * screen.cols + col]
            if (marks != null) {
                run.append(marks)
                drawRun(canvas, row, from, style, color, col - from + 1)
            }
        }
        if (run.isNotEmpty()) drawRun(canvas, row, from, style, color)
    }

    private fun drawRun(canvas: Canvas, row: Int, col: Int, style: Int, color: Int, cells: Int = run.length) {
        paint.color = color
        paint.isFakeBoldText = style and BOLD != 0
        paint.textSkewX = if (style and ITALIC != 0) -0.2f else 0f
        val top = (row * cellHeight).toFloat()
        val left = col * cellWidth
        canvas.drawText(run, 0, run.length, left, top + baseline, paint)
        val thick = resources.displayMetrics.density
        fill.color = color
        if (style and UNDERLINE != 0) {
            val y = top + baseline + thick
            canvas.drawRect(left, y, left + cells * cellWidth, y + thick, fill)
        }
        if (style and STRIKE != 0) {
            val y = top + baseline * 0.68f
            canvas.drawRect(left, y, left + cells * cellWidth, y + thick, fill)
        }
        run.setLength(0)
    }

    private fun drawCursor(canvas: Canvas, screen: Screen) {
        val cursor = screen.frame.cursor ?: return
        val row = cursor.row.toInt()
        val col = cursor.col.toInt()
        val color = cursor.color.toInt()
        val at = (row * screen.cols + col) * 3
        if (at + 2 >= screen.cells.size) return
        val top = (row * cellHeight).toFloat()
        val bottom = top + cellHeight
        if (composing.isNotEmpty()) {
            run.setLength(0)
            val shown = streamer?.hide(composing) ?: composing
            run.append(shown)
            val cells = ceil(paint.measureText(shown) / cellWidth).toInt()
            fillCells(canvas, row, col, col + cells, screen.frame.background.toInt())
            drawRun(canvas, row, col, UNDERLINE, color, cells)
            return
        }
        val wide = screen.cells[at] and WIDE != 0
        val end = x(col + if (wide) 2 else 1)
        val thick = 2 * resources.displayMetrics.density
        fill.color = color
        when (cursor.shape) {
            ScreenCursorShape.BAR -> canvas.drawRect(x(col), top, x(col) + thick, bottom, fill)
            ScreenCursorShape.UNDERLINE -> canvas.drawRect(x(col), bottom - thick, end, bottom, fill)
            ScreenCursorShape.BLOCK -> {
                canvas.drawRect(x(col), top, end, bottom, fill)
                run.setLength(0)
                run.appendCodePoint(screen.cells[at] and CHARACTER)
                screen.marks[row * screen.cols + col]?.let(run::append)
                drawRun(canvas, row, col, screen.cells[at] and STYLE, screen.frame.background.toInt(), if (wide) 2 else 1)
            }
        }
    }

    private fun drawScrollBar(canvas: Canvas, screen: Screen) {
        val scrolled = screen.frame.scrolled.toFloat()
        if (scrolled == 0f) return
        val total = screen.frame.history.toFloat() + screen.rows
        val bar = (height * screen.rows / total).coerceAtLeast(24 * resources.displayMetrics.density)
        val top = (height - bar) * (1 - scrolled / screen.frame.history.toFloat())
        fill.color = if (screen.isLight) LIGHT_SCROLL_BAR else SCROLL_BAR
        canvas.drawRect(width - 3 * resources.displayMetrics.density, top, width.toFloat(), top + bar, fill)
    }

    // Touch.

    private fun col(x: Float) = (x / cellWidth).toInt().coerceIn(0, (screen?.cols ?: 1) - 1).toUShort()

    private fun row(y: Float) = (y / cellHeight).toInt().coerceIn(0, (screen?.rows ?: 1) - 1).toUShort()

    private var unscrolled = 0f

    private fun scrollBy(pixels: Float, x: Float, y: Float) {
        unscrolled += pixels / cellHeight
        val lines = unscrolled.toInt()
        if (lines == 0) return
        unscrolled -= lines
        tab?.session?.value?.scroll(lines, col(x), row(y))
    }

    private val scroller = OverScroller(context)
    private var flungTo = 0
    private var flungFrom = 0f to 0f

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val y = scroller.currY
        scrollBy((y - flungTo).toFloat(), flungFrom.first, flungFrom.second)
        flungTo = y
        postInvalidateOnAnimation()
    }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                unscrolled = 0f
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val tab = tab ?: return true
                if (tab.selecting.value) {
                    tab.clearSelection()
                } else {
                    tab.session.value?.tap(col(e.x), row(e.y))
                    showKeyboard()
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (tab?.selecting?.value != true) scrollBy(-dy, e2.x, e2.y)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (tab?.selecting?.value == true) return true
                flungTo = 0
                flungFrom = e2.x to e2.y
                scroller.fling(0, 0, 0, vy.toInt(), 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
                postInvalidateOnAnimation()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val tab = tab ?: return
                val session = tab.session.value ?: return
                if (pinch.isInProgress) return
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                session.selectWord(col(e.x), row(e.y))
                tab.selecting.value = true
            }
        },
    )

    private val pinch = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var size = 0f

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                size = settings.textSize.value
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                size = (size * detector.scaleFactor).coerceIn(Settings.SMALLEST, Settings.LARGEST)
                // Half points, so a pinch does not redraw for nothing.
                val rounded = (size * 2).roundToInt() / 2f
                if (rounded != settings.textSize.value) {
                    settings.setTextSize(rounded)
                    measureFont()
                    fit()
                    invalidate()
                }
                return true
            }
        },
    )

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downAt = 0f to 0f
    private var dragged = false

    // A tap opens the keyboard, which a screen reader does by focusing.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (pinch.isInProgress) return true
        gestures.onTouchEvent(event)
        // The detector goes quiet after a long press; the drag that extends
        // the selection starts right there.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            dragged = false
            downAt = event.x to event.y
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE && tab?.selecting?.value == true) {
            // Past a finger's tremble, so a still long press keeps its word.
            dragged = dragged || hypot(event.x - downAt.first, event.y - downAt.second) > slop
            if (dragged) tab?.session?.value?.extendSelection(col(event.x), row(event.y))
        }
        return true
    }

    // Keyboards.

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        // The one text class that every keyboard treats as "no guessing":
        // no corrections, no suggestions, nothing learned.
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        return Connection()
    }

    private inner class Connection : BaseInputConnection(this, false) {
        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            compose("")
            if (text.isNotEmpty()) tab?.text(text.toString())
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            compose(text.toString())
            return true
        }

        override fun finishComposingText(): Boolean {
            val text = composing
            compose("")
            if (text.isNotEmpty()) tab?.text(text)
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength.coerceAtMost(1000)) { tab?.key(TerminalKey.Backspace) }
            repeat(afterLength.coerceAtMost(1000)) { tab?.key(TerminalKey.Delete) }
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
            deleteSurroundingText(beforeLength, afterLength)

        override fun performEditorAction(actionCode: Int): Boolean {
            tab?.key(TerminalKey.Enter)
            return true
        }

        private fun compose(text: String) {
            if (text == composing) return
            composing = text
            invalidate()
        }
    }

    /** An accent waiting for the letter it goes on. */
    private var accent = 0

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val tab = tab ?: return super.onKeyDown(keyCode, event)
        val modifiers = KeyModifiers(event.isCtrlPressed, event.isAltPressed, event.isShiftPressed)
        if (event.isCtrlPressed && event.isShiftPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_C -> {
                    tab.session.value?.selectedText()?.let(clipboard::copy)
                    return true
                }
                KeyEvent.KEYCODE_V -> {
                    clipboard.paste()
                    return true
                }
            }
        }
        val named = namedKey(keyCode)
        if (named != null) {
            tab.key(named, modifiers)
            return true
        }
        val meta = event.metaState and KeyEvent.META_CTRL_MASK.inv()
        // The right Alt key writes characters on many layouts.
        val altGr = event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 && event.getUnicodeChar(meta) != 0
        val char = event.getUnicodeChar(if (altGr) meta else meta and KeyEvent.META_ALT_MASK.inv())
        if (char == 0) return super.onKeyDown(keyCode, event)
        if (char and KeyCharacterMap.COMBINING_ACCENT != 0) {
            accent = char and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        val whole = if (accent != 0) KeyCharacterMap.getDeadChar(accent, char).takeIf { it != 0 } ?: char else char
        accent = 0
        tab.text(
            String(Character.toChars(whole)),
            KeyModifiers(modifiers.ctrl, modifiers.alt && !altGr, shift = false),
        )
        return true
    }

    private companion object {
        // The engine's cell format (`terminal.rs`).
        const val CHARACTER = 0x1fffff
        const val BOLD = 1 shl 21
        const val ITALIC = 1 shl 22
        const val UNDERLINE = 1 shl 23
        const val STRIKE = 1 shl 24
        const val WIDE = 1 shl 25
        const val SELECTED = 1 shl 26
        const val STYLE = BOLD or ITALIC or UNDERLINE or STRIKE

        const val SELECTION = 0xFF2C5F57.toInt()
        const val LIGHT_SELECTION = 0xFFB5DDD3.toInt()
        const val SCROLL_BAR = 0x99FFFFFF.toInt()
        const val LIGHT_SCROLL_BAR = 0x80000000.toInt()
    }
}

fun namedKey(keyCode: Int): TerminalKey? = when (keyCode) {
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> TerminalKey.Enter
    KeyEvent.KEYCODE_TAB -> TerminalKey.Tab
    KeyEvent.KEYCODE_DEL -> TerminalKey.Backspace
    KeyEvent.KEYCODE_ESCAPE -> TerminalKey.Escape
    KeyEvent.KEYCODE_DPAD_UP -> TerminalKey.Up
    KeyEvent.KEYCODE_DPAD_DOWN -> TerminalKey.Down
    KeyEvent.KEYCODE_DPAD_LEFT -> TerminalKey.Left
    KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalKey.Right
    KeyEvent.KEYCODE_MOVE_HOME -> TerminalKey.Home
    KeyEvent.KEYCODE_MOVE_END -> TerminalKey.End
    KeyEvent.KEYCODE_PAGE_UP -> TerminalKey.PageUp
    KeyEvent.KEYCODE_PAGE_DOWN -> TerminalKey.PageDown
    KeyEvent.KEYCODE_INSERT -> TerminalKey.Insert
    KeyEvent.KEYCODE_FORWARD_DEL -> TerminalKey.Delete
    in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
        TerminalKey.Function((keyCode - KeyEvent.KEYCODE_F1 + 1).toUByte())
    else -> null
}
