package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ProcedureSchedule
import com.lunaexplorer.app.model.StoredProcedure
import com.lunaexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
class ProcedureFolderEditorUiTest : RobolectricBrowserUiTest() {
    @Test fun savesMediaMoveAndRecursiveFolderCleanupWithAnEditableMenuShortcut() {
        awaitListing()
        openSettingsPage("Stored procedures")
        click("Add procedure")
        compose.onNodeWithTag("procedure-name").performTextReplacement("Gather media")
        click("Add step")
        click("Action: Copy")
        compose.onNodeWithText("Move").performClick()
        button("Use current folder for Source 1")
        click("Items: Files")
        compose.onNodeWithText("Media files").performClick()
        click("Scope: Top level only")
        compose.onNodeWithText("All levels").performClick()
        button("Use current folder for Destination")
        compose.onNodeWithTag("procedure-place-Destination").performScrollTo().performTextReplacement(" output /{date}")
        click("Create missing folders")
        click("Save step")
        awaitText("1. Move")
        compose.onNodeWithContentDescription("Show in Folder actions").assertIsOn()
        compose.onNodeWithText("Schedule").assertDoesNotExist()
        click("Add step")
        click("Action: Copy")
        compose.onNodeWithText("Delete empty folders").performClick()
        button("Use current folder for Source 1")
        compose.onNodeWithText("Match names").assertDoesNotExist()
        compose.onNodeWithText("Destination").assertDoesNotExist()
        click("Save step")
        awaitText("2. Delete empty folders")
        click("Save procedure")
        awaitCondition("Folder procedure saved", 10_000) { fixture.graph.procedures.procedures.value.isNotEmpty() }
        val saved = fixture.graph.procedures.procedures.value.single()
        assertTrue(saved.showInFolderMenu)
        val folder = ProcedureLocation.currentFolder()
        val move = saved.steps.first()
        assertEquals(OperationType.MOVE, move.type)
        assertEquals(ProcedureSource(folder, "*", recursive = true, kind = ProcedureEntryKind.MEDIA), move.sources.single())
        assertEquals(ProcedureLocation.currentFolder(listOf(" output ", "{date}")), move.destination)
        assertTrue(move.createDestination)
        assertTrue(saved.steps.last().deleteEmptyFolders)
        assertEquals(ProcedureSource(folder), saved.steps.last().sources.single())

        button("Edit Gather media")
        click("Show in Folder actions")
        button("Edit step 1")
        compose.onNodeWithTag("procedure-place-Destination").assertTextEquals(" output /{date}")
        compose.onNodeWithText("Items: Media files").assertExists()
        click("Save step")
        awaitText("2. Delete empty folders")
        button("Edit step 2")
        compose.onNodeWithText("Action: Delete empty folders").assertExists()
        click("Save step")
        awaitText("2. Delete empty folders")
        click("Save procedure")
        awaitCondition("Menu shortcut removed", 10_000) { !fixture.graph.procedures.procedures.value.single().showInFolderMenu }
        assertEquals(saved.steps, fixture.graph.procedures.procedures.value.single().steps)
    }

