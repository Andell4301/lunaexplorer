package com.lunaexplorer.app.ui

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExtractPlan
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.OverwriteDeleteDefault
import com.lunaexplorer.app.model.Screen
import com.lunaexplorer.core.ArchiveFormat
import com.lunaexplorer.core.ArchiveOptions
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.ZipEncryption
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class ArchiveTrashUiTest : RobolectricBrowserUiTest() {
    private val viewModel get() = compose.runOnUiThread {
        ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
    }

    private fun recycle(entry: Entry): Entry {
        compose.runOnUiThread { viewModel.operations.deleteEntries(listOf(entry), toBin = true) }
        awaitCondition("Source recycled", 15_000) {
            fixture.graph.database.trash.value.any { it.originalName == entry.name }
        }
        val ref = fixture.graph.database.trash.value.single { it.originalName == entry.name }.ref
        return runBlocking { fixture.graph.providers.provider(ref).stat(ref) }
    }

    private fun awaitOperation(title: String) {
        awaitCondition("$title completed", 15_000) {
            fixture.graph.database.queue.value.any { it.title == title && it.status == "SUCCEEDED" }
        }
    }

    private fun assertRetained(entry: Entry) {
        assertEquals(entry.ref, runBlocking { fixture.graph.providers.provider(entry.ref).stat(entry.ref).ref })
        assertTrue(fixture.graph.database.trash.value.any { it.ref == entry.ref })
    }

    private fun assertRemoved(entry: Entry) {
        val error = assertThrows(StorageException::class.java) {
            runBlocking { fixture.graph.providers.provider(entry.ref).stat(entry.ref) }
        }
        assertEquals(StorageError.NOT_FOUND, error.reason)
        assertFalse(fixture.graph.database.trash.value.any { it.ref == entry.ref })
    }

    @Test fun emptyingTheBinUsesTheOverwritePreferenceAndAllowsOptingOut() {
        awaitListing()
        val source = recycle(viewModel.state.value.entries.single { it.name == "beta.txt" })
        val model = viewModel
        compose.runOnUiThread {
            model.setPreferences(model.state.value.preferences.copy(overwriteDeleteDefault = OverwriteDeleteDefault.EVERYWHERE))
            model.showScreen(Screen.RECYCLE_BIN)
        }
        awaitText("Empty bin")
        compose.onNodeWithText("Empty bin").performClick()
        awaitText("Overwrite then delete")
        compose.onNodeWithContentDescription("Overwrite then delete").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("Cancel").performClick()
        assertRetained(source)
    }

    @Test fun archivingRemovesTrashRecordOnlyAfterSourceDeletion() {
        awaitListing()
        val source = recycle(viewModel.state.value.entries.single { it.name == "beta.txt" })

        compose.runOnUiThread {
            viewModel.operations.createArchive(listOf(source), "kept.zip", ArchiveOptions(ArchiveFormat.ZIP))
        }
        awaitOperation("Create archive kept.zip")
        assertRetained(source)

        compose.runOnUiThread {
            viewModel.operations.createArchive(listOf(source), "removed.zip", ArchiveOptions(ArchiveFormat.ZIP),
                deleteAfter = true)
        }
        awaitOperation("Create archive removed.zip")
        assertTrue(File(fixture.directory, "removed.zip").isFile)
        assertRemoved(source)
    }

    @Test fun localArchiveSelectedFromAListingOffersOverwriteWhenDeletingAfterExtraction() {
        awaitListing()
        val model = viewModel
        ZipOutputStream(fixture.directory.resolve("listed.zip").outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("note.txt"))
            zip.write("contents".toByteArray())
            zip.closeEntry()
        }
        compose.runOnUiThread { model.refresh() }
        awaitCondition("Archive listed", 10_000) { model.state.value.entries.any { it.name == "listed.zip" } }
        compose.runOnUiThread {
            model.setPreferences(model.state.value.preferences.copy(overwriteDeleteDefault = OverwriteDeleteDefault.EVERYWHERE))
            model.toggleSelection(model.state.value.entries.single { it.name == "listed.zip" }.ref)
            model.showOverlay(Overlay.Extract)
        }
        awaitText("Delete archive after extraction")
        compose.onNodeWithText("Delete archive after extraction").performScrollTo().performClick()
        awaitText("Overwrite then delete")
        compose.onNodeWithText("Overwrite then delete").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("Choose folder").performClick()
        awaitCondition("Extraction carried", 10_000) { model.state.value.clipboard?.extract != null }
        val plan = requireNotNull(model.state.value.clipboard?.extract)
        assertTrue(plan.deleteAfter)
        assertFalse(plan.overwriteSource)
    }

    @Test fun extractionRemovesTrashRecordOnlyAfterArchiveDeletion() {
        awaitListing()
        val archive = File(fixture.directory, "input.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("sample.txt"))
            zip.write("Archived content".toByteArray())
            zip.closeEntry()
        }
        val ref = requireNotNull(fixture.graph.local.refFor(archive.absolutePath))
        val source = recycle(runBlocking { fixture.graph.providers.provider(ref).stat(ref) })

        compose.runOnUiThread { viewModel.operations.extractArchive(source, ExtractPlan("kept")) }
        awaitOperation("Extract ${source.name}")
        assertRetained(source)
        val completed = fixture.graph.database.queue.value.map { it.id }.toSet()

        compose.runOnUiThread { viewModel.operations.extractArchive(source, ExtractPlan("removed", deleteAfter = true)) }
        awaitCondition("Extraction and archive deletion completed", 15_000) {
            fixture.graph.database.queue.value.any { it.id !in completed && it.status == "SUCCEEDED" }
        }
        assertTrue(File(fixture.directory, "removed/sample.txt").isFile)
        assertRemoved(source)
    }

    @Test fun mergingAnEncryptedZipCarriesItsPasswordAndDeletesTheSourceAfterExtraction() {
        awaitListing()
        val graph = fixture.graph
        val directory = requireNotNull(graph.local.refFor(fixture.directory.path))
        val source = fixture.directory.resolve("beta.txt")
        val archive = runBlocking {
            val created = graph.archives.create(listOf(requireNotNull(graph.local.refFor(source.path))), directory,
                "locked.zip", ArchiveOptions(ArchiveFormat.ZIP, encryption = ZipEncryption.AES_256, password = "secret")).last()
            graph.local.stat(requireNotNull(created.produced))
        }
        val folder = fixture.directory.resolve("locked").apply { mkdir() }
        val other = folder.resolve("other.txt").apply { writeText("original") }
        compose.runOnUiThread {
            viewModel.operations.extractArchive(archive, ExtractPlan("locked", "secret", deleteAfter = true))
        }
        awaitCondition("The folder collision awaits a decision", 15_000) {
            graph.database.queue.value.any { it.status == "CONFLICT" && it.conflictFolders }
        }
        assertTrue(fixture.directory.resolve("locked.zip").exists())
        openQueue()
        compose.onNodeWithText("Merge").performScrollTo().performClick()
        awaitCondition("The merge extracted the encrypted file", 15_000) {
            graph.database.queue.value.any { it.status == "SUCCEEDED" } && !fixture.directory.resolve("locked.zip").exists()
        }
        assertEquals(source.readText(), folder.resolve("beta.txt").readText())
        assertEquals("original", other.readText())
    }
}
