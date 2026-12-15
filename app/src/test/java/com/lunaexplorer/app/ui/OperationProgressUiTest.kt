package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.app.model.QueueItem
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class OperationProgressUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun operationsShowLiveFileProgressAndFallBackWhenTheSizeIsUnknown() {
        val progress = OperationProgress("Verifying", "example.mp4", 1024, 4096, 4096, 1024, 1, 2)
        val running = QueueItem("transfer", "Copy videos", "RUNNING", progress = progress)
        val item = mutableStateOf(running)
        compose.setContent {
            MaterialTheme {
                OperationsStrip(item.value, 1, onQueue = {}, onDismiss = {})
                QueueDialog(listOf(item.value), null, false, {}, false, {}, {}, { _, _, _ -> }, {}, {}, {},
                    {}, {}, {}, {})
            }
        }
        val inQueue = hasAnyAncestor(isDialog())
        compose.onNode(hasText("25%", substring = true) and !inQueue).assertExists()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(.5f, 0f..1f)) and inQueue).assertIsDisplayed()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(.25f, 0f..1f)) and inQueue).assertIsDisplayed()
        compose.onNode(hasText("KiB/s", substring = true) and hasText("3s", substring = true) and inQueue).assertIsDisplayed()
        compose.onNode(hasText("example.mp4", substring = true) and inQueue).assertIsDisplayed()
        item.value = running.copy(progress = OperationProgress("Extracting", "file", 2048))
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate) and inQueue).assertExists()
        compose.onAllNodesWithText("25%", substring = true).assertCountEquals(0)
    }
}