    @Test fun matchingCleanupAndBackupsKeepTheirOwnScopesWhenReopened() {
        awaitListing()
        val graph = fixture.graph
        val here = ProcedureLocation.currentFolder()
        val fixed = ProcedureLocation(requireNotNull(graph.local.refFor(fixture.directory.absolutePath)))
        val move = ProcedureStep(OperationType.MOVE, listOf(ProcedureSource(here, "*")), destination = fixed)
        val cleanup = ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(here)), deleteEmptyFolders = true)
        val backup = ProcedureStep(OperationType.COPY, listOf(ProcedureSource(here)), destination = fixed,
            copyChanges = ProcedureCopyChanges())
        val procedure = StoredProcedure(name = "Organize", steps = listOf(move, cleanup, backup))
        runBlocking { graph.procedures.save(procedure) }
        openSettingsPage("Stored procedures")
        button("Edit Organize")
        fun changeScope(step: Int, from: String, to: String) {
            button("Edit step $step")
            click("Scope: $from")
            compose.onNodeWithText(to).performClick()
            click("Save step")
            awaitText("3. Copy changes")
        }
        changeScope(1, "Top level only", "Subfolders only")
        changeScope(2, "All levels", "Top level only")
        changeScope(3, "All levels", "Subfolders only")
        click("Save procedure")
        awaitCondition("Scopes saved", 10_000) { graph.procedures.procedures.value.single() != procedure }
        val steps = graph.procedures.procedures.value.single().steps
        assertEquals(ProcedureDepth.SUBFOLDERS_ONLY, steps.first().sources.single().matchDepth)
        assertEquals(ProcedureDepth.TOP_LEVEL, steps[1].folderDepth)
        assertEquals(ProcedureDepth.SUBFOLDERS_ONLY, steps.last().folderDepth)

        button("Edit Organize")
        listOf("Subfolders only", "Top level only", "Subfolders only").forEachIndexed { index, scope ->
            button("Edit step ${index + 1}")
            compose.onNodeWithText("Scope: $scope").assertExists()
            click("Cancel step")
            awaitText("3. Copy changes")
        }
    }

    @Test fun changingAScheduledDestinationToTheCurrentFolderRequiresTurningOffTheSchedule() {
        awaitListing()
        val graph = fixture.graph
        val root = requireNotNull(graph.local.refFor(fixture.directory.absolutePath))
        val step = ProcedureStep(type = OperationType.CREATE_FOLDER, destination = ProcedureLocation(root), name = "Today")
        val scheduled = StoredProcedure(name = "Daily", steps = listOf(step), schedule = ProcedureSchedule(enabled = true))
        runBlocking { graph.procedures.save(scheduled) }
        openSettingsPage("Stored procedures")
        button("Edit Daily")
        button("Edit step 1")
        button("Use current folder for Destination")
        click("Save step")
        awaitText("1. Create folder")
        compose.onNodeWithContentDescription("Schedule").assertIsOn()
        compose.onNodeWithText("Save procedure").assertIsNotEnabled()
        click("Schedule")
        click("Save procedure")
        awaitCondition("Manual procedure saved", 10_000) { graph.procedures.procedures.value.single().schedule?.enabled != true }
        assertEquals(ProcedureLocation.currentFolder(), graph.procedures.procedures.value.single().steps.single().destination)
    }

    @Test fun aRenameStepCanFindOneItemByPatternWithoutDroppingItsFilters() {
        awaitListing()
        openSettingsPage("Stored procedures")
        click("Add procedure")
        compose.onNodeWithTag("procedure-name").performTextReplacement("Rename report")
        click("Add step")
        button("Use current folder for Source 1")
        compose.onNodeWithTag("procedure-source-pattern-0").performScrollTo().performTextReplacement("report*.csv")
        click("Scope: Top level only")
        compose.onNodeWithText("All levels").performClick()
        click("Action: Copy")
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("New name").performScrollTo().performTextReplacement("latest.csv")
        click("Save step")
        awaitText("1. Rename")
        click("Save procedure")
        val saved = fixture.graph.procedures.procedures
        awaitCondition("Rename saved", 10_000) { saved.value.isNotEmpty() }
        val source = saved.value.single().steps.single().sources.single()
        assertEquals("report*.csv", source.pattern)
        assertTrue(source.recursive)
    }

    @Test fun customFiltersKeepLiteralValuesAndSelectionsWhenEdited() {
        awaitListing()
        openSettingsPage("Stored procedures")
        click("Add procedure")
        compose.onNodeWithTag("procedure-name").performTextReplacement("Filtered copies")
        click("Add step")
        button("Use current folder for Source 1")
        click("Custom filters")
        click("Add rule")
        click("Match: ${ProcedureFilterMode.ALL.label}")
        compose.onNodeWithText(ProcedureFilterMode.ANY.label).performClick()
        click("Match case")
        click("Operator: Contains")
        compose.onNodeWithText("Equals").performClick()
        compose.onNodeWithTag("procedure-rule-value-0").performScrollTo().performTextReplacement(" item ")
        click("Add rule")
        compose.onAllNodesWithText("Field: Name").onLast().performScrollTo().performClick()
        compose.onNodeWithText("Hidden").performScrollTo().performClick()
        val hidden = ProcedureField.HIDDEN
        click("Value: ${hidden.choices.first()}")
        compose.onNodeWithText(hidden.choices.last()).performClick()
        compose.onNodeWithTag("procedure-place-Destination").performScrollTo()
            .performTextReplacement(fixture.directory.absolutePath)
        click("Save step")
        awaitText("1. Copy")
        click("Save procedure")
        val saved = fixture.graph.procedures.procedures
        awaitCondition("Filters saved", 10_000) { saved.value.isNotEmpty() }
        fun filters() = saved.value.single().steps.single().sources.single().filters
        val original = filters()
        assertTrue(original.matchCase)
        assertEquals(ProcedureFilterMode.ANY, original.mode)
        assertEquals(" item ", original.rules.first().value)
        assertEquals(ProcedureOperator.EQUALS, original.rules.first().operator)
        assertEquals(hidden, original.rules.last().field)
        assertEquals(hidden.choices.last(), original.rules.last().value)
        button("Edit Filtered copies")
        button("Edit step 1")
        click("Custom filters (2)")
        compose.onNodeWithTag("procedure-rule-value-0").assertTextContains(" item ")
        button("Remove rule 2")
        click("Save step")
        awaitText("1. Copy")
        click("Save procedure")
        awaitCondition("Rule removed", 10_000) { filters().rules.size == 1 }
        assertEquals(original.rules.first(), filters().rules.single())
    }

    private fun click(label: String) { compose.onNodeWithText(label).performScrollTo().performClick() }
    private fun button(description: String) {
        awaitCondition(description, 10_000) {
            compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(description).performScrollTo().performClick()
    }
}
