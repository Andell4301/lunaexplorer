package com.lunaexplorer.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class BrowserSelectionUiTest : RobolectricBrowserUiTest() {

    @Test
    fun aLongPressThatStartsNoDragDoesNotAlsoClickTheRow() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }

        compose.onNodeWithText("beta.txt").performTouchInput { longClick() }
        compose.waitForIdle()

        assertEquals("A long press selects exactly what it picked up", 1, viewModel.state.value.selected.size)
        assertEquals("And must not open it as well", null, viewModel.state.value.overlay)
    }

    // Dragging owns the pointer long-press, so selection must stay reachable as a semantics action.
    @Test
    fun selectingStaysAnActionAScreenReaderCanPerform() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }

        val row = compose.onNodeWithText("beta.txt")
        row.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        row.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()

        assertEquals("Performing it must select the row", 1, viewModel.state.value.selected.size)
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun theSelectionBarNamesWhatItDoesAndKeepsTheRestBehindMore() {
        awaitListing()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("More").fetchSemanticsNodes().isNotEmpty()
        }

        listOf("Copy", "Move", "Share", "Rename", "Delete", "More").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        listOf("Select all", "Select all files", "Select all folders", "Invert selection", "Fill selection").forEach {
            compose.onNodeWithContentDescription(it).assertIsDisplayed()
        }
        assertTrue("What is rare is behind More rather than on the bar",
            compose.onAllNodesWithText("Add to archive").fetchSemanticsNodes().isEmpty())

        compose.onNodeWithText("More").performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Properties").fetchSemanticsNodes().isNotEmpty()
        }
        awaitText("Copy to clipboard")
        listOf("Open", "Copy to clipboard", "Add to archive", "Properties").forEach {
            compose.onNodeWithText(it).assertExists()
        }
        listOf("Go to location", "Look inside", "Extract", "Share without metadata", "Edit metadata").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test
    fun mixedSelectionOmitsSingleFileAndShareActionsFromMore() {
        awaitListing()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithContentDescription("Select alpha").performClick()

        compose.onNodeWithText("More").performClick()
        awaitText("Properties")
        compose.onNodeWithText("Add to archive").assertExists()
        compose.onNodeWithText("Open").assertDoesNotExist()
        compose.onNodeWithText("Copy to clipboard").assertDoesNotExist()
    }

    @Test
    fun moreCanOpenTheTerminalForASelectionInAFolder() {
        awaitListing()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("Open terminal here")
        compose.onNodeWithText("Open terminal here").performScrollTo().assertIsEnabled()
    }

    @Test
    fun sharingSelectedFilesOpensOneChooserForBoth() {
        awaitListing()
        compose.onNodeWithContentDescription("Select beta.txt").performClick()
        compose.onNodeWithContentDescription("Select alpha").performClick()
        compose.onNodeWithText("Share").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Deselect alpha").performClick()
        compose.onNodeWithContentDescription("Select gamma.txt").performClick()
        compose.onNodeWithText("Share").assertIsEnabled().performClick()

        val activity = shadowOf(compose.activity)
        awaitCondition("Share chooser", 10_000) { activity.peekNextStartedActivity()?.action == Intent.ACTION_CHOOSER }
        val send = requireNotNull(IntentCompat.getParcelableExtra(activity.nextStartedActivity, Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
        val files = requireNotNull(IntentCompat.getParcelableArrayListExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(2, files.distinct().size)
    }

    @Test
    fun fillSelectsTheRowsBetweenTwoSelectedItems() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.onNodeWithContentDescription("Select alpha").performClick()
        compose.onNodeWithContentDescription("Fill selection").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Select gamma.txt").performClick()

        compose.onNodeWithContentDescription("Fill selection").performClick()
        compose.waitForIdle()

        assertEquals(setOf("alpha", "beta.txt", "gamma.txt"),
            viewModel.state.value.selectedEntries.map { it.name }.toSet())
    }
}
