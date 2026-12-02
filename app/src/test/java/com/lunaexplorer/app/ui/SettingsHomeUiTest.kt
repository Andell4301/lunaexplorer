package com.lunaexplorer.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class SettingsHomeUiTest : RobolectricBrowserUiTest() {
    @Test fun returningFromASettingsPageKeepsTheHomeScrollPosition() {
        awaitListing()
        openSettingsPage("Reset and about")
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasContentDescription("Back") and inDialog).performClick()

        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        compose.onNode(hasText("App settings") and heading and inDialog).assertExists()
        compose.onNode(hasText("Reset and about") and hasClickAction() and inDialog).assertIsDisplayed()
        compose.onNode(hasText("Appearance and navigation") and heading and inDialog).assertIsNotDisplayed()
    }

    @Test fun searchingForASelectionLayoutShowsOneDirectDestination() {
        awaitListing()
        compose.runOnUiThread {
            ViewModelProvider(compose.activity)[BrowserViewModel::class.java].showOverlay(Overlay.Settings)
        }
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasContentDescription("Search settings") and inDialog).performClick()
        compose.onNodeWithTag("settingsSearchQuery").performTextReplacement("Selection bar")
        val result = hasText("Selection bar") and hasClickAction() and !hasTestTag("settingsSearchQuery") and inDialog
        compose.onNode(result).performScrollTo().performClick()
        compose.onNode(hasContentDescription("Remove Copy") and inDialog).assertExists()
    }
}
