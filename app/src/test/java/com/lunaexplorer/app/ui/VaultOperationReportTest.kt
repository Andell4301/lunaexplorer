package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import com.lunaexplorer.core.*
import com.lunaexplorer.app.LunaApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultOperationReportTest : RobolectricBrowserUiTest() {
    @Test fun savesTheReportForASuccessfulOperation() {
        awaitListing()
        val graph = fixture.graph
        val destination = requireNotNull(graph.local.refFor(fixture.directory.path))
        val title = "Create folder Completed"
        val request = OperationRequest(type = OperationType.CREATE_FOLDER, destination = destination, name = "Completed")
        runBlocking { graph.queue.enqueue(request, title) }
        awaitCondition("Folder creation succeeded", 15_000) {
            graph.database.queue.value.any { it.id == request.id && it.status == "SUCCEEDED" }
        }
        val saved = saveReport(title, "Succeeded")
        assertTrue(saved.readText().contains(title))
    }

    @Test fun savesTheRedactedFailureReportToTheChosenFolder() {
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

            val saved = saveReport("Vault operation", "Failed")
            assertArrayEquals(report.readBytes(), saved.readBytes())
        } finally { graph.providers.unregister(rejecting) }
    }

    private fun saveReport(title: String, status: String): File {
        openQueue()
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText(title) and hasText(status) and inDialog).performClick()
        compose.onNodeWithText("Inspect destination").assertExists()
        compose.onNodeWithText("Share report").assertExists()
        compose.onNode(hasText("Save report") and inDialog).performScrollTo().assertIsDisplayed().performClick()
        for (name in listOf("Test fixture", fixture.token, "alpha")) {
            val row = hasText(name) and inDialog
            awaitCondition("Folder picker shows $name", 15_000) {
                compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(row).performScrollTo().performClick()
        }
        val destination = fixture.directory.resolve("alpha")
        awaitText(destination.absolutePath)
        val choose = hasText("Choose this folder") and inDialog and isEnabled()
        awaitCondition("Destination folder is writable", 15_000) {
            compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(choose).performClick()
        awaitText("Save as")
        val savedName = "saved report.txt"
        compose.onNode(hasSetTextAction() and inDialog).performTextReplacement(savedName)
        compose.onNode(hasText("Save") and inDialog).performClick()
        val saved = destination.resolve(savedName)
        awaitCondition("The report was published", 30_000) {
            saved.isFile && fixture.graph.database.queue.value.any { it.title == "Save $savedName" && it.status == "SUCCEEDED" }
        }
        return saved
    }
}
