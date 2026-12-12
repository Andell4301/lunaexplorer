package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class JsonViewSwitchUiTest : RobolectricBrowserUiTest() {
    @Test fun offersJsonEditorFirstAndSwitchesToCodeOrPlainText() {
        val name = "sample.json"
        val content = "{\n  \"message\": \"Keep this layout\"\n}"
        File(fixture.directory, name).writeText(content)
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { viewModel.refresh() }
        awaitText(name)
        compose.onNode(hasText(name) and hasClickAction() and hasAnyDescendant(hasContentDescription("Select $name"))).performClick()
        awaitText("JSON editor")
        val jsonEditor = compose.onNodeWithText("JSON editor")
        val textEditor = compose.onNodeWithText("Text editor")
        assertTrue(jsonEditor.getUnclippedBoundsInRoot().top < textEditor.getUnclippedBoundsInRoot().top)
        compose.onNodeWithText("All viewers").performClick()
        val markdownViewer = compose.onNodeWithText("Markdown viewer")
        assertTrue(jsonEditor.getUnclippedBoundsInRoot().top < markdownViewer.getUnclippedBoundsInRoot().top)
        jsonEditor.performScrollTo().performClick()
        awaitTree()
        compose.onNodeWithContentDescription("More").performClick()
        val code = compose.onNodeWithText("Code view")
        val plain = compose.onNodeWithText("Text view")
        assertTrue(code.getUnclippedBoundsInRoot().top < plain.getUnclippedBoundsInRoot().top)
        code.performScrollTo().performClick()
        awaitSource(content)
        compose.onNodeWithText("Language: JSON").assertIsDisplayed()

        choose("Tree view")
        awaitTree()
        choose("Text view")
        awaitSource(content)
        compose.onNodeWithText("Language: JSON").assertDoesNotExist()
    }

    private fun choose(action: String) {
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText(action).performScrollTo().performClick()
    }

    private fun awaitTree() = awaitCondition("JSON tree is visible", 15_000) {
        compose.onAllNodesWithTag("jsonNode").fetchSemanticsNodes().isNotEmpty()
    }

    private fun awaitSource(content: String) = awaitCondition("Full source is visible", 15_000) {
        compose.onAllNodes(hasTestTag("editorText") and hasText(content)).fetchSemanticsNodes().isNotEmpty()
    }
}
