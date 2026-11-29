package com.lunaexplorer.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalRenderer
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class NativeTerminalView(
    context: Context,
    private val input: (String) -> Unit,
    private val reply: (ByteArray) -> Unit,
    directory: (String) -> Unit,
    private val sizeChanged: (Int, Int) -> Unit,
    private val onTap: () -> Unit,
    private val cancelKeyboardRequest: () -> Unit,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = (14 * resources.displayMetrics.density).roundToInt().toFloat()
    }
    private val renderer = TerminalRenderer(paint.textSize.toInt(), paint.typeface)
    val cellWidth get() = renderer.fontWidth.coerceAtLeast(1f)
    val cellHeight get() = renderer.fontLineSpacing.coerceAtLeast(1)
    private val fontInset get() = cellHeight + ceil(paint.ascent()).toInt()
    var emulator: TerminalEmulator? = null
        private set
    var disableSuggestions = true
        set(value) {
            if (field == value) return
            finishComposition()
            currentInputConnection = null
            field = value
        }
    var currentInputConnection: TerminalInputConnection? = null
        private set
    var composition = ""
        private set
    private var closed = false
    private var topRow = 0
    private data class Cell(val column: Int, val row: Int) : Comparable<Cell> {
        override fun compareTo(other: Cell) = compareValuesBy(this, other, Cell::row, Cell::column)
    }
    private var anchor: Cell? = null
    private var extent: Cell? = null
    private var draggingSelection = false
    private var mouseAnchor: Cell? = null
    private var mouseReporting = false
    private var scrollRemainder = 0f
    private var deadKey = 0
    private val directories = TerminalDirectoryReports(directory)
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private var changePosted = false
    private val reportChange = Runnable {
        changePosted = false
        if (isAttachedToWindow && accessibility.isEnabled) sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    val visibleText: String get() = emulator?.let {
        it.screen.getSelectedText(0, topRow, it.mColumns - 1, topRow + it.mRows - 1)
    }.orEmpty()

    val selectedText: String get() {
        val first = anchor ?: return ""
        val last = extent ?: return ""
        val start = minOf(first, last)
        val end = maxOf(first, last)
        return emulator?.screen?.getSelectedText(start.column, start.row, end.column, end.row).orEmpty()
    }

    private val output = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {
            if (!closed) reply(data.copyOfRange(offset, offset + count))
        }
        override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
        // The shell cannot read or write the clipboard. Copy and Paste are explicit toolbar actions.
        override fun onCopyTextToClipboard(text: String?) = Unit
        override fun onPasteTextFromClipboard() = Unit
        override fun onBell() = Unit
        override fun onColorsChanged() { invalidate() }
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scrollRemainder = 0f
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (anchor == null) performClick() else {
                anchor = null
                extent = null
                invalidate()
            }
            return true
        }
        override fun onLongPress(e: MotionEvent) { selectWord(e) }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            scrollRemainder += distanceY / cellHeight
            val rows = scrollRemainder.toInt()
            scrollRemainder -= rows
            scrollRows(rows)
            return true
        }
    })

    init {
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        contentDescription = "Terminal"
        val inset = (4 * resources.displayMetrics.density).roundToInt()
        setPadding(inset, inset, inset, inset)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val width = w - paddingLeft - paddingRight
        val height = h - paddingTop - paddingBottom - fontInset
        if (closed || width < cellWidth * 2 || height < cellHeight) return
        val columns = (width / cellWidth).toInt().coerceIn(2, 1000)
        val rows = (height / cellHeight).coerceIn(2, 1000)
        val current = emulator
        if (current == null) {
            val defaults = TerminalColors.COLOR_SCHEME.mDefaultColors
            defaults[TextStyle.COLOR_INDEX_BACKGROUND] = BACKGROUND
            defaults[TextStyle.COLOR_INDEX_FOREGROUND] = FOREGROUND
            defaults[TextStyle.COLOR_INDEX_CURSOR] = FOREGROUND
            emulator = TerminalEmulator(output, columns, rows, cellWidth.roundToInt(), cellHeight, 10000, TerminalClient)
        } else {
            if (columns == current.mColumns && rows == current.mRows) return
            current.resize(columns, rows, cellWidth.roundToInt(), cellHeight)
            topRow = 0
            anchor = null
            extent = null
        }
        sizeChanged(columns, rows)
        invalidate()
    }

    fun append(bytes: ByteArray) {
        val term = emulator ?: return
        val screen = term.screen
        term.append(bytes, bytes.size)
        directories.accept(bytes)
        if (screen !== term.screen) {
            topRow = 0
            anchor = null
            extent = null
        } else {
            val scrolled = term.scrollCounter
            val oldest = -term.screen.activeTranscriptRows
            if (topRow < 0) topRow = (topRow - scrolled).coerceIn(oldest, 0)
            anchor = anchor?.let { it.copy(row = it.row - scrolled).takeIf { cell -> cell.row >= oldest } }
            extent = extent?.let { it.copy(row = it.row - scrolled).takeIf { cell -> cell.row >= oldest } }
            if (anchor == null || extent == null) { anchor = null; extent = null }
        }
        term.clearScrollCounter()
        postInvalidateOnAnimation()
        if (isAttachedToWindow && accessibility.isEnabled && !changePosted) {
            changePosted = postDelayed(reportChange, 100)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val term = emulator
        canvas.drawColor(term?.mColors?.mCurrentColors?.get(TextStyle.COLOR_INDEX_BACKGROUND) ?: BACKGROUND)
        if (term == null) return
        canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        val first = anchor
        val last = extent
        val start = if (first != null && last != null) minOf(first, last) else null
        val end = if (first != null && last != null) maxOf(first, last) else null
        val blink = hasWindowFocus() && isFocused && topRow == 0 && isShown && term.isCursorEnabled
        term.setCursorBlinkingEnabled(blink)
        val phase = SystemClock.uptimeMillis() % 1000
        term.setCursorBlinkState(phase < 500)
        renderer.render(term, canvas, topRow, start?.row ?: Int.MIN_VALUE, end?.row ?: Int.MIN_VALUE,
            start?.column ?: -1, end?.column ?: -1)
        if (composition.isNotEmpty() && topRow == 0) {
            val x = term.cursorCol * cellWidth
            val baseline = ((term.cursorRow + 1) * cellHeight).toFloat()
            paint.color = term.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]
            canvas.drawRect(x, baseline + paint.ascent(), x + paint.measureText(composition), baseline + paint.descent(), paint)
            paint.color = term.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND]
            paint.isUnderlineText = true
            canvas.drawText(composition, x, baseline, paint)
        }
        canvas.restore()
        if (blink) postInvalidateDelayed(500 - phase % 500)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (closed) return null
        outAttrs.inputType = if (disableSuggestions) InputType.TYPE_NULL else
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        outAttrs.initialSelStart = composition.length
        outAttrs.initialSelEnd = composition.length
        // The IME can close its previous editor after the replacement has started composing.
        lateinit var next: TerminalInputConnection
        next = TerminalInputConnection(this,
            onText = { if (currentInputConnection === next) type(it) },
            onComposition = {
                if (currentInputConnection === next) {
                    composition = it
                    invalidate()
                }
            },
            onKey = { currentInputConnection === next && dispatchKeyEvent(it) },
        )
        currentInputConnection = next
        if (composition.isNotEmpty()) next.setComposingText(composition, 1)
        return next
    }

    fun finishComposition() { currentInputConnection?.finishComposingText() }

    private fun type(text: String) {
        if (closed) return
        if (topRow != 0 || anchor != null) {
            topRow = 0
            anchor = null
            extent = null
            invalidate()
        }
        input(text)
    }

    fun sendKeyCode(keyCode: Int, modifiers: Int = 0): Boolean {
        val term = emulator ?: return false
        val code = KeyHandler.getCode(keyCode, modifiers, term.isCursorKeysApplicationMode, term.isKeypadApplicationMode)
            ?: return false
        type(code)
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (closed || keyCode == KeyEvent.KEYCODE_BACK || KeyEvent.isModifierKey(keyCode) || event.isSystem) {
            return super.onKeyDown(keyCode, event)
        }
        finishComposition()
        if (event.isShiftPressed && emulator?.isAlternateBufferActive == false &&
            (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN)) {
            val page = requireNotNull(emulator).mRows
            scrollRows(if (keyCode == KeyEvent.KEYCODE_PAGE_UP) -page else page)
            return true
        }
        val alt = event.isAltPressed && event.metaState and KeyEvent.META_ALT_RIGHT_ON == 0
        var modifiers = 0
        if (alt) modifiers = modifiers or KeyHandler.KEYMOD_ALT
        if (event.isCtrlPressed) modifiers = modifiers or KeyHandler.KEYMOD_CTRL
        if (event.isShiftPressed) modifiers = modifiers or KeyHandler.KEYMOD_SHIFT
        if (event.isNumLockOn) modifiers = modifiers or KeyHandler.KEYMOD_NUM_LOCK
        if (sendKeyCode(keyCode, modifiers)) return true
        var meta = event.metaState and KeyEvent.META_CTRL_MASK.inv()
        if (alt) meta = meta and KeyEvent.META_ALT_MASK.inv()
        var code = event.getUnicodeChar(meta)
        if (code == 0) return super.onKeyDown(keyCode, event)
        if (code and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadKey = code and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (deadKey != 0) {
            val combined = KeyCharacterMap.getDeadChar(deadKey, code)
            if (combined == 0) type(String(Character.toChars(deadKey))) else code = combined
            deadKey = 0
        }
        if (event.isCtrlPressed) code = controlCode(code)
        type((if (alt) "\u001b" else "") + String(Character.toChars(code)))
        return true
    }

    private fun cell(event: MotionEvent): Cell {
        val term = requireNotNull(emulator)
        return Cell(((event.x - paddingLeft) / cellWidth).toInt().coerceIn(0, term.mColumns - 1),
            ((event.y - paddingTop - fontInset) / cellHeight).toInt().coerceIn(0, term.mRows - 1) + topRow)
    }

    private fun selectWord(event: MotionEvent) {
        val term = emulator ?: return
        val cell = cell(event)
        var left = cell.column
        var right = cell.column
        fun occupied(column: Int) = term.screen.getSelectedText(column, cell.row, column, cell.row).isNotEmpty()
        if (occupied(left)) {
            while (left > 0 && occupied(left - 1)) left--
            while (right + 1 < term.mColumns && occupied(right + 1)) right++
        }
        anchor = cell.copy(column = left)
        extent = cell.copy(column = right)
        draggingSelection = true
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val term = emulator ?: return false
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            cancelKeyboardRequest()
            draggingSelection = false
            mouseReporting = term.isMouseTrackingActive && event.buttonState and MotionEvent.BUTTON_SECONDARY == 0
            mouseAnchor = if (!mouseReporting && event.isFromSource(InputDevice.SOURCE_MOUSE) &&
                event.buttonState and MotionEvent.BUTTON_PRIMARY != 0) cell(event) else null
        }
        if (event.buttonState and MotionEvent.BUTTON_SECONDARY != 0 &&
            (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_BUTTON_PRESS)) {
            selectWord(event)
            return true
        }
        if (mouseReporting) {
            val cell = cell(event)
            when (action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    term.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, cell.column + 1, cell.row + 1, action == MotionEvent.ACTION_DOWN)
                MotionEvent.ACTION_MOVE -> term.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, cell.column + 1, cell.row + 1, true)
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mouseReporting = false
            return true
        }
        val down = mouseAnchor
        if (action == MotionEvent.ACTION_MOVE && !draggingSelection && down != null && down != cell(event)) {
            anchor = down
            draggingSelection = true
        }
        if (draggingSelection) {
            if (action == MotionEvent.ACTION_MOVE) {
                extent = cell(event)
                invalidate()
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                draggingSelection = false
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                try { gestures.onTouchEvent(cancel) } finally { cancel.recycle() }
            }
            return true
        }
        return gestures.onTouchEvent(event) || super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (emulator != null && event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS &&
            event.actionButton == MotionEvent.BUTTON_SECONDARY) {
            selectWord(event)
            return true
        }
        if (emulator != null && event.actionMasked == MotionEvent.ACTION_SCROLL &&
            event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            val delta = (-event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 3).roundToInt().coerceIn(-100, 100)
            val term = requireNotNull(emulator)
            if (term.isMouseTrackingActive) {
                val cell = cell(event)
                val button = if (delta < 0) TerminalEmulator.MOUSE_WHEELUP_BUTTON else TerminalEmulator.MOUSE_WHEELDOWN_BUTTON
                repeat(kotlin.math.abs(delta)) { term.sendMouseEvent(button, cell.column + 1, cell.row + 1, true) }
            } else scrollRows(delta)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun scrollRows(delta: Int): Boolean {
        val term = emulator ?: return false
        if (term.isAlternateBufferActive) {
            val key = if (delta < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
            repeat(kotlin.math.abs(delta).coerceAtMost(100)) { sendKeyCode(key) }
            return delta != 0
        }
        val next = (topRow + delta).coerceIn(-term.screen.activeTranscriptRows, 0)
        if (next == topRow) return false
        topRow = next
        invalidate()
        if (accessibility.isEnabled) sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val text = visibleText
        if (text.isNotBlank()) {
            info.contentDescription = null
            info.hintText = contentDescription
            info.text = text
        }
        val term = emulator ?: return
        info.isScrollable = term.screen.activeTranscriptRows > 0
        if (topRow < 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (topRow > -term.screen.activeTranscriptRows) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val page = emulator?.mRows ?: return super.performAccessibilityAction(action, arguments)
        return when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scrollRows(page)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scrollRows(-page)
            else -> super.performAccessibilityAction(action, arguments)
        }
    }

    override fun onDetachedFromWindow() {
        cancelKeyboardRequest()
        removeCallbacks(reportChange)
        changePosted = false
        super.onDetachedFromWindow()
    }

    fun release() {
        closed = true
        currentInputConnection = null
        composition = ""
        emulator = null
        removeCallbacks(reportChange)
    }

    companion object {
        private val BACKGROUND = 0xff111318.toInt()
        private val FOREGROUND = 0xffe2e2e9.toInt()
    }
}

// Termux's fallback logger writes raw control sequences to logcat when it has no client.
private object TerminalClient : TerminalSessionClient {
    override fun onTextChanged(session: TerminalSession?) = Unit
    override fun onTitleChanged(session: TerminalSession?) = Unit
    override fun onSessionFinished(session: TerminalSession?) = Unit
    override fun onCopyTextToClipboard(session: TerminalSession?, text: String?) = Unit
    override fun onPasteTextFromClipboard(session: TerminalSession?) = Unit
    override fun onBell(session: TerminalSession?) = Unit
    override fun onColorsChanged(session: TerminalSession?) = Unit
    override fun onTerminalCursorStateChange(state: Boolean) = Unit
    override fun getTerminalCursorStyle(): Int? = null
    override fun logError(tag: String?, message: String?) = Unit
    override fun logWarn(tag: String?, message: String?) = Unit
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, error: Exception?) = Unit
    override fun logStackTrace(tag: String?, error: Exception?) = Unit
}

