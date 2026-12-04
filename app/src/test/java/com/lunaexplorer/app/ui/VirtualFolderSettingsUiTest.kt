package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualRuleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class VirtualFolderSettingsUiTest : RobolectricBrowserUiTest() {
    @Test
    fun savesNestedRuleWithABrowsedSource() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Virtual folders")
        compose.onNodeWithText("New virtual folder").performClick()
        compose.onNodeWithTag("virtual-folder-name").performTextReplacement("  Notes  ")
        compose.onNodeWithText("Add source").performScrollTo().performClick()

        val folderList = hasAnyAncestor(hasTestTag("readable-folder-chooser"))
        for (folder in listOf("Test fixture", fixture.token)) {
            awaitCondition("Folder $folder is listed", 10_000) {
                runCatching { compose.onNodeWithTag("readable-folder-chooser").performScrollToNode(hasText(folder)) }.isSuccess
            }
            compose.onNode(hasText(folder) and folderList).performClick()
        }
        val choose = compose.onNodeWithText("Choose this folder")
        awaitCondition("Folder can be chosen", 10_000) { runCatching { choose.assertIsEnabled() }.isSuccess }
        choose.performClick()

        compose.onNodeWithText("Add group").performScrollTo().performClick()
        compose.onNodeWithText("Match · All").performClick()
        compose.onNodeWithText("Any").performClick()
        compose.onNodeWithText("Add rule").performClick()
        compose.onNodeWithText("Value").performScrollTo().performTextReplacement("beta")
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.onNodeWithText("Pin to Home").performScrollTo().performClick()
        compose.onNodeWithText("Save").performScrollTo().performClick()

        awaitCondition("Virtual folder saved", 10_000) { viewModel.state.value.virtualFolders.folders.size == 1 }
        val config = viewModel.state.value.virtualFolders
        val saved = config.folders.single()
        assertEquals("  Notes  ", saved.title)
        assertEquals(listOf(config.sources.single().ref), saved.roots)
        assertTrue(saved.pinHome)
        val group = saved.rule.rules.single() as VirtualFolderRule.Group
        assertEquals(VirtualRuleMode.ANY, group.mode)
        assertEquals("beta", (group.rules.single() as VirtualFolderRule.Predicate).value)
    }
}
