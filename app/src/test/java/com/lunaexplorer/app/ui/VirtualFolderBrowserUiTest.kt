package com.lunaexplorer.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.app.model.View
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderConfig
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.model.VirtualRuleField
import com.lunaexplorer.app.model.VirtualRuleOperator
import com.lunaexplorer.app.storage.VirtualIndexFailureStage
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import java.io.File
import kotlinx.coroutines.flow.flow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class VirtualFolderBrowserUiTest : RobolectricBrowserUiTest() {
    @Test
    fun homeAndSidebarShowVirtualFolderSectionsWithoutPins() {
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].showScreen(Screen.HOME) }
        val section = hasText("VIRTUAL FOLDERS") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        val home = hasTestTag("home-screen")
        compose.onNode(home).performScrollToNode(section)
        compose.onNode(section and hasAnyAncestor(home)).assertIsDisplayed()
        val description = hasTestTag("virtual-folders-description")
        compose.onNode(home).performScrollToNode(description)
        compose.onNode(description and hasAnyAncestor(home)).assertIsDisplayed()

        compose.onNodeWithContentDescription("Locations").performClick()
        val drawer = SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)
        compose.onNode(hasScrollAction() and hasAnyAncestor(drawer)).performScrollToNode(section)
        compose.onNode(section and hasAnyAncestor(drawer)).assertIsDisplayed()
        compose.onNode(description and hasAnyAncestor(drawer)).assertDoesNotExist()
    }

    @Test
    fun homePinDisplaysIndexedResultsAndOpensTheRealParent() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val root = requireNotNull(fixture.graph.local.refFor(fixture.directory.absolutePath))
        val matchingFile = "alpha-note.txt"
        val folder = VirtualFolder(title = "Nested documents", roots = listOf(root), pinHome = true,
            rule = VirtualFolderRule.Group(rules = listOf(
                VirtualFolderRule.Predicate(VirtualRuleField.NAME, VirtualRuleOperator.EQUALS, matchingFile),
            )))
        compose.runOnUiThread {
            viewModel.setVirtualFolders(VirtualFolderConfig(listOf(VirtualFolderSource(root, "Fixture source")), listOf(folder)))
            viewModel.showScreen(Screen.HOME)
        }

        compose.onNodeWithTag("home-screen").performScrollToNode(hasText(folder.title))
        compose.onNode(hasText(folder.title) and hasAnyAncestor(hasTestTag("home-screen"))).performClick()
        awaitText(matchingFile)
        compose.onNodeWithText("Fixture source/alpha", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Select $matchingFile").performClick()
        compose.onNodeWithContentDescription("Selection actions").performClick()
        compose.onNode(hasText("Open containing folder") and hasAnyAncestor(isPopup())).performClick()

        val parent = File(fixture.directory, "alpha").absolutePath
        awaitCondition("Original folder opened", 15_000) {
            val state = viewModel.state.value
            state.view is View.Folder && state.directoryPath == parent && state.selectedEntries.singleOrNull()?.name == matchingFile
        }
        compose.runOnUiThread { viewModel.back(); viewModel.back() }
        awaitCondition("Virtual folder restored", 10_000) {
            val state = viewModel.state.value
            (state.view as? View.VirtualFolder)?.id == folder.id && state.entries.singleOrNull()?.name == matchingFile
        }
    }

    @Test
    fun failedCountOpensSourceDetailsFromBrowserAndSettings() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val storage = MemoryStorageProvider("failed-index-source")
        val blocked = storage.folder(storage.folder(storage.root, "Album"), "Artwork")
        fixture.graph.providers.register(object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = if (parent == blocked) {
                flow { throw StorageException(StorageError.PERMISSION, "Access denied") }
            } else storage.list(parent, complete)
        })
        val source = VirtualFolderSource(storage.root, "Music source", periodic = false)
        val folder = VirtualFolder(title = "Music", roots = listOf(source.ref))
        compose.runOnUiThread {
            viewModel.setVirtualFolders(VirtualFolderConfig(listOf(source), listOf(folder)))
            viewModel.openVirtualFolder(folder.id)
        }
        awaitCondition("Index detected the failure", 15_000) {
            (viewModel.state.value.view as? View.VirtualFolder)?.sources?.singleOrNull()?.failures == 1
        }

        val failedCount = compose.onNodeWithText("1 failed")
        val failedPath = compose.onNodeWithText("Album/Artwork")
        compose.onNodeWithContentDescription("Index status").performClick()
        failedCount.performClick()
        awaitText("Album/Artwork")
        failedPath.assertIsDisplayed()
        compose.onNodeWithText(VirtualIndexFailureStage.LIST_FOLDER.label, substring = true).assertIsDisplayed()
        compose.onNode(hasText("Back") and hasAnyAncestor(isDialog())).performClick()
        failedCount.assertIsDisplayed()
        compose.onNode(hasText("Close") and hasAnyAncestor(isDialog())).performClick()

        compose.runOnUiThread { viewModel.openVirtualFolderSettings() }
        awaitText("1 failed")
        failedCount.performScrollTo().performClick()
        awaitText("Album/Artwork")
        failedPath.assertIsDisplayed()
    }
}