// OSC 7 is not exposed by the emulator. A directory report may span several PTY reads.
private class TerminalDirectoryReports(private val directory: (String) -> Unit) {
    private enum class State { TEXT, ESCAPE, OSC, SEVEN, PATH, PATH_ESCAPE, IGNORE, IGNORE_ESCAPE }
    private var state = State.TEXT
    private val path = ByteArrayOutputStream()

    fun accept(bytes: ByteArray) {
        for (byte in bytes) {
            val code = byte.toInt() and 255
            if (code == 24 || code == 26) { state = State.TEXT; continue }
            state = when (state) {
                State.TEXT -> if (code == 27) State.ESCAPE else State.TEXT
                State.ESCAPE -> when (code) {
                    93 -> State.OSC
                    80, 88, 94, 95 -> State.IGNORE
                    27 -> State.ESCAPE
                    else -> State.TEXT
                }
                State.OSC -> when (code) {
                    55 -> State.SEVEN
                    7 -> State.TEXT
                    27 -> State.IGNORE_ESCAPE
                    else -> State.IGNORE
                }
                State.SEVEN -> if (code == 59) { path.reset(); State.PATH } else if (code == 7) State.TEXT else State.IGNORE
                State.PATH -> when {
                    code == 7 -> { directory(path.toString("UTF-8")); State.TEXT }
                    code == 27 -> State.PATH_ESCAPE
                    path.size() >= 8192 -> State.IGNORE
                    else -> { path.write(code); State.PATH }
                }
                State.PATH_ESCAPE -> if (code == 92) { directory(path.toString("UTF-8")); State.TEXT } else State.IGNORE
                State.IGNORE -> when (code) { 7 -> State.TEXT; 27 -> State.IGNORE_ESCAPE; else -> State.IGNORE }
                State.IGNORE_ESCAPE -> if (code == 92) State.TEXT else State.IGNORE
            }
        }
    }
}
