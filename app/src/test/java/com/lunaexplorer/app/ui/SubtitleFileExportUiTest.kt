package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class SubtitleFileExportUiTest : RobolectricBrowserUiTest() {
    @Test fun savesAStandaloneSubtitleByteForByteToTheChosenFolder() {
        val bytes = "\uFEFF1\r\n00:00:01,000 --> 00:00:02,000\r\nSubtitle 日本語\r\n\r\n".encodeToByteArray()
        val source = File(fixture.directory, "${fixture.token}.srt").apply { writeBytes(bytes) }
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(source.name)
        compose.onNode(hasText(source.name) and hasClickAction()).performClick()

        val inDialog = hasAnyAncestor(isDialog())
        awaitText("Text editor")
        compose.onNode(hasText("Text editor") and hasClickAction() and inDialog).performScrollTo().performClick()
        val more = hasContentDescription("More") and inDialog
        awaitCondition("Subtitle viewer actions loaded", 15_000) { compose.onAllNodes(more).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(more).performClick()
        compose.onNodeWithText("Save as…").performClick()

        for (name in listOf("Test fixture", fixture.token, "alpha")) {
            val folder = hasText(name) and hasClickAction() and inDialog
            awaitCondition("Folder picker shows $name", 15_000) { compose.onAllNodes(folder).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasScrollToIndexAction() and inDialog).performScrollToNode(hasText(name))
            compose.onNode(folder).performClick()
        }
        val directory = File(fixture.directory, "alpha")
        awaitText(directory.absolutePath)
        val choose = hasText("Choose this folder") and inDialog and isEnabled()
        awaitCondition("Can choose the subtitle destination", 15_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(choose).performClick()
        compose.onNode(hasSetTextAction() and hasText(source.name) and inDialog).assertIsDisplayed()
        compose.onNode(hasText("Save") and inDialog).performClick()

        val exported = File(directory, source.name)
        awaitCondition("Subtitle copy published in the selected folder", 30_000) { exported.isFile }
        assertArrayEquals(bytes, exported.readBytes())
        assertArrayEquals(bytes, source.readBytes())
    }
}
