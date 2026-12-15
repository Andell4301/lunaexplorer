package com.lunaexplorer.app.ui

import androidx.activity.ComponentDialog
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.data.TransferCodec
import com.lunaexplorer.app.model.BookmarkList
import com.lunaexplorer.app.model.Destination
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class SettingsFolderExportUiTest : RobolectricBrowserUiTest() {
    @Test fun warnsAboutCleartextVaultBookmarksWhenAllSettingsAreSelected() {
        awaitListing()
        compose.runOnUiThread {
            val viewModel = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            viewModel.bookmarks.addVault("Private vault", Destination.Vault(fixture.directory.resolve("vault.luna").path,
                containerFile = true), BookmarkList.SIDEBAR)
        }
        openSettingsPage("Export and import")
        compose.onNodeWithText("Export settings").performScrollTo().performClick()
        val warning = compose.onNodeWithText("Vault bookmark names and locations are written in cleartext.")
        warning.assertDoesNotExist()

        compose.onNode(hasText("Vaults") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Sidebar vault bookmarks").performScrollTo().assertIsOff()
        warning.assertExists()
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }

        compose.onNodeWithText("All").performScrollTo().performClick()
        warning.performScrollTo().assertIsDisplayed()
    }

    @Test fun exportsSelectedSettingsToTheChosenNestedFolder() {
        awaitListing()
        openSettingsPage("Export and import")
        compose.onNodeWithText("Export settings").performScrollTo().performClick()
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

        val exported = destination.listFiles().orEmpty().single { it.name.startsWith("LunaExplorer-settings-") && it.extension == "json" }
        val settings = requireNotNull(TransferCodec.decode(exported.readText()))
        assertTrue(settings.readable)
        assertTrue(settings.values.containsKey("files.showHidden"))
        assertFalse(settings.values.containsKey("subtitles.textSizePercent"))
    }
}
