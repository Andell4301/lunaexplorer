package com.lunaexplorer.app.ui

import com.lunaexplorer.core.*
import com.lunaexplorer.app.LunaApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultOperationReportTest : RobolectricBrowserUiTest() {
    @Test fun reportsRemoteFailureWithoutTheFilenameOrServerMessage() {
        awaitListing()
        val graph = fixture.graph
        val storage = MemoryStorageProvider("${VAULT_PROVIDER_PREFIX}test")
        val rejecting = object : StorageProvider by storage {
            override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry {
                val denied = StorageException(StorageError.CONFLICT, "private server details",
                    detail = StorageFailureDetail.Http(StorageHttpMethod.LOCK, 423))
                throw IOException("failure at private-endpoint", denied)
            }
        }
        graph.providers.register(rejecting)
        try {
            val source = fixture.directory.resolve("private-source.txt").apply { writeText("secret") }
            val request = OperationRequest(type = OperationType.COPY, sources = listOf(requireNotNull(graph.local.refFor(source.path))),
                destination = storage.root, vaultConfirmed = true)
            runBlocking { graph.queue.enqueue(request, "Vault operation") }
            awaitCondition("Vault upload failed", 15_000) { graph.database.queue.value.any { it.id == request.id && it.status == "FAILED" } }
            val report = fixture.directory.resolve("report.txt")
            runBlocking { graph.database.exportReport(request.id, report) }
            val text = report.readText()
            assertTrue(text.contains("LOCK") && text.contains("423"))
            for (privateDetail in listOf(source.name, "private server details", "private-endpoint")) assertFalse(text.contains(privateDetail))
        } finally { graph.providers.unregister(rejecting) }
    }
}
