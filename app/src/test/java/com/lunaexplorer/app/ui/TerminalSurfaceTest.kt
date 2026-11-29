package com.lunaexplorer.app.ui

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import com.termux.terminal.TextStyle
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalSurfaceTest {
    private val dispatcher = StandardTestDispatcher()
    private val controller = TerminalSurfaceController()
    private val context get() = RuntimeEnvironment.getApplication()
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before fun setup() { Dispatchers.setMain(dispatcher) }

    @After fun cleanup() {
        controller.close()
        Dispatchers.resetMain()
    }

    private fun laidOut(): NativeTerminalView = controller.view(context).apply { layout(0, 0, 640, 400) }

    private fun touch(view: NativeTerminalView, action: Int, x: Float, y: Float, down: Long) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun `measuring a hidden terminal waits to start or deliver output`() = runTest(dispatcher) {
        val sizes = mutableListOf<Pair<Int, Int>>()
        controller.onResize = { columns, rows -> sizes += columns to rows }
        val view = controller.view(context)
        view.layout(0, 0, 640, 0)
        val output = launch { controller.write("first prompt".toByteArray()) }
        runCurrent()
        assertFalse(output.isCompleted)
        assertTrue(sizes.isEmpty())

        view.layout(0, 0, 640, 400)
        runCurrent()
        assertEquals(1, sizes.size)
        assertTrue(sizes.single().second > 1)
        assertTrue(output.isCompleted)
        assertTrue("first prompt" in view.visibleText)
        view.layout(0, 0, 640, 200)
        assertTrue(sizes.last().second < sizes.first().second)
        assertTrue("first prompt" in view.visibleText)
    }

    @Test fun `closing releases pending initialization and rejects later input`() = runTest(dispatcher) {
        val view = controller.view(context)
        val output = launch { controller.write(byteArrayOf(1)) }
        runCurrent()
        controller.close()
        runCurrent()
        assertTrue(output.isCancelled)
        view.layout(0, 0, 640, 400)
        assertNull(view.emulator)
        assertNull(view.onCreateInputConnection(EditorInfo()))
    }

    @Test fun `the screen preserves split UTF8 and the main buffer while editing an alternate screen`() = runTest(dispatcher) {
        val view = laidOut()
        val bytes = "£".toByteArray()
        controller.write(byteArrayOf(bytes[0]))
        controller.write(byteArrayOf(bytes[1]))
        controller.write("\u001b[31mred".toByteArray())
        val screen = requireNotNull(view.emulator).screen
        assertEquals(1, TextStyle.decodeForeColor(screen.getStyleAt(0, 1)))
        controller.write("\u001b[?1049h\u001b[Hfull screen".toByteArray())
        assertEquals("full screen", view.visibleText.trimEnd())
        controller.write("\u001b[?1049l".toByteArray())
        assertEquals("£red", view.visibleText.trimEnd())
    }

    @Test fun `the emulator preserves output while returning to files and reattaching`() = runTest(dispatcher) {
        val view = laidOut()
        FrameLayout(context).addView(view)
        val original = view.emulator
        controller.write("before".toByteArray())
        val remounted = controller.view(context)
        assertSame(view, remounted)
        assertNull(view.parent)
        controller.write(" and after".toByteArray())
        assertSame(original, view.emulator)
        assertEquals("before and after", view.visibleText.trimEnd())
    }

    @Test fun `control applies once and terminal queries never consume or modify pending input`() = runTest(dispatcher) {
        val view = laidOut()
        val input = mutableListOf<ByteArray>()
        controller.onInput = { bytes -> input += bytes }
        controller.toggleControl()
        controller.write("\u001b[6n".toByteArray())
        assertEquals("\u001b[1;1R", input.single().decodeToString())
        assertTrue(controller.controlPressed)
        val keyboard = requireNotNull(view.onCreateInputConnection(EditorInfo()))
        keyboard.commitText("c", 1)
        keyboard.commitText("é", 1)
        assertArrayEquals(byteArrayOf(3), input[1])
        assertArrayEquals("é".toByteArray(), input[2])
        assertFalse(controller.controlPressed)
    }

    @Test fun `toolbar and hardware keys follow application cursor mode`() = runTest(dispatcher) {
        val view = laidOut()
        val input = StringBuilder()
        controller.onInput = { input.append(it.decodeToString()) }
        controller.sendKey(TerminalKey.UP)
        controller.write("\u001b[?1h".toByteArray())
        controller.sendKey(TerminalKey.UP)
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("\u001b[A\u001bOA\u001bOD", input.toString())
    }

    @Test fun `the terminal accepts bracketed paste only on user action and ignores shell clipboard commands`() = runTest(dispatcher) {
        laidOut()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("original", "keep"))
        val input = StringBuilder()
        controller.onInput = { input.append(it.decodeToString()) }
        controller.write("\u001b]52;c;aWdub3JlZA==\u0007\u001b]52;c;?\u0007\u001b[?2004h".toByteArray())
        assertEquals("keep", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(input.isEmpty())
        controller.paste("first\nsecond")
        assertEquals("\u001b[200~first\rsecond\u001b[201~", input.toString())
    }

    @Test fun `directory reports survive split reads and accept either OSC terminator`() = runTest(dispatcher) {
        val view = laidOut()
        val paths = mutableListOf<String>()
        controller.onDirectoryChanged = { paths += it }
        val report = "\u001b]2;not a directory\u0007\u001b]7;file:///a é\u001b\\\u001b]7;file:///b\u0007"
        for (byte in report.toByteArray()) controller.write(byteArrayOf(byte))
        assertEquals(listOf("file:///a é", "file:///b"), paths)
        assertTrue(view.visibleText.isBlank())
    }

    @Test fun `the visible screen and scrollback are readable through accessibility`() = runTest(dispatcher) {
        val view = laidOut()
        val rows = requireNotNull(view.emulator).mRows
        repeat(rows + 2) { controller.write("line[$it]\r\n".toByteArray()) }
        fun text(): String = view.createAccessibilityNodeInfo().text.toString()
        assertFalse("line[0]" in text())
        assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, Bundle.EMPTY))
        assertTrue("line[0]" in text())
        assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, Bundle.EMPTY))
        assertFalse("line[0]" in text())
    }

    @Test fun `a long press selects a cell word and a drag extends the selection`() = runTest(dispatcher) {
        val view = laidOut()
        controller.write("one two three".toByteArray())
        val down = SystemClock.uptimeMillis()
        val y = view.paddingTop + view.cellHeight * .6f
        fun x(col: Int) = view.paddingLeft + (col + .5f) * view.cellWidth
        touch(view, MotionEvent.ACTION_DOWN, x(5), y, down)
        looper.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L))
        assertEquals("two", controller.selection())
        touch(view, MotionEvent.ACTION_MOVE, x(12), y, down)
        touch(view, MotionEvent.ACTION_UP, x(12), y, down)
        assertEquals("two three", controller.selection())
    }

    @Test fun `keyboard requests respect the tap setting and cancel on detach or close`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val parent = FrameLayout(activity)
        val view = controller.view(activity)
        parent.addView(view)
        activity.setContentView(parent)
        view.layout(0, 0, 640, 400)
        val keyboard = shadowOf(activity.getSystemService(InputMethodManager::class.java))
        try {
            controller.setTapOpensKeyboard(false)
            view.performClick()
            looper.idle()
            assertFalse(keyboard.isSoftInputVisible)
            controller.showKeyboard()
            parent.removeView(view)
            parent.addView(view)
            looper.idle()
            assertFalse(keyboard.isSoftInputVisible)
            controller.showKeyboard()
            looper.idle()
            assertTrue(keyboard.isSoftInputVisible)
            activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
            controller.showKeyboard()
            controller.close()
            looper.idle()
            assertFalse(keyboard.isSoftInputVisible)
        } finally { activity.finish() }
    }
}
