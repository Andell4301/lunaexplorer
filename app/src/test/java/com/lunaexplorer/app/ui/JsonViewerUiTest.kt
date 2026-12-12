package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.SyntaxScheme
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class JsonViewerUiTest : RobolectricBrowserUiTest() {
    private fun node(text: String) = hasTestTag("jsonNode") and hasText(text, substring = true)

    private fun awaitNode(text: String) = awaitCondition("JSON node $text is displayed", 15_000) {
        compose.onAllNodes(node(text)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun selectViewerAction(action: String) {
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText(action).performScrollTo().performClick()
    }

    private fun openJson(file: File, content: String): BrowserViewModel {
        file.writeText(content)
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { viewModel.refresh() }
        val name = file.name
        awaitText(name)
        compose.onNode(hasText(name) and hasClickAction() and hasAnyDescendant(hasContentDescription("Select $name"))).performClick()
        awaitText("JSON editor")
        compose.onNodeWithText("JSON editor").performScrollTo().performClick()
        return viewModel
    }

    @Test fun expandsSearchesAndRevealsJsonNodes() {
        val labels = (0..100).joinToString { "\"row $it\"" }
        val viewModel = openJson(File(fixture.directory, "catalog.json"),
            """{"items":[{"name":"needle","nested":{"deeper":{"leaf":"branch-leaf"}}}],"other":{"value":42},"rows":[$labels]}""")
        awaitNode("\"items\"")
        compose.onAllNodes(node("needle")).assertCountEquals(0)
        compose.onNode(node("\"items\"")).performClick()
        awaitNode("[0]")
        compose.onNode(node("[0]")).performClick()
        awaitNode("needle")
        compose.onNode(node("\"items\"")).performClick()
        compose.onAllNodes(node("needle")).assertCountEquals(0)

        compose.onNode(node("\"items\"")).performClick()
        awaitNode("\"nested\"")
        fun nestedColor() = compose.onNode(node("\"nested\"")).fetchSemanticsNode()
            .config[SemanticsProperties.Text].first().spanStyles.first().item.color
        val originalColor = nestedColor()
        val scheme = if (viewModel.state.value.preferences.syntaxScheme == SyntaxScheme.GITHUB) SyntaxScheme.ONE else SyntaxScheme.GITHUB
        selectViewerAction("Code colors")
        compose.onNodeWithText(scheme.label).performScrollTo().performClick()
        awaitCondition("Tree uses the chosen code colors", 15_000) {
            viewModel.state.value.preferences.syntaxScheme == scheme && nestedColor() != originalColor
        }
        compose.onNode(node("\"nested\"")).performSemanticsAction(SemanticsActions.OnLongClick)
        awaitCondition("Inspector JSON syntax highlighting", 15_000) {
            compose.onAllNodes(hasTestTag("textRow") and hasText("branch-leaf", substring = true)).fetchSemanticsNodes()
                .any { row -> row.config[SemanticsProperties.Text].any { it.spanStyles.isNotEmpty() } }
        }
        compose.onNodeWithText("Expand subtree").performClick()
        awaitNode("branch-leaf")
        compose.onAllNodes(node("42")).assertCountEquals(0)
        compose.onNodeWithContentDescription("Inspect nested").performClick()
        compose.onNodeWithText("Collapse subtree").performClick()
        awaitNode("\"nested\"")
        compose.onAllNodes(node("\"deeper\"")).assertCountEquals(0)
        compose.onAllNodes(node("branch-leaf")).assertCountEquals(0)
        compose.onNode(node("\"nested\"")).performClick()
        awaitNode("\"deeper\"")
        compose.onAllNodes(node("branch-leaf")).assertCountEquals(0)

        selectViewerAction("Expand all")
        awaitNode("needle")
        awaitNode("42")
        compose.onNode(node("\"items\"")).performClick()
        compose.onAllNodes(node("needle")).assertCountEquals(0)
        compose.onNode(node("42")).assertIsDisplayed()
        compose.onNode(node("\"items\"")).performClick()
        awaitNode("needle")
        selectViewerAction("Collapse all")
        compose.onAllNodes(node("\"items\"")).assertCountEquals(0)

        compose.onNodeWithContentDescription("Find in JSON").performClick()
        compose.onNodeWithTag("jsonFind").performTextReplacement("needle")
        compose.onNodeWithText("Find").performClick()
        awaitCondition("Search result for needle", 15_000) {
            compose.onAllNodesWithTag("jsonMatch").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("jsonMatch").performClick()
        awaitNode("needle")

        compose.onNodeWithContentDescription("Find in JSON").performClick()
        compose.onNodeWithTag("jsonFind").performTextReplacement("row ")
        compose.onNodeWithText("Find").performClick()
        awaitText("Matches 1–100")
        compose.onNodeWithContentDescription("Next matches").performClick()
        awaitText("Match 101")
        compose.onNode(hasTestTag("jsonMatch") and hasText("row 100", substring = true)).assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous matches").performClick()
        awaitText("Matches 1–100")
        compose.onNodeWithContentDescription("Close find").performClick()

        selectViewerAction("Go to pointer")
        compose.onNodeWithTag("jsonPointer").performTextReplacement("/other/value")
        compose.onNodeWithText("Go").performClick()
        awaitNode("42")
        compose.onNode(node("42")).performClick()
        awaitText("/other/value")
        compose.onNodeWithTag("jsonValue").assertIsDisplayed()
    }

    @Test fun editsValuesFromTheTreeAndInspector() {
        val source = File(fixture.directory, "editable.json")
        val original = "{\n  \"name\" : \"old\",\n  \"count\" : 42\n}\n"
        openJson(source, original)
        awaitNode("\"old\"")

        compose.onNodeWithContentDescription("Edit name").performClick()
        awaitCondition("Value editor loaded", 15_000) {
            compose.onAllNodesWithTag("jsonEditValue").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("jsonEditValue").performTextReplacement("42 7")
        compose.onNodeWithText("Save").performClick()
        awaitCondition("Invalid replacement stayed in the editor", 15_000) {
            compose.onAllNodesWithText("Unexpected content", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                source.readText() == original
        }

        compose.onNodeWithTag("jsonEditValue").performTextReplacement("\"new\"")
        compose.onNodeWithText("Save").performClick()
        val updated = original.replace("\"old\"", "\"new\"")
        awaitCondition("Only the named JSON value changed", 15_000) { source.readText() == updated }
        awaitNode("\"new\"")

        awaitNode("42")
        compose.onNode(node("42")).performClick()
        compose.onNodeWithText("Edit value").performClick()
        awaitCondition("Inspector's value editor loaded", 15_000) {
            compose.onAllNodesWithTag("jsonEditValue").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("jsonEditValue").performTextReplacement("false")
        compose.onNodeWithText("Save").performClick()
        awaitCondition("Only the inspected JSON value changed", 15_000) { source.readText() == updated.replace("42", "false") }
        awaitNode("false")
    }
}
