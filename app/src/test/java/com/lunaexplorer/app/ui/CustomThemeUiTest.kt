package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Accent
import com.lunaexplorer.app.model.CustomTheme
import com.lunaexplorer.app.model.ThemeMode
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CustomThemeUiTest : RobolectricBrowserUiTest() {
    private fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).performScrollTo().performClick()

    private fun capture(name: String) {
        val image = compose.onNode(isDialog()).captureToImage().asAndroidBitmap()
        val output = File("build/reports/screenshots", name)
        output.parentFile?.mkdirs()
        output.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun theFourThemeColorsAreIndependentOfTheRegularAccentAndCanBeReset() {
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        fun prefs() = model.state.value.preferences
        openSettingsPage("Appearance")
        compose.onNodeWithContentDescription("Custom accent").performScrollTo().performClick()
        compose.onNodeWithText("Hex").performTextReplacement("#D670A0")
        click("Custom").assertIsSelected()
        compose.onNodeWithContentDescription("Custom accent").assertDoesNotExist()

        fun choose(field: String, input: String) {
            click(field)
            compose.onNodeWithText("Hex").performScrollTo().performTextReplacement(input)
            click("Apply")
            compose.waitForIdle()
        }
        choose("Background", "#1B2731")
        choose("Cards", "#293943")
        choose("Accent", "#A3DAD3")
        choose("Text", "#F3F7F9")
        val custom = CustomTheme(0xff1b2731.toInt(), 0xff293943.toInt(), 0xffa3dad3.toInt(), 0xfff3f7f9.toInt())
        assertEquals(custom, prefs().customTheme)
        capture("custom-theme.png")
        click("Light")
        compose.onNodeWithContentDescription("Custom accent").assertIsSelected()
        compose.onNodeWithText("Hex").assertTextContains("#D670A0")
        click("Dark")
        click("Custom")
        compose.waitForIdle()
        assertEquals(custom, prefs().customTheme)
        click("Cards")
        click("Default")
        compose.waitForIdle()
        assertEquals(custom.copy(cards = null), prefs().customTheme)
        click("Reset")
        compose.waitForIdle()
        assertEquals(CustomTheme(), prefs().customTheme)
        assertEquals(ThemeMode.CUSTOM, prefs().theme)
        assertEquals(Accent.CUSTOM, prefs().accent)
        assertEquals(0xffd670a0.toInt(), prefs().accentSeed)
    }

    @Test fun presetsAndSlidersPreviewWithoutSavingAndInvalidHexCannotBeApplied() {
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        fun palette() = model.state.value.preferences.customTheme
        openSettingsPage("Appearance")
        click("Custom")
        click("Text")
        compose.onNodeWithContentDescription("Black").performScrollTo().performClick()
        compose.onNodeWithText("Adjusted for contrast").assertIsDisplayed()
        assertEquals(CustomTheme(), palette())
        click("Cancel")
        click("Background")
        compose.onNodeWithContentDescription("Paper").performScrollTo().performClick()
        compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        click("Accent")
        val hex = compose.onNodeWithText("Hex")
        hex.performScrollTo().performTextReplacement("#zxy")
        compose.onNodeWithText("Apply").assertIsNotEnabled()
        hex.performTextReplacement("#f00")
        fun adjust(label: String, value: Float) {
            compose.onNodeWithContentDescription(label).performScrollTo()
                .performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
        }
        adjust("Hue", 180f)
        adjust("Saturation", 0.5f)
        adjust("Lightness", 0.6f)
        hex.assertTextContains("#66CCCC")
        assertEquals(CustomTheme(), palette())
        capture("custom-theme-picker.png")
        click("Apply")
        compose.waitForIdle()
        assertEquals(CustomTheme(accent = 0xff66cccc.toInt()), palette())
    }
}
