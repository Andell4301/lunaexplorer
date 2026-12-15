package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProcedureLocation
import com.lunaexplorer.core.ProcedureEntryKind
import com.lunaexplorer.core.ProcedureSource
import com.lunaexplorer.core.ProcedureStep
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class FolderProcedureMenuUiTest : RobolectricBrowserUiTest() {
    private fun procedure(name: String, shown: Boolean) = StoredProcedure(
        name = name, showInFolderMenu = shown, steps = listOf(
            ProcedureStep(OperationType.CREATE_FOLDER, destination = ProcedureLocation.currentFolder(), name = "output"),
        ),
    )

    private fun menuItem(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isPopup()))

    @Test fun aBookmarkAsksForTheRunFolderBeforeQueueing() {
        awaitListing()
        val saved = procedure("Current folder task", false)
        runBlocking { fixture.graph.procedures.save(saved) }
        openAlphaFolder()
        awaitText("alpha-note.txt")
        compose.runOnUiThread {
            val vm = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            vm.bookmarks.addProcedure(saved.id, saved.name)
            vm.openBookmark(vm.state.value.bookmarks.single { it.title == saved.name })
        }
        awaitText("Use current folder")
        compose.onNodeWithText("Use current folder").performClick()
        assertTrue(fixture.graph.database.procedureRuns.value.none { it.procedureId == saved.id })
        compose.onNode(hasText("Run") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Bookmark run finished", 15_000) {
            fixture.graph.database.procedureRuns.value.any { it.procedureId == saved.id && it.status == "SUCCEEDED" }
        }
        assertTrue(File(fixture.directory, "alpha/output").isDirectory)
    }

    @Test fun previewThenGatherMediaAndRemoveOnlyNewlyEmptyFolders() {
        awaitListing()
        val root = File(fixture.directory, "alpha")
        val from = File(root, "trip/day1").apply { mkdirs() }
        val photo = File(from, "photo.jpg").apply { writeText("camera") }
        val kept = File(root, "mixed").apply { mkdirs() }
        val audio = File(kept, "song.flac").apply { writeText("music") }
        val note = File(kept, ".note").apply { writeText("hidden") }
        val current = ProcedureLocation.currentFolder()
        val procedure = StoredProcedure(name = "Gather", showInFolderMenu = true, steps = listOf(
            ProcedureStep(OperationType.MOVE, listOf(ProcedureSource(current, "*", recursive = true,
                kind = ProcedureEntryKind.MEDIA)), destination = current),
            ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(current)), deleteEmptyFolders = true),
        ))
        runBlocking { fixture.graph.procedures.save(procedure) }
        openAlphaFolder()
        awaitText("alpha-note.txt")
        openFolderActions()
        menuItem("Stored procedures").performScrollTo().performClick()
        menuItem(procedure.name).performClick()
        compose.onNodeWithText("Preview").performClick()
        awaitCondition("Preview in alpha", 10_000) {
            compose.onAllNodesWithText("photo.jpg", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("song.flac", substring = true).assertExists()
        assertTrue(photo.exists() && audio.exists())
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Run") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Media gathered", 15_000) {
            fixture.graph.database.procedureRuns.value.any { it.procedureId == procedure.id && it.status == "SUCCEEDED" }
        }
        assertEquals("camera", File(root, "photo.jpg").readText())
        assertEquals("music", File(root, "song.flac").readText())
        assertFalse(File(root, "trip").exists())
        assertEquals("hidden", note.readText())
        assertFalse(audio.exists())
    }

    @Test fun oneSubmenuListsOnlyChosenProceduresAndRunsInTheBrowsedFolder() {
        awaitListing()
        val chosen = procedure("Make output", true)
        val other = procedure("Another procedure", true)
        val hidden = procedure("Only in settings", false)
        runBlocking { fixture.graph.procedures.replace(listOf(hidden, chosen, other)) }
        openAlphaFolder()
        awaitText("alpha-note.txt")
        openFolderActions()
        menuItem(chosen.name).assertDoesNotExist()
        menuItem(other.name).assertDoesNotExist()
        menuItem("Stored procedures").performScrollTo().performClick()
        menuItem(other.name).assertIsDisplayed()
        menuItem(hidden.name).assertDoesNotExist()
        menuItem(chosen.name).performClick()
        assertTrue(fixture.graph.database.procedureRuns.value.none { it.procedureId == chosen.id })
        compose.onNode(hasText("Run") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Procedure completed", 15_000) {
            fixture.graph.database.procedureRuns.value.any { it.procedureId == chosen.id && it.status == "SUCCEEDED" }
        }
        assertTrue(File(fixture.directory, "alpha/output").isDirectory)
        assertFalse(File(fixture.directory, "output").exists())
        assertEquals(chosen, runBlocking { fixture.graph.procedures.get(chosen.id) })
    }

    @Test fun anEmptyOrHiddenSubmenuDoesNotAppear() {
        awaitListing()
        val stored = procedure("Make output", false)
        runBlocking { fixture.graph.procedures.save(stored) }
        openFolderActions()
        menuItem("Stored procedures").assertDoesNotExist()
        menuItem("New folder").assertExists()
        runBlocking { fixture.graph.procedures.save(stored.copy(showInFolderMenu = true)) }
        menuItem("Stored procedures").assertExists()
        compose.runOnUiThread {
            val model = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            val preferences = model.state.value.preferences
            val menus = preferences.explorerMenus.withActions(ExplorerSurface.LOCATION_MENU, listOf(ExplorerAction.REFRESH))
            model.setPreferences(preferences.copy(explorerMenus = menus))
        }
        menuItem("Stored procedures").assertDoesNotExist()
        menuItem("Refresh").assertExists()
    }
}
