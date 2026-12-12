package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class ProcedurePreviewTest {
    private val storage = MemoryStorageProvider("device")
    private val registry = ProviderRegistry(listOf(storage))
    private val input = storage.folder(storage.root, "input")
    private val output = storage.folder(storage.root, "output")
    private val preview = ProcedurePreview(registry)

    @Test fun `preview expands wildcard matches and dated destinations without creating or removing anything`() = runBlocking {
        val file = storage.file(input, "report-01.txt", "report")
        val other = storage.file(input, "notes.txt", "notes")
        val copy = ProcedureStep(OperationType.COPY, listOf(ProcedureSource(ProcedureLocation(input), "report-??.txt")),
            ProcedureLocation(output, listOf("{date}")), createDestination = true)
        val delete = ProcedureStep(OperationType.DELETE, copy.sources)

        val rows = preview.inspect(listOf(copy, delete), ProcedureNames(LocalDateTime.of(2026, 12, 5, 12, 0)))

        assertEquals(listOf(file), rows[0].sources.map { it.entry.ref })
        assertEquals(listOf("2026-12-05"), rows[0].destination?.children)
        assertTrue(rows[0].createsDestination)
        assertEquals(listOf("report-01.txt"), rows[0].targetNames)
        assertEquals(listOf(file), rows[1].sources.map { it.entry.ref })
        assertTrue(rows[1].affectedBy.isEmpty())
        assertTrue(storage.exists(file))
        assertTrue(storage.exists(other))
        assertNull(storage.childRef(output, "2026-12-05"))
    }

    @Test fun `a source produced by an earlier step flags its dependent step`() = runBlocking {
        val file = storage.file(input, "one.txt", "one")
        val copy = ProcedureStep(OperationType.COPY, listOf(ProcedureSource(ProcedureLocation(file))),
            ProcedureLocation(output))
        val next = ProcedureStep(OperationType.RENAME,
            listOf(ProcedureSource(ProcedureLocation(output, listOf("one.txt")))), name = "two.txt",
            conditions = listOf(ProcedureCondition(copy.id, ProcedureConditionTest.SUCCEEDED)))

        val row = preview.inspect(listOf(copy, next))[1]

        assertEquals(listOf(1), row.affectedBy)
        assertNotNull(row.problem)
        assertNull(storage.childRef(output, "one.txt"))
    }

    @Test fun `preview reports destination collisions and skips scanning steps after a stop`() = runBlocking {
        val file = storage.file(input, "name.txt", "incoming")
        val present = storage.file(output, "name.txt", "existing")
        val move = ProcedureStep(OperationType.MOVE, listOf(ProcedureSource(ProcedureLocation(file))),
            ProcedureLocation(output))
        val stop = ProcedureStep(control = ProcedureControl.STOP)
        val delete = ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(ProcedureLocation(input), "*")))

        val rows = preview.inspect(listOf(move, stop, delete))

        assertEquals(setOf("name.txt"), rows[0].existingNames)
        assertTrue(rows[0].problem == null)
        assertEquals(2, rows[2].stoppedBy)
        assertTrue(rows[2].sources.isEmpty())
        assertTrue(storage.exists(file))
        assertEquals("existing", storage.text(present))
    }

    @Test fun `preview filters by current tags and identifies earlier tag changes and copied originals`() = runBlocking {
        val ready = storage.file(input, "ready.txt", "ready")
        val waiting = storage.file(input, "waiting.txt", "waiting")
        val tags = object : ProcedureTags {
            override suspend fun tagged(tag: String) = if (tag == "Ready") setOf(ready) else emptySet()
            override suspend fun change(refs: List<NodeRef>, tag: String, add: Boolean) = fail("Preview changed tags")
        }
        val add = ProcedureStep(sources = listOf(ProcedureSource(ProcedureLocation(waiting))),
            tagAction = ProcedureTagAction(ProcedureTagChange.ADD, "Ready"))
        val copy = ProcedureStep(OperationType.COPY, listOf(ProcedureSource(ProcedureLocation(input), "*", tag = "Ready")),
            ProcedureLocation(output))
        val remove = ProcedureStep(tagAction = ProcedureTagAction(ProcedureTagChange.REMOVE, "Ready", copy.id))

        val rows = ProcedurePreview(registry, tags).inspect(listOf(add, copy, remove))

        assertEquals(listOf(ready), rows[1].sources.map { it.entry.ref })
        assertEquals(listOf(1), rows[1].affectedBy)
        assertEquals(2, rows[2].fromCopyStep)
        assertNull(storage.childRef(output, "ready.txt"))
    }

    @Test fun `cancelled previews propagate cancellation from the provider`() = runBlocking {
        registry.register(object : StorageProvider by storage {
            override fun list(parent: NodeRef, complete: Boolean) = flow<List<Entry>> {
                throw CancellationException("cancelled")
            }
        })
        val step = ProcedureStep(OperationType.DELETE, listOf(ProcedureSource(ProcedureLocation(input), "*")))

        try {
            preview.inspect(listOf(step))
            fail("Preview swallowed cancellation")
        } catch (_: CancellationException) {
            Unit
        }
    }
}
