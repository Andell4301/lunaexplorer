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
    @Test fun customAccentSurvivesSwitchingToSystemAndResetCanBeCancelled() {
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Appearance")
        fun pick(label: String) {
            compose.onNodeWithContentDescription("$label accent").performScrollTo().performClick().assertIsSelected()
        }
        val custom = compose.onNodeWithContentDescription("Custom accent")
        val preset = compose.onNodeWithContentDescription("Graphite accent")
        org.junit.Assert.assertEquals(preset.fetchSemanticsNode().size, custom.fetchSemanticsNode().size)
        custom.assert(!hasText("Custom"))
        custom.assertIsDisplayed().assertIsNotSelected().performClick().assertIsSelected()
        compose.onNode(hasText("Custom") and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Hex").assertIsDisplayed()
        val seed = model.state.value.preferences.accentSeed
        pick("System")
        custom.assertIsDisplayed().assertIsNotSelected()
        compose.onNodeWithText("Hex").assertDoesNotExist()
        pick("Custom")
        org.junit.Assert.assertEquals(seed, model.state.value.preferences.accentSeed)
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithTag("settingsSearchQuery").performTextReplacement("restore defaults")
        compose.onNode(hasText("Reset all settings") and hasClickAction()).performClick()
        compose.onNodeWithText("Reset all settings").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        org.junit.Assert.assertEquals(com.lunaexplorer.app.model.Accent.CUSTOM, model.state.value.preferences.accent)
    }

    @Test fun searchingForBuildInformationShowsVersionAndBuildWithoutPackageDates() {
        awaitListing()
        val context = compose.activity
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        openSettingsPage("Terminal")
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithTag("settingsSearchQuery").performTextReplacement("build number")
        compose.onNode(hasText("App version") and hasClickAction()).performClick()
        compose.onNodeWithText("Luna Explorer ${info.versionName.orEmpty()}").assertIsDisplayed()
        compose.onNodeWithText("Build ${info.longVersionCode}").assertIsDisplayed()
        compose.onNodeWithText("Installed ", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Updated ", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Reset all settings").assertDoesNotExist()
    }

    @Test fun aboutOpensSearchableThirdPartyNoticesAndLunasLicense() {
        awaitListing()
        openSettingsPage("About")
        val link = hasText("Open source licenses") and hasClickAction()
        compose.onNode(link).performScrollTo().performClick()
        fun awaitRow(text: String) {
            val row = hasTestTag("editorRow") and hasText(text, substring = true)
            awaitCondition("License text containing $text", 10_000) {
                compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty()
            }
        }
        awaitRow("third-party licenses and notices")
        compose.onNodeWithContentDescription("Find").performClick()
        compose.onNodeWithTag("findField").performTextReplacement("libmp3lame")
        awaitRow("libmp3lame")
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.onNode(hasText("App license") and hasClickAction()).performClick()
        awaitRow("GPL-3.0-only")
        compose.onNodeWithTag("editorText").assertDoesNotExist()
        compose.onNodeWithText("Third-party notices").performClick()
        awaitRow("third-party licenses and notices")
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNode(link).assertIsDisplayed()
    }

    @Test fun settingsSearchOpensLicensesAndReturnsToTheResults() {
        awaitListing()
        openSettingsPage("Terminal")
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithTag("settingsSearchQuery").performTextReplacement("licences")
        val result = hasText("Open source licenses") and hasClickAction()
        compose.onNode(result).performScrollTo().performClick()
        compose.onNodeWithText("Third-party notices").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithTag("settingsSearchQuery").assertTextContains("licences")
        compose.onNode(result).assertIsDisplayed()
    }

    @Test fun returningFromASettingsPageKeepsTheHomeScrollPosition() {
        awaitListing()
        openSettingsPage("About")
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasContentDescription("Back") and inDialog).performClick()

        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        compose.onNode(hasText("App settings") and heading and inDialog).assertExists()
        compose.onNode(hasText("About") and hasClickAction() and inDialog).assertIsDisplayed()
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
