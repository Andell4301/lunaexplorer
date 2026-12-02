package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoEditorUiTest : RobolectricBrowserUiTest() {
    @Test fun opensThePhotoEditorAndGuardsUnsavedEdits() {
        val dialog = hasAnyAncestor(isDialog())
        openPhoto(Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888))
        val rotate = hasContentDescription("Rotate right")
        awaitCondition("Photo transforms are available", 15_000) { compose.onAllNodes(rotate).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(rotate).performClick()
        compose.onNodeWithContentDescription("Save a copy").assertIsEnabled()
        compose.onNode(hasContentDescription("Close") and dialog).performClick()
        compose.onNodeWithText("Discard edits?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
    }

    @Test fun doubleTapZoomsAndCropHandlesStillDrag() {
        val width = 90
        val height = 45
        val pixels = IntArray(width * height) { index ->
            when (index % width / 30) {
                0 -> Color.RED
                1 -> Color.GREEN
                else -> Color.BLUE
            }
        }
        openPhoto(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888))
        val image = compose.onNodeWithContentDescription("Photo preview")
        awaitCondition("Photo preview is visible", 15_000) {
            compose.onAllNodesWithContentDescription("Photo preview").fetchSemanticsNodes().isNotEmpty()
        }
        fun sample(): Int = image.captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 4, it.height / 2) }
        assertEquals(Color.RED, sample())
        image.performTouchInput { doubleClick() }
        assertEquals(Color.GREEN, sample())
        image.performTouchInput { doubleClick() }
        assertEquals(Color.RED, sample())

        compose.onNodeWithContentDescription("Crop").performClick()
        image.performTouchInput { swipe(centerLeft + Offset(2f, 0f), centerLeft + Offset(this.width * 0.3f, 0f)) }
        compose.onNodeWithText("Apply").performClick()
        awaitCondition("Cropped photo is visible", 15_000) { sample() == Color.GREEN }
    }

    @Test fun drawsWithTheSelectedColorAndUndoesTheStroke() {
        openPhoto(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) })
        awaitText("Draw")
        compose.onNodeWithText("Draw").performClick()
        compose.onNodeWithContentDescription("Red").performClick()
        val image = compose.onNodeWithContentDescription("Photo preview")
        awaitCondition("Photo preview is visible", 15_000) {
            compose.onAllNodesWithContentDescription("Photo preview").fetchSemanticsNodes().isNotEmpty()
        }
        fun sample(): Int = image.captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 2, it.height / 2) }
        image.performTouchInput {
            val start = Offset(width * .1f, 0f)
            val end = start * 2f
            pinch(center - start, center - end, center + start, center + end)
        }
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        compose.onNodeWithText("Fit").assertIsEnabled().performClick()
        image.performTouchInput {
            swipe(center - Offset(width * .2f, 0f), center + Offset(width * .2f, 0f))
        }
        assertEquals(Color.RED, sample())
        compose.onNodeWithContentDescription("Save a copy").assertIsEnabled()
        compose.onNodeWithContentDescription("Undo").performClick()
        assertEquals(Color.BLACK, sample())
        compose.onNodeWithContentDescription("Redo").performClick()
        assertEquals(Color.RED, sample())
        compose.onNodeWithText("Clear drawing").performClick()
        compose.onNodeWithContentDescription("Save a copy").assertIsNotEnabled()
        assertEquals(Color.BLACK, sample())
    }

    private fun openPhoto(bitmap: Bitmap) {
        val file = fixture.directory.resolve("picture.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(file.name)
        compose.onNode(hasText(file.name) and hasClickAction()).performClick()

        val dialog = hasAnyAncestor(isDialog())
        awaitText("Image viewer")
        compose.onNode(hasText("Image viewer") and hasClickAction() and dialog).performScrollTo().performClick()
        val edit = hasContentDescription("Edit photo") and dialog
        awaitCondition("Photo editing is available", 15_000) { compose.onAllNodes(edit).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(edit).performClick()
    }
}
