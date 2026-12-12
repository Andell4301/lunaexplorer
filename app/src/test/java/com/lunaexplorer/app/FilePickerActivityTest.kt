package com.lunaexplorer.app

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.BrowserTab
import com.lunaexplorer.app.model.Crumb
import com.lunaexplorer.app.model.Location
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.ViewMode
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.ui.RobolectricBrowserRuntime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class FilePickerActivityTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val temporary = TemporaryFolder()

    private val runtime = RobolectricBrowserRuntime()
    private lateinit var application: LunaApplication
    private lateinit var initialLocation: Location

    @Before fun prepareStorage() {
        application = ApplicationProvider.getApplicationContext()
        runtime.prepare(application)
        val root = temporary.newFolder("files")
        root.resolve("first.txt").writeText("First document")
        root.resolve("wrong-type.png").writeText("Other content")
        root.resolve("Subfolder").mkdir()
        root.resolve("Subfolder/second.txt").writeText("Second document")
        val graph = application.graph
        graph.additionalRoots = listOf(LocalRoot("picker-test", "Picker fixture", root))
        runBlocking {
            initialLocation = Location(listOf(Crumb(graph.local.root("picker-test"), "Picker fixture")))
            val tab = BrowserTab(history = listOf(initialLocation))
            graph.database.saveSession(BrowserState(tabs = listOf(tab), activeTabId = tab.id,
                preferences = Preferences(startScreen = Screen.BROWSER, view = ViewMode.LIST, introSeen = true, thumbnails = false)))
        }
    }

    @After fun releaseStorage() {
        try { runtime.release() }
        finally {
            application.graph.additionalRoots = emptyList()
            application.graph.procedures.close()
        }
    }

    @Test fun aFileImportResolvesToLunasPicker() {
        val targets = application.packageManager.queryIntentActivities(
            request().setPackage(application.packageName), PackageManager.MATCH_DEFAULT_ONLY)
        val picker = targets.single { it.activityInfo.name == FilePickerActivity::class.java.name }.activityInfo
        assertTrue(picker.exported)
        assertEquals(ActivityInfo.LAUNCH_MULTIPLE, picker.launchMode)
    }

    @Test fun selectingACompatibleFileReturnsAReadableResult() {
        val request = request("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain"))
        ActivityScenario.launchActivityForResult<FilePickerActivity>(request.setClass(application, FilePickerActivity::class.java)).use { scenario ->
            openFixture()
            awaitFile("first.txt")
            compose.onNodeWithText("wrong-type.png").assertDoesNotExist()
            compose.onNodeWithText("Open").assertIsNotEnabled()
            compose.onNodeWithText("first.txt").performClick()
            scenario.onActivity { assertFalse(it.isFinishing) }
            compose.onNodeWithText("Open").assertIsEnabled().performClick()

            val result = resultOf(scenario)
            val uri = requireNotNull(result.data)
            assertEquals(uri, result.clipData?.getItemAt(0)?.uri)
            assertEquals("First document", read(uri))
        }
    }

    @Test fun multipleSelectionReturnsFilesFromDifferentFoldersWithoutSavingThePickerLocation() {
        val request = request().putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        ActivityScenario.launchActivityForResult<FilePickerActivity>(request.setClass(application, FilePickerActivity::class.java)).use { scenario ->
            openFixture()
            awaitFile("first.txt")
            compose.onNodeWithText("first.txt").performClick()
            compose.onNodeWithText("Subfolder").performClick()
            awaitFile("second.txt")
            compose.onNodeWithText("second.txt").performClick()
            compose.onNodeWithText("2 selected").assertIsDisplayed()
            compose.onNodeWithText("Open").assertIsEnabled().performClick()

            val result = resultOf(scenario)
            assertNull(result.data)
            val files = requireNotNull(result.clipData)
            assertEquals(listOf("First document", "Second document"), (0 until files.itemCount).map { read(files.getItemAt(it).uri) })
            assertEquals(initialLocation, runBlocking { application.graph.database.loadSession()?.location })
        }
    }

    private fun request(type: String = "text/plain") = Intent(Intent.ACTION_GET_CONTENT)
        .addCategory(Intent.CATEGORY_OPENABLE).setType(type)

    private fun openFixture() {
        val homeRoot = hasText("Picker fixture") and !isSelected()
        compose.waitUntil(15_000) { compose.onAllNodes(homeRoot).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(homeRoot).performClick()
    }

    private fun awaitFile(name: String) = compose.waitUntil(15_000) {
        compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
    }

    private fun resultOf(scenario: ActivityScenario<FilePickerActivity>): Intent {
        compose.waitUntil(15_000) {
            var finishing = false
            scenario.onActivity { finishing = it.isFinishing }
            finishing
        }
        val result = scenario.result
        assertEquals(Activity.RESULT_OK, result.resultCode)
        return requireNotNull(result.resultData).also {
            assertTrue(it.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, it.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        }
    }

    private fun read(uri: Uri): String {
        assertEquals("content", uri.scheme)
        return requireNotNull(application.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
    }
}
