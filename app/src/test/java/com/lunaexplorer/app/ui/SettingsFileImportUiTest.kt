package com.lunaexplorer.app.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class SettingsFileImportUiTest : RobolectricBrowserUiTest() {
    @Test fun importsAnExistingVersionOneBackupFromSettings() {
        awaitListing()
        val backup = fixture.directory.resolve("original-settings.json").apply {
            writeText("""
                {
                  "luna": 1,
                  "app": "1.10.0",
                  "written": 0,
                  "values": {
                    "files.showHidden": true,
                    "deleting.largeDeleteGb": 7
                  }
                }
            """.trimIndent())
        }
        openSettingsPage("Export and import")
        compose.onNodeWithText("Import settings").performScrollTo().performClick()
        val viewModel = compose.runOnUiThread {
            val activity = compose.activity
            val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
            val chosen = Intent().setData(Uri.fromFile(backup)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, chosen))
            ViewModelProvider(activity)[BrowserViewModel::class.java]
        }

        awaitText("Import 2")
        compose.onNodeWithText("Import 2").performScrollTo().performClick()
        val importAction = hasText("Import settings") and hasClickAction()
        awaitCondition("Settings from the backup are active", 10_000) {
            val preferences = viewModel.state.value.preferences
            preferences.showHidden && preferences.largeDeleteGb == 7 &&
                compose.onAllNodes(importAction).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
