package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ConflictRow
import com.lunaexplorer.app.model.QueueItem
import com.lunaexplorer.core.ConflictPolicy
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class QueueConflictScrollUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mergingACollisionRevealsTheNewOperation() {
        val collision = QueueItem("collision", "Copy albums", "CONFLICT",
            conflicts = listOf(ConflictRow(directory = true, name = "Albums")))
        val rows = mutableStateOf(List(15) { QueueItem("copy-$it", "Earlier copy $it", "SUCCEEDED") } + collision)
        val focus = mutableStateOf<String?>(null)
        compose.setContent {
            MaterialTheme {
                QueueDialog(rows.value, focus.value, moreHistory = false, onFocusHandled = { focus.value = null }, includeExtension = false,
                    onRemember = {}, onCancel = {}, onConflict = { id, policy, _ ->
                        assertEquals(collision.id, id)
                        assertEquals(ConflictPolicy.MERGE, policy)
                        val retry = QueueItem("retry", "Resolve: Copy albums", "RUNNING")
                        rows.value = listOf(retry) + rows.value.dropLast(1) + collision.copy(status = "RESOLVED", conflicts = emptyList())
                        focus.value = retry.id
                    }, onInspect = {}, onReport = {}, onSaveReport = {},
                    onRemoveHistory = {}, onClearHistory = {}, onShowOlder = {}, onDismiss = {})
            }
        }
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToIndex(15)
        compose.onNodeWithText("Merge").performClick()
        compose.onNode(hasText("Resolve: Copy albums") and hasText("Running")).assertIsDisplayed()
    }
}
