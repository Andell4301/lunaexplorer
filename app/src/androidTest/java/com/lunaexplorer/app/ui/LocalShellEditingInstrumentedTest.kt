package com.lunaexplorer.app.ui

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunaexplorer.app.terminal.LocalShellConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class LocalShellEditingInstrumentedTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    @Test fun firstCommandCanBeErasedBackToItsInitialPrompt() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val controller = withContext(Dispatchers.Main) { TerminalSurfaceController() }
        val output = ByteArrayOutputStream()
        var session: TerminalSession? = null
        lateinit var surface: NativeTerminalView
        try {
            activity.scenario.onActivity {
                surface = controller.view(it)
                it.setContentView(surface)
            }
            withTimeout(30_000) {
                controller.write(byteArrayOf())
                session = withContext(Dispatchers.Main) {
                    TerminalSession(owner, "Local shell", null, render = { bytes ->
                        synchronized(output) { output.write(bytes) }
                        controller.write(bytes)
                    }) { columns, rows ->
                        LocalShellConnection.open(context, columns = columns, rows = rows)
                    }.also {
                        controller.onInput = it::input
                        controller.onResize = it::resize
                        val emulator = requireNotNull(surface.emulator)
                        it.resize(emulator.mColumns, emulator.mRows)
                    }
                }
                await(surface, "Initial prompt appears") { state -> state.rows.any { it.endsWith('$') || it.endsWith('#') } }
                controller.focus()
                withTimeout(5_000) { while (!withContext(Dispatchers.Main) { surface.isFocused }) delay(20) }
                val initial = snapshot(surface)
                type(surface, "abcd efgh ijk")
                await(surface, "Typed command is visible") { "ijk" in it.rows.joinToString("") }
                sendKey(surface, KeyEvent.KEYCODE_DEL, "abcd efgh ijk".length)
                assertRestored(surface, initial, output)

                sendKey(surface, KeyEvent.KEYCODE_ENTER)
                await(surface, "The next prompt keeps the initial layout") { next ->
                    next.y > initial.y && next.x == initial.x &&
                        initial.rows.take(initial.y + 1) == next.rows.subList(next.y - initial.y, next.y + 1)
                }
                val subsequent = snapshot(surface)
                val columns = withContext(Dispatchers.Main) { requireNotNull(surface.emulator).mColumns }
                val longCommand = "abcdefghijklmnop ".repeat(columns / 8 + 1) + "tail"
                type(surface, longCommand)
                await(surface, "The end of a command wider than the screen remains visible") { "tail" in it.rows.joinToString("") }
                sendKey(surface, KeyEvent.KEYCODE_DEL, longCommand.length)
                assertRestored(surface, subsequent, output)
                assertTrue(session!!.running.value)
            }
        } finally {
            session?.close()
            owner.cancel()
            withContext(Dispatchers.Main) { controller.close() }
        }
    }

    private suspend fun type(surface: NativeTerminalView, text: String) = withContext(Dispatchers.Main) {
        requireNotNull(surface.onCreateInputConnection(EditorInfo())).commitText(text, 1)
    }

    private suspend fun sendKey(surface: NativeTerminalView, keyCode: Int, count: Int = 1) =
        withContext(Dispatchers.Main) {
            repeat(count) {
                surface.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                surface.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
        }

    private suspend fun assertRestored(surface: NativeTerminalView, initial: Screen, output: ByteArrayOutputStream) {
        val restored = withTimeoutOrNull(5_000) {
            var restoredAt = 0L
            while (true) {
                val now = SystemClock.uptimeMillis()
                if (snapshot(surface) != initial) restoredAt = 0L else if (restoredAt == 0L) restoredAt = now
                if (restoredAt != 0L && now - restoredAt >= 100) break
                delay(20)
            }
            true
        } == true
        val echo = synchronized(output) { JSONObject.quote(output.toString("UTF-8")) }
        assertTrue("Initial: $initial; after erasing: ${snapshot(surface)}; shell output: $echo", restored)
    }

    private suspend fun await(surface: NativeTerminalView, message: String, check: (Screen) -> Boolean) {
        val reached = withTimeoutOrNull(5_000) {
            while (!check(snapshot(surface))) delay(20)
            true
        } == true
        assertTrue("$message: ${snapshot(surface)}", reached)
    }

    private data class Screen(val x: Int, val y: Int, val rows: List<String>)

    private suspend fun snapshot(surface: NativeTerminalView): Screen = withContext(Dispatchers.Main) {
        val emulator = requireNotNull(surface.emulator)
        val screen = emulator.screen
        val first = -screen.activeTranscriptRows
        Screen(emulator.cursorCol, emulator.cursorRow - first, (first until emulator.mRows).map { row ->
            screen.getSelectedText(0, row, emulator.mColumns - 1, row).trimEnd()
        })
    }
}
