package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class QueueHistoryUiTest : RobolectricBrowserUiTest() {
    @Test fun removesIndividualAndAllHistoryWhileKeepingQueuedWork() {
        awaitListing()
        val graph = fixture.graph
        val destination = requireNotNull(graph.local.refFor(fixture.directory.path))
        val completed = OperationRequest(type = OperationType.CREATE_FOLDER, destination = destination, name = "Completed")
        val interrupted = completed.copy(id = "interrupted-history", name = "Interrupted")
        val queued = completed.copy(id = "queued-history", name = "Waiting")
        runBlocking { graph.queue.enqueue(completed, "Completed task") }
        awaitCondition("The folder operation finished", 15_000) {
            !graph.queue.execution.isLocked &&
                graph.database.queue.value.any { it.id == completed.id && it.status == "SUCCEEDED" }
        }
        runBlocking {
            graph.database.enqueue(interrupted, "Interrupted task")
            graph.database.finish(interrupted.id, "INTERRUPTED", "Execution interrupted")
            graph.database.enqueue(queued, "Waiting task")
        }
        openQueue()

        operation("Waiting task", "Queued").performClick()
        compose.onNodeWithText("Save report").assertExists()
        compose.onNodeWithText("Remove from history").assertDoesNotExist()
        operation("Waiting task", "Queued").performClick()

        operation("Interrupted task", "Interrupted").performClick()
        compose.onNodeWithText("Remove from history").performScrollTo().performClick()
        compose.onNodeWithText("Remove from history?").assertIsDisplayed()
        compose.onNodeWithText("Remove").performClick()
        awaitCondition("The interrupted entry leaves history", 15_000) {
            graph.database.queue.value.none { it.id == interrupted.id } &&
                compose.onAllNodesWithText("Interrupted task").fetchSemanticsNodes().isEmpty()
        }
        assertNull(runBlocking { graph.database.request(interrupted.id) })
        operation("Completed task", "Succeeded").assertExists()

        compose.onNodeWithText("Clear history").performClick()
        compose.onNodeWithText("Clear operation history?").assertIsDisplayed()
        compose.onNodeWithText("Clear").performClick()
        awaitCondition("Only the queued operation remains", 15_000) {
            graph.database.queue.value.map { it.id } == listOf(queued.id)
        }
        compose.onNodeWithText("Clear history").assertDoesNotExist()
        operation("Waiting task", "Queued").assertExists()
        assertNull(runBlocking { graph.database.request(completed.id) })
        assertNotNull(runBlocking { graph.database.request(queued.id) })
        assertTrue(fixture.directory.resolve("Completed").isDirectory)
    }

    private fun operation(title: String, status: String) =
        compose.onNode(hasText(title) and hasText(status) and hasAnyAncestor(isDialog()))
}
