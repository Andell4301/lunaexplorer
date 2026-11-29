package com.lunaexplorer.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Screen
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h1100dp-xhdpi")
class SidebarSettingsUiTest : RobolectricBrowserUiTest() {
    private val drawer = SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle) and
        SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)

    @Test
    fun sidebarShowsSelectedShortcutsAndHidesEmptySections() {
        awaitListing()
        compose.runOnUiThread {
            val viewModel = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            viewModel.navigate(requireNotNull(viewModel.state.value.location))
        }
        openAlphaFolder()
        awaitText("alpha-note.txt")
        openDrawer()
        drawerText("Storage").assertIsDisplayed()
        drawerText("Photos").assertIsDisplayed()
        drawerText(fixture.token).assertIsDisplayed()

        openSidebarSettings()
        changeShortcut("Storage analysis")
        changeShortcut("Photos")
        setRecentCount(1f)
        closeSettings()
        openDrawer()
        drawerText("Applications").assertIsDisplayed()
        drawerText("Video").assertIsDisplayed()
        drawerText("RECENT").assertIsDisplayed()
        drawerText("alpha").assertIsDisplayed()
        drawerText("Storage").assertDoesNotExist()
        drawerText("Photos").assertDoesNotExist()
        drawerText(fixture.token).assertDoesNotExist()

        openSidebarSettings()
        for (label in listOf("Applications", "Stored procedures", "Video", "Audio", "Documents", "Archives", "App packages")) {
            changeShortcut(label)
        }
        setRecentCount(0f)
        closeSettings()
        openDrawer()
        drawerText("STORAGE").assertIsDisplayed()
        drawerText("TOOLS").assertDoesNotExist()
        drawerText("ON THIS DEVICE").assertDoesNotExist()
        drawerText("RECENT").assertDoesNotExist()
        drawerText("alpha").assertDoesNotExist()
    }

    @Test
    fun homeToolsCanBeAddedToTheSidebar() {
        awaitListing()
        val newShortcuts = listOf("Terminal", "Vault hub", "Recycle bin")
        openDrawer()
        newShortcuts.forEach { drawerText(it).assertDoesNotExist() }

        openSidebarSettings()
        for (label in newShortcuts) {
            shortcutToggle(label).performScrollTo().assertIsOff().performClick()
        }
        closeSettings()

        openDrawer()
        newShortcuts.forEach { drawerText(it).assertIsDisplayed() }
        drawerText("Recycle bin").performClick()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        awaitCondition("Recycle bin opened", 10_000) { viewModel.state.value.screen == Screen.RECYCLE_BIN }
    }

    @Test
    fun homeAndSidebarShortcutsCanBeEditedAndReorderedIndependently() {
        awaitListing()
        openDrawer()
        drawerText("Home").performClick()

        compose.onNodeWithContentDescription("Customize Home screen").performClick()
        changeShortcut("Applications")
        changeShortcut("Audio")
        moveUp("Storage analysis")
        moveUp("Video")
        closeSettings(1)
        compose.onNodeWithTag("home-screen").performScrollToNode(hasText("Video"))
        assertBefore(homeText("Video"), homeText("Photos"))
        homeText("Audio").assertDoesNotExist()
        compose.onNodeWithTag("home-screen").performScrollToNode(hasText("Terminal"))
        assertBefore(homeText("Storage analysis"), homeText("Terminal"))
        homeText("Applications").assertDoesNotExist()

        openDrawer()
        compose.onNodeWithContentDescription("Customize sidebar").performClick()
        shortcutToggle("Applications").performScrollTo().assertIsOn()
        shortcutToggle("Audio").performScrollTo().assertIsOn()
        moveUp("Applications")
        moveUp("Audio")
        changeShortcut("Photos")
        closeSettings(1)

        openDrawer()
        assertBefore(drawerText("Applications"), drawerText("Storage"))
        assertBefore(drawerText("Audio"), drawerText("Video"))
        drawerText("Photos").assertDoesNotExist()
        drawerText("Home").performClick()
        compose.onNodeWithTag("home-screen").performScrollToNode(hasText("Photos"))
        assertBefore(homeText("Video"), homeText("Photos"))
        homeText("Audio").assertDoesNotExist()
    }

    private fun drawerText(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(drawer))

    private fun homeText(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag("home-screen")))

    private fun assertBefore(first: SemanticsNodeInteraction, second: SemanticsNodeInteraction) {
        val a = first.assertIsDisplayed().getUnclippedBoundsInRoot()
        val b = second.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(a.top < b.top || a.top == b.top && a.left < b.left)
    }

    private fun openDrawer() {
        compose.onNodeWithContentDescription("Locations").performClick()
        compose.waitForIdle()
    }

    private fun openSidebarSettings() {
        compose.onNode(hasContentDescription("Settings") and hasAnyAncestor(drawer)).performClick()
        compose.onNode(hasText("Sidebar") and hasClickAction() and hasAnyAncestor(isDialog())).performScrollTo().performClick()
    }

    private fun changeShortcut(label: String) {
        shortcutToggle(label).performScrollTo().performClick()
    }

    private fun shortcutToggle(label: String) =
        compose.onNode(hasContentDescription(label) and isToggleable() and hasAnyAncestor(isDialog()))

    private fun moveUp(label: String) {
        compose.onNode(hasContentDescription("Move $label up") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
    }

    private fun setRecentCount(count: Float) {
        compose.onNode(hasContentDescription("Recent locations") and hasAnyAncestor(isDialog())).performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(count) }
    }

    private fun closeSettings(levels: Int = 2) {
        repeat(levels) {
            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        }
    }
}
