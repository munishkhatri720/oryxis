package dev.oryxisandroid

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot
import uniffi.oryxis_mobile.DesktopButton
import uniffi.oryxis_mobile.DesktopChanges
import uniffi.oryxis_mobile.DesktopModifiers
import uniffi.oryxis_mobile.DesktopPointer
import uniffi.oryxis_mobile.DesktopTile
import uniffi.oryxis_mobile.TerminalKey

/** The desktop's picture, and the fingers and keys on it. */
class DesktopView(context: Context) : View(context) {
    var desktop: Desktop? = null

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = context.getString(R.string.desktop_picture)
    }

    // The picture, in the tiles the engine hands over.

    private val tiles = HashMap<Pair<Int, Int>, Bitmap>()

    /** The size of the desktop, 0 before the first picture. */
    private var deskWidth = 0
    private var deskHeight = 0

    /** The server gives the desktop another size when it is asked to. */
    var isResizable by mutableStateOf(false)
        private set

    fun show(changes: DesktopChanges) {
        isResizable = changes.resizable
        val (width, height) = changes.width.toInt() to changes.height.toInt()
        if (width != deskWidth || height != deskHeight) {
            tiles.clear()
            if (deskWidth == 0) {
                pointerX = width / 2f
                pointerY = height / 2f
            }
            deskWidth = width
            deskHeight = height
            movePointer(0f, 0f)
            showAll()
        }
        changes.pointer?.let { setPointer(it) }
        invalidate()
    }

    fun show(tile: DesktopTile, pixels: ByteArray) {
        val (width, height) = tile.width.toInt() to tile.height.toInt()
        // None when the desktop changed its size meanwhile.
        if (width == 0 || height == 0 || pixels.size != width * height * 4) return
        val at = tile.x.toInt() to tile.y.toInt()
        val bitmap = tiles[at]?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                it.setHasAlpha(false)
                tiles[at] = it
            }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
        invalidate()
    }

    // The part of it on the screen.

    private var zoom = 1f
    private var left = 0f
    private var top = 0f

    /** The zoom that shows all of it. */
    private val whole get() = minOf(width / deskWidth.coerceAtLeast(1).toFloat(), height / deskHeight.coerceAtLeast(1).toFloat())

    fun showAll() {
        zoom = whole
        settle()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val before = minOf(oldw / deskWidth.coerceAtLeast(1).toFloat(), oldh / deskHeight.coerceAtLeast(1).toFloat())
        if (zoom <= before * 1.01f) zoom = whole
        settle()
        followPointer()
    }

    /** Keep the desktop on the screen, in the middle where it is smaller. */
    private fun settle() {
        val least = whole
        zoom = zoom.coerceIn(least, maxOf(least, 1f) * 6)
        fun within(at: Float, room: Int, size: Float) =
            if (size <= room) (room - size) / 2 else at.coerceIn(room - size, 0f)
        left = within(left, width, deskWidth * zoom)
        top = within(top, height, deskHeight * zoom)
        invalidate()
    }

    private fun followPointer() {
        val margin = minOf(48 * density, width / 4f, height / 4f)
        val (x, y) = left + pointerX * zoom to top + pointerY * zoom
        left += x.coerceIn(margin, width - margin) - x
        top += y.coerceIn(margin, height - margin) - y
        settle()
    }

    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val place = RectF()

    override fun onDraw(canvas: Canvas) {
        for ((at, bitmap) in tiles) {
            val (x, y) = left + at.first * zoom to top + at.second * zoom
            place.set(x, y, x + bitmap.width * zoom, y + bitmap.height * zoom)
            if (place.right > 0 && place.bottom > 0 && x < width && y < height) {
                canvas.drawBitmap(bitmap, null, place, smooth)
            }
        }
        if (deskWidth > 0) drawPointer(canvas)
    }

    // The desktop's pointer.

    private var pointerX = 0f
    private var pointerY = 0f
    private var shape: DesktopPointer = DesktopPointer.Arrow
    private var shapePicture: Bitmap? = null

    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(0f, 16f)
        lineTo(4f, 12.5f)
        lineTo(6.5f, 18f)
        lineTo(9f, 17f)
        lineTo(6.6f, 11.6f)
        lineTo(11.5f, 11.5f)
        close()
    }
    private val inside = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    private fun setPointer(new: DesktopPointer) {
        shape = new
        shapePicture = (new as? DesktopPointer.Picture)?.run {
            val (w, h) = width.toInt() to height.toInt()
            if (w == 0 || h == 0 || rgba.size != w * h * 4) return@run null
            fun part(i: Int) = rgba[i].toInt() and 0xff
            val colors = IntArray(w * h) { Color.argb(part(it * 4 + 3), part(it * 4), part(it * 4 + 1), part(it * 4 + 2)) }
            Bitmap.createBitmap(colors, w, h, Bitmap.Config.ARGB_8888)
        }
    }

    private fun drawPointer(canvas: Canvas) {
        if (shape == DesktopPointer.Hidden || desktop?.relative == true) return
        // Large enough to see, however small the desktop is shown.
        val size = maxOf(zoom, density * 0.8f)
        canvas.save()
        canvas.translate(left + pointerX * zoom, top + pointerY * zoom)
        canvas.scale(size, size)
        val picture = shapePicture
        val drawn = shape
        if (picture != null && drawn is DesktopPointer.Picture) {
            canvas.drawBitmap(picture, -drawn.hotspotX.toFloat(), -drawn.hotspotY.toFloat(), smooth)
        } else {
            canvas.drawPath(arrow, inside)
            canvas.drawPath(arrow, outline)
        }
        canvas.restore()
    }

    private fun movePointer(dx: Float, dy: Float) {
        pointerX = (pointerX + dx).coerceIn(0f, (deskWidth - 1).coerceAtLeast(0).toFloat())
        pointerY = (pointerY + dy).coerceIn(0f, (deskHeight - 1).coerceAtLeast(0).toFloat())
    }

    private fun tellPointer() {
        desktop?.session?.value?.moveTo(pointerX.toInt().toUShort(), pointerY.toInt().toUShort())
        invalidate()
    }

    /** Movements under a pixel, kept for the next ones. */
    private var restX = 0f
    private var restY = 0f

    private fun pushPointer(dx: Float, dy: Float) {
        if (desktop?.relative == true) {
            restX += dx
            restY += dy
            desktop?.session?.value?.moveBy(restX.toInt(), restY.toInt())
            restX -= restX.toInt()
            restY -= restY.toInt()
            return
        }
        movePointer(dx, dy)
        followPointer()
        tellPointer()
    }

    private fun putPointer(x: Float, y: Float) {
        pointerX = 0f
        pointerY = 0f
        movePointer((x - left) / zoom, (y - top) / zoom)
        tellPointer()
    }

    // Fingers.

    private enum class Doing { Nothing, Moving, Dragging, Pinching, Scrolling, Panning, Done }

    private var doing = Doing.Nothing
    private var fingers = 0
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var startSpan = 0f
    private var lastSpan = 0f
    private var wheelX = 0f
    private var wheelY = 0f

    /** Where and when the last tap of the direct mode was: a second one next
     *  to it makes a double click only at the very same place. */
    private var tapX = 0f
    private var tapY = 0f
    private var tapAt = 0L

    private val onLongPress = Runnable {
        if (doing != Doing.Nothing || fingers != 1) return@Runnable
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (desktop?.touchpad?.value == true) {
            startDrag()
        } else {
            putPointer(downX, downY)
            desktop?.click(DesktopButton.RIGHT)
            doing = Doing.Done
        }
    }

    private fun startDrag() {
        doing = Doing.Dragging
        desktop?.session?.value?.button(DesktopButton.LEFT, true)
    }

    private fun endDrag() {
        if (doing == Doing.Dragging) desktop?.session?.value?.button(DesktopButton.LEFT, false)
        doing = Doing.Done
    }

    // Tap, drag and hold are the desktop's own; a screen reader cannot read
    // a picture either.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val touchpad = desktop?.touchpad?.value ?: return false
        // The middle of the fingers that stay, and how far apart they are.
        val gone = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val on = (0 until event.pointerCount).filter { it != gone }
        val x = on.map(event::getX).average().toFloat()
        val y = on.map(event::getY).average().toFloat()
        val span = on.map { hypot(event.getX(it) - x, event.getY(it) - y) }.average().toFloat() * 2

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                doing = Doing.Nothing
                fingers = 1
                wheelX = 0f
                wheelY = 0f
                postDelayed(onLongPress, ViewConfiguration.getLongPressTimeout().toLong())
                start(x, y, span)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(onLongPress)
                fingers = maxOf(fingers, event.pointerCount)
                if (doing == Doing.Moving) doing = Doing.Nothing
                start(x, y, span)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                lastX = x
                lastY = y
                lastSpan = span
                // The fingers that stay a moment longer do nothing more.
                if (doing != Doing.Nothing && doing != Doing.Dragging) doing = Doing.Done
            }
            MotionEvent.ACTION_MOVE -> {
                move(x, y, span, on.size, touchpad)
                lastX = x
                lastY = y
                lastSpan = span
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(onLongPress)
                if (doing == Doing.Nothing) tapped(event, touchpad)
                endDrag()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(onLongPress)
                endDrag()
            }
        }
        return true
    }

    private fun start(x: Float, y: Float, span: Float) {
        downX = x
        downY = y
        lastX = x
        lastY = y
        startSpan = span
        lastSpan = span
    }

    private fun move(x: Float, y: Float, span: Float, count: Int, touchpad: Boolean) {
        val far = hypot(x - downX, y - downY) > slop
        if (doing == Doing.Nothing) {
            doing = when {
                fingers == 1 && far && touchpad -> Doing.Moving
                fingers == 1 && far -> {
                    putPointer(downX, downY)
                    startDrag()
                    Doing.Dragging
                }
                fingers >= 3 && far -> Doing.Panning
                fingers == 2 && abs(span - startSpan) > slop * 2 -> Doing.Pinching
                fingers == 2 && far -> Doing.Scrolling
                else -> return
            }
            removeCallbacks(onLongPress)
        }
        val (dx, dy) = x - lastX to y - lastY
        when (doing) {
            Doing.Moving -> pushPointer(dx * SPEED / zoom, dy * SPEED / zoom)
            Doing.Dragging -> if (touchpad) pushPointer(dx * SPEED / zoom, dy * SPEED / zoom) else putPointer(x, y)
            Doing.Panning -> pan(dx, dy)
            Doing.Pinching -> if (count == 2) {
                val before = zoom
                zoom = (zoom * span / lastSpan.coerceAtLeast(1f)).coerceIn(whole, maxOf(whole, 1f) * 6)
                // What is between the fingers stays there.
                left = x - (lastX - left) * zoom / before
                top = y - (lastY - top) * zoom / before
                settle()
            }
            Doing.Scrolling -> {
                wheelY += dy * WHEEL / density
                wheelX -= dx * WHEEL / density
                turnWheel()
            }
            Doing.Nothing, Doing.Done -> Unit
        }
    }

    private fun pan(dx: Float, dy: Float) {
        left += dx
        top += dy
        settle()
    }

    private fun turnWheel() {
        val session = desktop?.session?.value ?: return
        // In quarters of a notch: a server that scrolls smoothly does.
        val vertical = wheelY.toInt() / 30 * 30
        if (vertical != 0) session.wheel(true, vertical.coerceIn(-1200, 1200).toShort())
        wheelY -= vertical
        val horizontal = wheelX.toInt() / 30 * 30
        if (horizontal != 0) session.wheel(false, horizontal.coerceIn(-1200, 1200).toShort())
        wheelX -= horizontal
    }

    private fun tapped(event: MotionEvent, touchpad: Boolean) {
        val desktop = desktop ?: return
        if (!touchpad) {
            val again = event.eventTime - tapAt < ViewConfiguration.getDoubleTapTimeout() * 2 &&
                hypot(downX - tapX, downY - tapY) < 24 * density
            if (!again) {
                tapX = downX
                tapY = downY
            }
            tapAt = event.eventTime
            putPointer(tapX, tapY)
        } else if (!desktop.relative) {
            // A tap before the first movement is where the arrow is drawn.
            tellPointer()
        }
        desktop.click(
            when (fingers) {
                1 -> DesktopButton.LEFT
                2 -> DesktopButton.RIGHT
                else -> DesktopButton.MIDDLE
            },
        )
    }

    // Keyboards.

    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        // As in the terminal: nothing guessed, nothing learned.
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        return Connection()
    }

    private inner class Connection : BaseInputConnection(this, false) {
        /** What the keyboard has not decided on yet; it shows it itself. */
        private var composing = ""

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            composing = ""
            if (text.isNotEmpty()) desktop?.text(text.toString())
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            composing = text.toString()
            return true
        }

        override fun finishComposingText(): Boolean {
            commitText(composing, 1)
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength.coerceAtMost(1000)) { desktop?.key(TerminalKey.Backspace) }
            repeat(afterLength.coerceAtMost(1000)) { desktop?.key(TerminalKey.Delete) }
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
            deleteSurroundingText(beforeLength, afterLength)

        override fun performEditorAction(actionCode: Int): Boolean {
            desktop?.key(TerminalKey.Enter)
            return true
        }
    }

    /** An accent waiting for the letter it goes on. */
    private var accent = 0

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val desktop = desktop ?: return super.onKeyDown(keyCode, event)
        val modifiers = DesktopModifiers(event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, event.isMetaPressed)
        namedKey(keyCode)?.let {
            desktop.key(it, modifiers)
            return true
        }
        val meta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK).inv()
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
        desktop.text(
            String(Character.toChars(whole)),
            // Shift is in the character already.
            modifiers.copy(alt = modifiers.alt && !altGr, shift = false),
        )
        return true
    }

    private companion object {
        /** CHOSEN: how much further the pointer goes than the finger. */
        const val SPEED = 1.4f

        /** CHOSEN: units of the wheel (120 to a notch) for each dp. */
        const val WHEEL = 4f
    }
}
