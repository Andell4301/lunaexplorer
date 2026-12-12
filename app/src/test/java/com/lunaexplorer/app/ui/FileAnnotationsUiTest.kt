package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.View
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class FileAnnotationsUiTest : RobolectricBrowserUiTest() {
    @Test fun collapsedAnnotationFiltersStillApplyToSearch() {
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val beta = model.state.value.entries.single { it.name == "beta.txt" }.ref
        val gamma = model.state.value.entries.single { it.name == "gamma.txt" }.ref
        runBlocking {
            fixture.graph.annotations.changeTags(listOf(beta, gamma), add = setOf("To review"), remove = emptySet())
            fixture.graph.annotations.setComment(beta, "Review on Friday")
        }

        compose.onNodeWithContentDescription("Search this folder").performClick()
        val tag = compose.onNode(hasText("Tag") and hasSetTextAction())
        val comment = compose.onNode(hasText("Comment contains") and hasSetTextAction())
        tag.assertDoesNotExist()
        comment.assertDoesNotExist()

        val filters = compose.onNode(hasText("Tags and comments", substring = true) and hasClickAction())
        filters.performScrollTo().performClick()
        tag.performScrollTo().performTextInput("To review")
        comment.performScrollTo().performTextInput("Friday")
        filters.performScrollTo().performClick()
        tag.assertDoesNotExist()
        comment.assertDoesNotExist()

        compose.onNode(hasText("Search") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Search results apply both annotation filters", 15_000) {
            val state = model.state.value
            state.view is View.Search && !state.searching && state.entries.map { it.ref } == listOf(beta)
        }
    }

    @Test fun batchTagsFilesAndFoldersAndEditsFolderComment() {
        awaitListing()
        val folder = fixture.directory.resolve("alpha")
        val file = fixture.directory.resolve("to-review.txt").apply { writeText("review") }
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { model.refresh() }
        awaitText(file.name)
        val entries = model.state.value.entries.filter { it.name == folder.name || it.name == file.name }
        compose.runOnUiThread { model.showOverlay(Overlay.Properties(entries)) }

        compose.onNodeWithText("Edit file tags").performScrollTo().performClick()
        awaitText("Tag name")
        compose.onNodeWithText("Tag name").performTextInput("To review")
        compose.onNodeWithText("Add tag").performClick()
        compose.onNodeWithText("Save").performClick()
        awaitText("FILE TAGS")
        awaitText("To review")

        fun showProperties(name: String) {
            compose.runOnUiThread { model.showOverlay(Overlay.Properties(listOf(entries.first { it.name == name }))) }
            awaitText("To review")
        }
        showProperties(file.name)
        showProperties(folder.name)
        compose.onNodeWithText("Edit comment").performScrollTo().performClick()
        compose.onNode(hasText("Comment") and hasSetTextAction()).performTextInput("Review on Friday")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        awaitText("Edit comment")
        awaitText("Review on Friday")

        showProperties(file.name)
        compose.onNodeWithText("Review on Friday").assertDoesNotExist()
        showProperties(folder.name)
        awaitText("Review on Friday")

        compose.runOnUiThread { model.showOverlay(Overlay.FileTags(entries)) }
        awaitText("Tag name")
        compose.onNode(hasText("To review") and hasClickAction()).performClick()
        compose.onNodeWithText("Save").performClick()
        awaitCondition("Tag editor closed", 15_000) { model.state.value.overlay == null }
        compose.runOnUiThread { model.showOverlay(Overlay.Properties(listOf(entries.first { it.directory }))) }
        awaitText("Review on Friday")
        compose.onNodeWithText("To review").assertDoesNotExist()
    }
}
