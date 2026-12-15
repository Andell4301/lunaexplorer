package com.lunaexplorer.core

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProcedureFolderRunTest {
    private val storage = MemoryStorageProvider("device").apply { canRelocate = true }
    private val links = mutableSetOf<NodeRef>()
    private val excluded = mutableSetOf<NodeRef>()
    private val provider = object : StorageProvider by storage {
        override suspend fun stat(ref: NodeRef) = storage.stat(ref).copy(link = ref in links)

        override suspend fun child(parent: NodeRef, name: String) =
            storage.child(parent, name)?.let { it.copy(link = it.ref in links) }

        override fun list(parent: NodeRef, complete: Boolean) = storage.list(parent, complete).map { batch ->
            assertFalse("A recursive match should not enter $parent", parent in excluded)
            batch.map { if (it.ref in links) it.copy(link = true) else it }
        }
    }
    private val registry = ProviderRegistry(listOf(provider))
    private val media = ProcedureSource(ProcedureLocation.currentFolder(), "*", recursive = true, kind = ProcedureEntryKind.MEDIA)

    private suspend fun run(steps: List<ProcedureStep>) =
        ProcedureExecution(ProcedurePlanner(registry), OperationEngine(registry)).run(
            OperationRequest(type = OperationType.PROCEDURE, steps = steps), onStep = { _, _ -> }, onEvent = {})

    @Test fun `a missing run folder blocks the entire procedure including earlier fixed steps`() {
        val steps = listOf(
            ProcedureStep(OperationType.CREATE_FOLDER, destination = ProcedureLocation(storage.root), name = "Fixed"),
            ProcedureStep(OperationType.CREATE_FOLDER, destination = ProcedureLocation.currentFolder(), name = "Relative"),
        )
        assertThrows(IllegalArgumentException::class.java) { runBlocking { run(steps) } }
        runBlocking {
            assertNull(storage.childRef(storage.root, "Fixed"))
            val chosen = storage.folder(storage.root, "Chosen")
            assertTrue(run(steps.inFolder(chosen)).successful)
            assertNotNull(storage.childRef(storage.root, "Fixed"))
            assertNotNull(storage.childRef(chosen, "Relative"))
            assertNull(storage.childRef(chosen, "Fixed"))
        }
    }

    @Test fun `destructive actions must select items inside the chosen folder and cannot traverse a link`() = runBlocking {
        val chosen = storage.folder(storage.root, "Chosen")
        val linked = storage.folder(chosen, "link")
        val file = storage.file(linked, "item", "keep")
        links += linked
        fun delete(vararg path: String) = listOf(ProcedureStep(OperationType.DELETE,
            listOf(ProcedureSource(ProcedureLocation.currentFolder(path.toList())))))
        assertThrows(IllegalArgumentException::class.java) { delete().inFolder(chosen) }
        assertThrows(IllegalArgumentException::class.java) { delete("..").inFolder(chosen) }
        assertThrows(IllegalArgumentException::class.java) { delete("item").inFolder(NodeRef("vault-test", "root")) }
        val steps = delete("link", "item").inFolder(chosen)
        assertNotNull(ProcedurePreview(registry).inspect(steps).single().problem)
        assertFalse(run(steps).successful)
        assertTrue(storage.exists(file))
    }

    @Test fun `a relative destination that becomes a link during creation cannot receive a copy`() {
        val engine = OperationEngine(registry)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                val file = storage.file(storage.root, "report", "data")
                val step = ProcedureStep(OperationType.COPY, listOf(ProcedureSource(ProcedureLocation(file))),
                    ProcedureLocation.currentFolder(listOf("Output")), createDestination = true)
                ProcedurePlanner(registry).plan(listOf(step).inFolder(storage.root).single()) { request ->
                    engine.run(request).also { links += requireNotNull(storage.childRef(storage.root, "Output")) }
                }
            }
        }
    }

    @Test fun `the same procedure flattens media within each chosen folder then prunes only empty descendants`() = runBlocking {
        val steps = listOf(
            ProcedureStep(OperationType.MOVE, listOf(media), ProcedureLocation.currentFolder()),
            ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(ProcedureLocation.currentFolder())), deleteEmptyFolders = true),
        )
        val first = storage.folder(storage.root, "First")
        val second = storage.folder(storage.root, "Second")
        val album = storage.folder(first, "photos")
        val photo = storage.file(storage.folder(album, "trip"), "img.JPG", "photo")
        val mixed = storage.folder(first, "mixed")
        val movie = storage.file(mixed, "video.mp4", "video")
        val note = storage.file(mixed, "note.txt", "note")
        val audio = storage.file(first, "song.mp3", "audio")
        val trash = storage.folder(first, RecycleBin.FOLDER)
        val trashed = storage.file(trash, "old.mp3", "deleted")
        val linked = storage.folder(first, "link")
        val privateFile = storage.file(linked, "other.png", "private")
        links += linked
        excluded += listOf(linked, trash)
        val otherAlbum = storage.folder(second, "photos")
        val otherPhoto = storage.file(otherAlbum, "img.JPG", "other")

        val firstRun = steps.inFolder(first)
        val secondRun = steps.inFolder(second)
        val preview = ProcedurePreview(registry).inspect(firstRun)
        assertNull(preview.first().problem)
        assertEquals(setOf(photo, movie), preview.first().sources.map { it.entry.ref }.toSet())
        assertTrue(preview.first().existingNames.isEmpty())
        assertEquals(listOf(1), preview.last().affectedBy)
        val result = run(firstRun)
        assertTrue(result.summary(), result.successful)
        assertEquals(listOf(2, 2), result.steps.map { it.outputCount })
        assertEquals("photo", storage.text(requireNotNull(storage.childRef(first, "img.JPG"))))
        assertEquals("video", storage.text(requireNotNull(storage.childRef(first, "video.mp4"))))
        assertEquals(audio, storage.childRef(first, "song.mp3"))
        assertFalse(storage.exists(album))
        assertTrue(listOf(first, mixed, note, linked, privateFile, trash, trashed, otherAlbum, otherPhoto).all(storage::exists))

        assertTrue(run(secondRun).successful)
        assertFalse(storage.exists(otherAlbum))
        assertEquals("other", storage.text(requireNotNull(storage.childRef(second, "img.JPG"))))
        assertEquals("photo", storage.text(requireNotNull(storage.childRef(first, "img.JPG"))))
    }

    @Test fun `a relative destination is excluded from recursive copy and move selections`() = runBlocking {
        for (type in listOf(OperationType.COPY, OperationType.MOVE)) {
            val folder = storage.folder(storage.root, type.name)
            val output = storage.folder(folder, "Collected")
            val saved = storage.folder(output, "saved")
            excluded += saved
            val existing = storage.file(output, "existing.MOV", "existing")
            val retained = storage.file(saved, "private.jpg", "retained")
            val direct = storage.file(folder, "direct.mp3", "top")
            val nested = storage.file(storage.folder(folder, "photos"), "nested.png", "nested")
            val steps = listOf(ProcedureStep(type, listOf(media),
                ProcedureLocation.currentFolder(listOf("Collected")))).inFolder(folder)
            val preview = ProcedurePreview(registry).inspect(steps).single()
            assertNull(preview.problem)
            assertEquals(setOf(direct, nested), preview.sources.map { it.entry.ref }.toSet())
            val result = run(steps)
            assertTrue(result.summary(), result.successful)
            assertEquals(2, result.steps.single().outputCount)
            assertEquals("top", storage.text(requireNotNull(storage.childRef(output, "direct.mp3"))))
            assertEquals("nested", storage.text(requireNotNull(storage.childRef(output, "nested.png"))))
            assertEquals(existing, storage.childRef(output, "existing.MOV"))
            assertEquals(retained, storage.childRef(saved, "private.jpg"))
            assertNull(storage.childRef(output, "private.jpg"))
            assertEquals(type == OperationType.COPY, storage.childRef(folder, "direct.mp3") != null)
        }
    }
}
