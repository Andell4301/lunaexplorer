package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageConversionUiTest : RobolectricBrowserUiTest() {
    @Test fun convertsJpegToPngAtOriginalDimensions() {
        val source = image("sample.jpg", Bitmap.CompressFormat.JPEG)
        val original = source.readBytes()
        openTool(source.name, "Convert file")
        awaitText("PNG")
        saveInSourceFolder()

        val old = BitmapFactory.decodeFile(source.absolutePath)
        val new = BitmapFactory.decodeFile(fixture.directory.resolve("sample.png").absolutePath)
        try {
            assertEquals(old.width, new.width)
            assertEquals(old.height, new.height)
            assertEquals(old.getPixel(0, 0), new.getPixel(0, 0))
            assertArrayEquals(original, source.readBytes())
        } finally {
            old.recycle()
            new.recycle()
        }
    }

    @Test fun reductionRecalculatesEitherDimensionAndSavesTheNewSize() {
        val originalColor = Color.rgb(64, 128, 192)
        val source = image("sample.png", Bitmap.CompressFormat.PNG, originalColor)
        val original = source.readBytes()
        openTool(source.name, "Reduce file size")
        awaitText("Resize image")
        compose.onNodeWithText("Resize image").performScrollTo().performClick()
        val width = compose.onNode(hasText("Width") and hasSetTextAction())
        val height = compose.onNode(hasText("Height") and hasSetTextAction())
        width.performTextReplacement("6")
        height.assertTextContains("4")
        val image = hasContentDescription("Resulting image") and hasAnyAncestor(isDialog())
        val result = hasText("Output  ", substring = true) and hasAnyAncestor(isDialog())
        assertEquals(originalColor, preview(image, result))

        height.performScrollTo().performTextReplacement("2")
        width.assertTextContains("3")
        compose.onNode(result).assertDoesNotExist()
        compose.onNode(image).assertDoesNotExist()
        compose.onNodeWithText("Reduce colors").performScrollTo().performClick()
        preview(image, result)
        compose.onNodeWithContentDescription("Quality").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.onNode(image).assertDoesNotExist()
        assertEquals(Color.CYAN, preview(image, result))
        val scroller = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(isDialog())
        val viewport = compose.onNode(scroller, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val field = height.performScrollTo().getUnclippedBoundsInRoot()
        assertTrue("The height field overlaps the scrollbar hit area", viewport.right - field.right >= 23.dp)
        compose.onNode(image).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Full-size result").assertIsDisplayed()
        compose.onNodeWithText("1:1").performClick()
        compose.onNode(hasContentDescription("Close") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithContentDescription("Full-size result").assertDoesNotExist()

        saveInSourceFolder()

        val new = BitmapFactory.decodeFile(fixture.directory.resolve("sample-reduced.png").absolutePath)
        try {
            assertEquals(3, new.width)
            assertEquals(2, new.height)
            assertEquals(Color.CYAN, new.getPixel(0, 0))
            assertArrayEquals(original, source.readBytes())
        } finally { new.recycle() }
    }

    private fun preview(image: SemanticsMatcher, result: SemanticsMatcher): Int {
        compose.onNodeWithText("Preview").performScrollTo().performClick()
        awaitCondition("Resulting image and encoded size are shown", 15_000) {
            compose.onAllNodes(image).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(result).fetchSemanticsNodes().isNotEmpty()
        }
        val rendered = compose.onNode(image).performScrollTo().captureToImage().asAndroidBitmap()
        return rendered.getPixel(rendered.width / 2, rendered.height / 2)
    }

    private fun image(name: String, format: Bitmap.CompressFormat, color: Int = Color.GREEN): File {
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val result = fixture.directory.resolve(name)
        try { result.outputStream().use { bitmap.compress(format, 95, it) } } finally { bitmap.recycle() }
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(name)
        return result
    }

    private fun openTool(name: String, title: String) {
        compose.onNodeWithContentDescription("Select $name").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText(title)
        compose.onNodeWithText(title).performScrollTo().performClick()
    }

    private fun saveInSourceFolder() {
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("Save a copy") and dialog).performClick()
        awaitText("Go to same folder")
        compose.onNodeWithText("Go to same folder").performClick()
        awaitText(fixture.directory.absolutePath)
        val choose = hasText("Choose this folder") and dialog and isEnabled()
        awaitCondition("Destination folder is writable", 15_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(choose).performClick()
        compose.onNode(hasText("Save") and dialog).performClick()
        awaitText("Saved")
    }
}
