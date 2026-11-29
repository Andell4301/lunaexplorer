package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.TransferCodec
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class SettingsFolderExportUiTest : RobolectricBrowserUiTest() {
    @Test fun exportsSelectedSettingsToTheChosenNestedFolder() {
        awaitListing()
        openSettingsPage("Export and import")
        compose.onNodeWithText("Export").performScrollTo().performClick()
        compose.onNodeWithText("None").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Files and folders").performScrollTo().performClick()
        compose.onNode(hasText("Export ", substring = true) and !hasText("Export and import") and hasClickAction())
            .performScrollTo().performClick()

        val inDialog = hasAnyAncestor(isDialog())
        for (name in listOf("Test fixture", fixture.token, "alpha")) {
            val folder = hasText(name) and hasClickAction() and inDialog
            awaitCondition("Folder picker shows $name", 15_000) { compose.onAllNodes(folder).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasScrollToIndexAction() and inDialog).performScrollToNode(hasText(name))
            compose.onNode(folder).performClick()
        }
        val destination = File(fixture.directory, "alpha")
        awaitText(destination.absolutePath)
        val choose = hasText("Choose this folder") and inDialog and isEnabled()
        awaitCondition("Can choose the settings export destination", 15_000) {
            compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(choose).performClick()
        awaitText("Write settings to a file")

        val exported = destination.listFiles().orEmpty().single { it.name.startsWith("luna-settings-") && it.extension == "json" }
        val settings = requireNotNull(TransferCodec.decode(exported.readText()))
        assertTrue(settings.readable)
        assertTrue(settings.values.containsKey("files.showHidden"))
        assertFalse(settings.values.containsKey("subtitles.textSizePercent"))
    }
}
