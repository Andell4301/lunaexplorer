package com.lunaexplorer.core

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProcedureEmptyFoldersTest {
    private val storage = MemoryStorageProvider("device")
    private val root = storage.folder(storage.root, "selected")
    private val registry = ProviderRegistry(listOf(storage))
    private val cleanup = ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(ProcedureLocation(root))),
        deleteEmptyFolders = true)

    private suspend fun runSteps(vararg steps: ProcedureStep, providers: ProviderRegistry = registry) =
        ProcedureExecution(ProcedurePlanner(providers), OperationEngine(providers)).run(
            OperationRequest(type = OperationType.PROCEDURE, steps = steps.toList()), onStep = { _, _ -> }, onEvent = {})

    @Test fun `preview and execution prune empty branches from the bottom and leave hidden files and trash alone`() = runBlocking {
        val empty = storage.folder(root, "empty")
        val leaf = storage.folder(empty, "nested")
        val mixed = storage.folder(root, "mixed")
        val removable = storage.folder(mixed, "other")
        val hidden = storage.file(mixed, ".hidden", "")
        val bin = storage.folder(root, RecycleBin.FOLDER)
        val trashed = storage.folder(bin, "saved")

        val preview = ProcedurePreview(registry).inspect(listOf(cleanup)).single()
        assertNull(preview.problem)
        assertEquals(setOf(leaf, empty, removable), preview.sources.map { it.entry.ref }.toSet())
        assertEquals(listOf("selected", "empty"), preview.sources.single { it.entry.ref == leaf }.parentNames)
        assertTrue(storage.deleted.isEmpty())
        val result = runSteps(cleanup)
        assertTrue(result.successful)
        assertEquals(3, result.steps.single().outputCount)
        assertEquals(setOf(leaf, empty, removable), storage.deleted.toSet())
        assertTrue(storage.deleted.indexOf(leaf) < storage.deleted.indexOf(empty))
        assertTrue(storage.exists(root) && storage.exists(trashed) && storage.exists(hidden))
        assertEquals(0, runSteps(cleanup).steps.single().outputCount)
    }

    @Test fun `top level cleanup checks immediate folders without reading deeper directories`() = runBlocking {
        val empty = storage.folder(root, "empty")
        val parent = storage.folder(root, "parent")
        val leaf = storage.folder(parent, "nested")
        val guarded = object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = storage.list(parent, complete).also {
                assertTrue(complete)
                assertNotEquals(leaf, parent)
            }
        }
        val providers = ProviderRegistry(listOf(guarded))
        val step = cleanup.copy(folderDepth = ProcedureDepth.TOP_LEVEL)
        val preview = ProcedurePreview(providers).inspect(listOf(step)).single()
        assertEquals(listOf(empty), preview.sources.map { it.entry.ref })
        assertTrue(runSteps(step, providers = providers).successful)
        assertEquals(listOf(empty), storage.deleted)
        assertTrue(storage.exists(parent) && storage.exists(leaf))
    }

    @Test fun `subfolders only cleanup preserves direct children even when they become empty`() = runBlocking {
        val empty = storage.folder(root, "empty")
        val parent = storage.folder(root, "parent")
        val middle = storage.folder(parent, "middle")
        val leaf = storage.folder(middle, "leaf")
        val step = cleanup.copy(folderDepth = ProcedureDepth.SUBFOLDERS_ONLY)
        val preview = ProcedurePreview(registry).inspect(listOf(step)).single()
        assertEquals(listOf(leaf, middle), preview.sources.map { it.entry.ref })
        assertTrue(runSteps(step).successful)
        assertEquals(listOf(leaf, middle), storage.deleted)
        assertTrue(storage.exists(parent) && storage.exists(empty))
    }

    @Test fun `cleanup skips a nested folder moved to the top level after previewing its scope`() = runBlocking {
        val nested = storage.folder(storage.folder(root, "parent"), "nested")
        val step = cleanup.copy(folderDepth = ProcedureDepth.SUBFOLDERS_ONLY)
        val request = ProcedurePlanner(registry).plan(step).single()
        storage.canRelocate = true
        requireNotNull(storage.relocate(nested, root, "nested"))
        val result = OperationEngine(registry).run(request)
        assertEquals(StorageError.CONFLICT, result.outcomes.single().error)
        assertTrue(storage.exists(nested))
    }

    @Test fun `cleanup sees an earlier move and preserves the source folder itself`() = runBlocking {
        val nested = storage.folder(root, "album")
        storage.file(nested, "image.jpg", "image data")
        val destination = storage.folder(storage.root, "out")
        val move = ProcedureStep(OperationType.MOVE,
            listOf(ProcedureSource(ProcedureLocation(root), "*.jpg", recursive = true)), ProcedureLocation(destination))
        val preview = ProcedurePreview(registry).inspect(listOf(move, cleanup)).last()
        assertTrue(preview.sources.isEmpty())
        assertEquals(listOf(1), preview.affectedBy)
        val result = runSteps(move, cleanup)
        assertTrue(result.successful)
        assertEquals(listOf(1, 1), result.steps.map { it.outputCount })
        assertEquals("image data", storage.text(requireNotNull(storage.childRef(destination, "image.jpg"))))
        assertTrue(storage.exists(root))
        assertFalse(storage.exists(nested))
    }

    @Test fun `a new file arriving during cleanup is never recursively deleted`() = runBlocking {
        val parent = storage.folder(root, "album")
        val leaf = storage.folder(parent, "new")
        val request = ProcedurePlanner(registry).plan(cleanup).single()
        val events = mutableListOf<OperationEvent>()
        val result = OperationEngine(registry).run(request) { event ->
            events += event
            if (event is OperationEvent.Progress && event.source == leaf) storage.file(leaf, "late", "keep me")
        }
        assertTrue(result.outcomes.all { it.status == ItemStatus.SKIPPED })
        assertTrue(events.none { it is OperationEvent.SourceChanged })
        assertTrue(storage.deleted.isEmpty())
        assertEquals("keep me", storage.text(requireNotNull(storage.childRef(leaf, "late"))))
    }

    @Test fun `cleanup refuses an item moved outside the selected tree after planning`() = runBlocking {
        val empty = storage.folder(root, "empty")
        val elsewhere = storage.folder(storage.root, "elsewhere")
        val request = ProcedurePlanner(registry).plan(cleanup).single()
        storage.canRelocate = true
        requireNotNull(storage.relocate(empty, elsewhere, "empty"))
        val result = OperationEngine(registry).run(request)
        assertFalse(result.successful)
        assertTrue(storage.exists(empty))
    }

    @Test fun `cleanup requires complete listings and never follows links`() = runBlocking {
        val linked = storage.folder(root, "linked")
        val child = storage.folder(linked, "keep")
        val empty = storage.folder(root, "remove")
        val guarded = object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = flow {
                assertTrue(complete)
                assertNotEquals(linked, parent)
                storage.list(parent, complete).collect { batch ->
                    emit(batch.map { if (it.ref == linked) it.copy(link = true) else it })
                }
            }
        }
        val result = runSteps(cleanup, providers = ProviderRegistry(listOf(guarded)))
        assertTrue(result.successful)
        assertEquals(listOf(empty), storage.deleted)
        assertTrue(storage.exists(child))
    }
}
