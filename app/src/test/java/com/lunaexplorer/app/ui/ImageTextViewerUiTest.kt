package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class, qualifiers = "w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageTextViewerUiTest : RobolectricBrowserUiTest() {
    @Test fun copyTextSelectsAnAreaAndReturnsToTheImage() {
        val file = fixture.directory.resolve("scan.png")
        val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        try { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { model.refresh() }
        awaitText(file.name)
        val entry = model.state.value.entries.first { it.name == file.name }
        compose.runOnUiThread { model.showOverlay(Overlay.Viewer(entry, ViewerKind.IMAGE)) }

        val picture = hasContentDescription(file.name)
        awaitCondition("Image preview loaded", 15_000) { compose.onAllNodes(picture).fetchSemanticsNodes().isNotEmpty() }
        val viewer = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
        compose.onNode(hasContentDescription("More") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Copy text") and hasClickAction()).performClick()
        compose.onNodeWithText("Recognize image").assertIsDisplayed()

        compose.onNodeWithTag("image-text-region").performTouchInput {
            val edge = Offset(width * .15f, width * .15f)
            swipe(center - edge, center + edge)
        }
        compose.onNodeWithText("Recognize selection").assertIsDisplayed()
        compose.onNodeWithText("Reset").performClick()
        compose.onNodeWithText("Recognize image").assertIsDisplayed()

        compose.runOnUiThread { viewer.onBackPressedDispatcher.onBackPressed() }
        compose.onNode(picture).assertIsDisplayed()
        assertTrue(model.state.value.overlay is Overlay.Viewer)
    }
}
