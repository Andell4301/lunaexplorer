package com.lunaexplorer.app.ui

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class SqliteImeInstrumentedTest : BrowserUiTest() {
    @Test fun openingTheKeyboardKeepsTheSqlFieldAboveItAndTheTitleInPlace() {
        awaitListing()
        val file = fixture.directory.resolve("query.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY)")
        }
        val entry = runBlocking { fixture.graph.local.stat(requireNotNull(fixture.graph.local.referenceTo(file.path))) }
        compose.runOnUiThread {
            ViewModelProvider(compose.activity)[BrowserViewModel::class.java].showOverlay(Overlay.Viewer(entry, ViewerKind.DATABASE))
        }
        awaitCondition("Database rows loaded", 15_000) {
            compose.onAllNodesWithTag("sqliteRows").fetchSemanticsNodes().isNotEmpty()
        }
        val query = compose.onNodeWithTag("sqliteSql")
        val title = compose.onNode(hasText(file.name) and hasAnyAncestor(isDialog()))
        val titleNode = title.fetchSemanticsNode()
        val queryNode = query.fetchSemanticsNode()
        val view = (queryNode.root as ViewRootForTest).view
        val ime = WindowInsetsCompat.Type.ime()
        val titleTop = compose.runOnIdle { titleNode.positionOnScreen.y }
        val tolerance = 8 * view.resources.displayMetrics.density
        var largestTitleShift = 0f
        val trackTitle = ViewTreeObserver.OnPreDrawListener {
            largestTitleShift = maxOf(largestTitleShift, abs(titleNode.positionOnScreen.y - titleTop))
            true
        }
        compose.runOnIdle { view.viewTreeObserver.addOnPreDrawListener(trackTitle) }
        try {
            query.performTouchInput { click() }
            var previous: Pair<Int, Float>? = null
            var lastMove = 0L
            awaitCondition("Keyboard and SQL field settled", 5_000) {
                val geometry = compose.runOnUiThread {
                    (ViewCompat.getRootWindowInsets(view)?.getInsets(ime)?.bottom ?: 0) to queryNode.positionOnScreen.y
                }
                val now = SystemClock.uptimeMillis()
                if (geometry != previous) {
                    previous = geometry
                    lastMove = now
                }
                geometry.first > 0 && now - lastMove >= 120
            }
            title.assertIsDisplayed()
            query.assertIsFocused().assertIsDisplayed()
            assertTrue("The database title stayed in place while the keyboard opened",
                compose.runOnIdle { largestTitleShift <= tolerance })

            val gap = compose.runOnIdle {
                val keyboardHeight = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(ime).bottom
                val windowBottom = view.context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds.bottom
                windowBottom - keyboardHeight - queryNode.positionOnScreen.y - queryNode.size.height
            }
            assertTrue("The SQL field is immediately above the keyboard before typing ($gap px gap)",
                gap in -tolerance..(tolerance * 4))
            query.performTextInput("SELECT 1")
            query.assertIsFocused().assertIsDisplayed()
        } finally {
            compose.runOnIdle { view.viewTreeObserver.removeOnPreDrawListener(trackTitle) }
        }
    }
}
