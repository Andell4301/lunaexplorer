package com.lunaexplorer.app.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.PathProbe
import com.lunaexplorer.core.FileAnnotation
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.OperationEngine
import com.lunaexplorer.core.OperationEvent
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.ProviderRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FileAnnotationsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val databasePath get() = temporary.root.resolve("annotations.db").absolutePath

    @Test fun `a folder rename carries child annotations across database reopen and deletion`() = runBlocking {
        val directory = temporary.newFolder()
        val project = directory.resolve("Old project").apply { mkdir() }
        val document = project.resolve("draft.txt").apply { writeText("unchanged") }
        val local = LocalStorageProvider(listOf(LocalRoot("test", "Test", directory)), probe = PathProbe.OF_FILESYSTEM)
        val providers = ProviderRegistry(listOf(local))
        val engine = OperationEngine(providers)
        val oldFolder = requireNotNull(local.refFor(project.absolutePath))
        val oldDocument = requireNotNull(local.refFor(document.absolutePath))
        LunaDatabase(context, databasePath).use { database ->
            val annotations = FileAnnotations(database, providers, "transient")
            annotations.changeTags(listOf(oldDocument, oldFolder), setOf(" Project "), emptySet())
            annotations.setComment(oldDocument, "First line\nSecond line")
        }
        LunaDatabase(context, databasePath).use { database ->
            val annotations = FileAnnotations(database, providers, "transient")
            assertTrue(engine.run(OperationRequest(type = OperationType.RENAME, sources = listOf(oldFolder), name = "New project")) {
                if (it is OperationEvent.SourceChanged) annotations.sourceChanged(it)
            }.successful)
            val root = local.roots().single().ref
            val renamed = requireNotNull(local.child(root, "New project")).ref
            val file = requireNotNull(local.child(renamed, "draft.txt")).ref
            assertNotEquals(oldDocument, file)
            assertEquals(setOf(renamed, file), annotations.tagged(" Project "))
            assertEquals(FileAnnotation(setOf(" Project "), "First line\nSecond line"), annotations.get(listOf(file))[file])
            assertTrue(engine.run(OperationRequest(type = OperationType.DELETE, sources = listOf(renamed))) {
                if (it is OperationEvent.SourceChanged) annotations.sourceChanged(it)
            }.successful)
            assertTrue(annotations.snapshot().isEmpty())
        }
    }

    @Test fun `a partially completed folder move carries only annotations for removed sources`() = runBlocking {
        val source = MemoryStorageProvider("source")
        val destination = MemoryStorageProvider("destination")
        val folder = source.folder(source.root, "Project")
        val kept = source.file(folder, "kept.txt", "kept")
        val moved = source.file(folder, "moved.txt", "moved")
        source.deleteFailures += kept
        val providers = ProviderRegistry(listOf(source, destination))
        LunaDatabase(context, databasePath).use { database ->
            val annotations = FileAnnotations(database, providers, "transient")
            annotations.changeTags(listOf(folder, kept, moved), setOf("Project"), emptySet())
            annotations.setComment(moved, "Verified copy")
            assertFalse(OperationEngine(providers).run(
                OperationRequest(type = OperationType.MOVE, sources = listOf(folder), destination = destination.root),
            ) {
                if (it is OperationEvent.SourceChanged) annotations.sourceChanged(it)
            }.successful)
            val published = requireNotNull(destination.childRef(destination.root, "Project"))
            val movedFile = requireNotNull(destination.childRef(published, "moved.txt"))
            assertEquals(setOf(folder, kept, movedFile), annotations.tagged("Project"))
            assertEquals("Verified copy", annotations.get(listOf(movedFile))[movedFile]?.comment)
        }
    }
}
