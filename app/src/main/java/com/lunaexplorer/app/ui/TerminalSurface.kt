package com.lunaexplorer.app.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class TerminalKey(val keyCode: Int) {
    ESCAPE(KeyEvent.KEYCODE_ESCAPE), TAB(KeyEvent.KEYCODE_TAB), ENTER(KeyEvent.KEYCODE_ENTER),
    BACKSPACE(KeyEvent.KEYCODE_DEL), UP(KeyEvent.KEYCODE_DPAD_UP), DOWN(KeyEvent.KEYCODE_DPAD_DOWN),
    LEFT(KeyEvent.KEYCODE_DPAD_LEFT), RIGHT(KeyEvent.KEYCODE_DPAD_RIGHT), HOME(KeyEvent.KEYCODE_MOVE_HOME),
    END(KeyEvent.KEYCODE_MOVE_END), PAGE_UP(KeyEvent.KEYCODE_PAGE_UP), PAGE_DOWN(KeyEvent.KEYCODE_PAGE_DOWN),
    INSERT(KeyEvent.KEYCODE_INSERT), DELETE(KeyEvent.KEYCODE_FORWARD_DEL),
    F1(KeyEvent.KEYCODE_F1), F2(KeyEvent.KEYCODE_F2), F3(KeyEvent.KEYCODE_F3), F4(KeyEvent.KEYCODE_F4),
    F5(KeyEvent.KEYCODE_F5), F6(KeyEvent.KEYCODE_F6), F7(KeyEvent.KEYCODE_F7), F8(KeyEvent.KEYCODE_F8),
    F9(KeyEvent.KEYCODE_F9), F10(KeyEvent.KEYCODE_F10), F11(KeyEvent.KEYCODE_F11), F12(KeyEvent.KEYCODE_F12),
}

internal class TerminalSurfaceController : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val ready = CompletableDeferred<Unit>()
    private val writes = Mutex()
    private var terminal: NativeTerminalView? = null
    private var closed by mutableStateOf(false)
    internal val isClosed get() = closed
    private var pendingKeyboard: Boolean? = null
    private var keyboardRequest = 0
    private var disableSuggestions = true
    private var tapOpensKeyboard = true
    internal var onInput: (ByteArray) -> Unit = {}
    internal var onResize: (Int, Int) -> Unit = { _, _ -> }
    internal var onDirectoryChanged: (String) -> Unit = {}
    var controlPressed by mutableStateOf(false)
        private set

    suspend fun write(bytes: ByteArray) = writes.withLock {
        withContext(Dispatchers.Main.immediate) {
            if (withTimeoutOrNull(15000) { ready.await(); true } != true) throw IOException("Terminal did not start")
            (terminal ?: throw CancellationException("Terminal closed")).append(bytes)
        }
    }

    fun sendKey(key: TerminalKey) = onMain {
        terminal?.apply {
            finishComposition()
            sendKeyCode(key.keyCode)
            requestFocus()
        }
    }

    fun paste(text: String) = onMain {
        terminal?.apply {
            finishComposition()
            emulator?.paste(text)
        }
    }

    fun focus() = onMain { terminal?.requestFocus() }

    fun showKeyboard() = requestKeyboard(explicit = true)

    fun setTapOpensKeyboard(enabled: Boolean) = onMain {
        tapOpensKeyboard = enabled
        if (!enabled && pendingKeyboard == false) pendingKeyboard = null
    }

    fun setDisableSuggestions(disabled: Boolean) = onMain {
        if (closed || disabled == disableSuggestions) return@onMain
        disableSuggestions = disabled
        terminal?.apply {
            this.disableSuggestions = disabled
            val keyboard = context.getSystemService(InputMethodManager::class.java)
            if (isAttachedToWindow && keyboard.isActive(this)) keyboard.restartInput(this)
        }
    }

    private fun requestKeyboard(explicit: Boolean) = onMain {
        if (closed || (!explicit && !tapOpensKeyboard)) return@onMain
        val view = terminal
        if (view?.emulator == null) {
            pendingKeyboard = explicit
            return@onMain
        }
        pendingKeyboard = null
        if (!view.requestFocus()) return@onMain
        val request = ++keyboardRequest
        view.post {
            if (terminal === view && view.isAttachedToWindow && view.hasFocus() && request == keyboardRequest &&
                (explicit || tapOpensKeyboard)) {
                val keyboard = view.context.getSystemService(InputMethodManager::class.java)
                keyboard.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    fun toggleControl() = onMain { controlPressed = !controlPressed }

    suspend fun selection(): String = withContext(Dispatchers.Main.immediate) {
        terminal?.selectedText.orEmpty()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    internal fun view(context: Context): NativeTerminalView {
        check(!closed)
        val view = terminal ?: NativeTerminalView(context.applicationContext,
            input = { text ->
                val code = text.singleOrNull()?.code
                val value = if (controlPressed && code != null) controlCode(code).toChar().toString() else text
                controlPressed = false
                onInput(value.toByteArray())
            },
            reply = { bytes -> onInput(bytes) },
            directory = { uri -> onDirectoryChanged(uri) },
            sizeChanged = { columns, rows ->
                onResize(columns, rows)
                ready.complete(Unit)
                pendingKeyboard?.let(::requestKeyboard)
            },
            onTap = { requestKeyboard(explicit = false) },
            cancelKeyboardRequest = { keyboardRequest++; pendingKeyboard = null },
        ).also {
            it.disableSuggestions = disableSuggestions
            it.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            terminal = it
        }
        (view.parent as? ViewGroup)?.removeView(view)
        return view
    }

    override fun close() = onMain {
        if (closed) return@onMain
        closed = true
        ready.cancel(CancellationException("Terminal closed"))
        terminal?.apply {
            (parent as? ViewGroup)?.removeView(this)
            release()
        }
        terminal = null
        pendingKeyboard = null
        onInput = {}
        onResize = { _, _ -> }
        onDirectoryChanged = {}
    }
}

internal fun controlCode(code: Int): Int = when (code) {
    in 64..95, in 97..122 -> code and 31
    ' '.code, '2'.code -> 0
    in '3'.code..'7'.code -> code - '3'.code + 27
    '/'.code -> 31
    '?'.code, '8'.code -> 127
    else -> code
}

@Composable
internal fun TerminalSurface(
    controller: TerminalSurfaceController,
    onInput: (ByteArray) -> Unit,
    onResize: (Int, Int) -> Unit,
    modifier: Modifier = Modifier,
    onDirectoryChanged: (String) -> Unit = {},
) {
    if (controller.isClosed) {
        Spacer(modifier)
        return
    }
    SideEffect {
        controller.onInput = onInput
        controller.onResize = onResize
        controller.onDirectoryChanged = onDirectoryChanged
    }
    key(controller) {
        AndroidView(
            factory = { context -> controller.view(context) },
            modifier = modifier,
            onRelease = { view -> (view.parent as? ViewGroup)?.removeView(view) },
        )
    }
}
