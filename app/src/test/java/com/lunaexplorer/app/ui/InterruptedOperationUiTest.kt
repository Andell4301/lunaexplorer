package com.lunaexplorer.app.ui

import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class InterruptedOperationUiTest : RobolectricBrowserUiTest() {
    @Test fun dismissingTheInterruptedBannerKeepsTheOperationInHistory() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val vault = NodeRef("vault-closed", "root")
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(NodeRef("local", "source")),
            destination = vault, vaultConfirmed = true)
        runBlocking { fixture.graph.database.enqueue(request, "Private copy") }
        awaitCondition("Queued copy observed", 10_000) {
            viewModel.state.value.operations.any { it.id == request.id && it.status == "QUEUED" }
        }
        runBlocking {
            fixture.graph.database.journal(request.id, "Staging recorded", listOf(NodeRef(vault.provider, "history-id")))
            fixture.graph.database.closeVault(vault.provider)
        }
        awaitCondition("Interrupted copy opens operations", 10_000) { viewModel.state.value.overlay == Overlay.Queue }
        closeQueue()

        compose.onNodeWithText("Details").performClick()
        compose.onNode(hasText("Interrupted") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.runOnUiThread {
            assertEquals(0, compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
        closeQueue()
        compose.onNodeWithContentDescription("Dismiss interrupted operation").performClick()
        awaitCondition("Banner dismissed", 10_000) { viewModel.state.value.leadOperation == null }
        compose.onNodeWithContentDescription("Dismiss interrupted operation").assertDoesNotExist()

        openQueue()
        compose.onNode(hasText("Interrupted") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }
}
