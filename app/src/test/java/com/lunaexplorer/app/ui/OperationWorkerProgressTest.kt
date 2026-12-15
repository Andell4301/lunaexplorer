package com.lunaexplorer.app.ui

import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class OperationWorkerProgressTest : RobolectricBrowserUiTest() {
    @Test fun publishesVerificationWhileWaitingForStorageAndKeepsOnlyCopiedBytesInHistory() {
        awaitListing()
        val graph = fixture.graph
        val storage = MemoryStorageProvider("progress")
        val source = storage.file(storage.root, "sample.txt", "sample")
        val destination = storage.folder(storage.root, "copies")
        val verifying = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val provider = object : StorageProvider by storage {
            override suspend fun openRead(ref: NodeRef): InputStream {
                if (ref != source) {
                    verifying.complete(Unit)
                    resume.await()
                }
                return storage.openRead(ref)
            }
        }
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(source), destination = destination)
        fun item() = graph.database.queue.value.singleOrNull { it.id == request.id }
        graph.providers.register(provider)
        try {
            runBlocking { graph.queue.enqueue(request, "Copy sample") }
            awaitCondition("Verification progress while waiting to read the copy", 15_000) {
                val progress = item()?.progress
                verifying.isCompleted && progress?.transferred == 6L && progress.bytes == 0L
            }
            val progress = requireNotNull(item()?.progress)
            assertEquals("sample.txt", progress.name)
            assertEquals(6L, progress.totalBytes)
            resume.complete(Unit)
            awaitCondition("Copy in history", 15_000) { item()?.isHistoryEntry == true }
            val finished = requireNotNull(item())
            assertEquals("SUCCEEDED", finished.status)
            assertEquals(6L, finished.bytes)
            assertNull(finished.progress)
        } finally {
            resume.complete(Unit)
            graph.providers.unregister(provider)
        }
    }
}
