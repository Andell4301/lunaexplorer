package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.ui.graphics.Color as ComposeColor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ZoomImageTilesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun zoomReplacesOverviewPixelsEvenWhereTheDetailIsTransparent() {
        compose.setContent {
            val preview = remember {
                BitmapPainter(Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.RED) }.asImageBitmap())
            }
            val detail = remember {
                ZoomImageDetail(IntSize(1024, 1024)) { area, sample ->
                    assertEquals(1, sample)
                    Bitmap.createBitmap(area.width, area.height, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(if (area.left == 0) Color.GREEN else Color.TRANSPARENT) }.asImageBitmap()
                }
            }
            Box(Modifier.size(128.dp).background(ComposeColor.Blue)) {
                ZoomableImage(preview, "Document", "document", detail = detail)
            }
        }
        val node = compose.onNodeWithContentDescription("Document")
        fun colors(): Pair<Int, Int> = node.captureToImage().asAndroidBitmap().let {
            it.getPixel(it.width / 4, it.height / 2) to it.getPixel(it.width * 3 / 4, it.height / 2)
        }
        assertEquals(Color.RED to Color.RED, colors())
        node.performTouchInput { doubleClick() }
        compose.waitUntil(5_000) { colors() == (Color.GREEN to Color.BLUE) }
    }

    @Test fun fitsAndShowsActualPixelsFromTheZoomControls() {
        compose.setContent {
            val overview = remember {
                BitmapPainter(Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.RED) }.asImageBitmap())
            }
            val detail = remember {
                ZoomImageDetail(IntSize(1024, 1024)) { area, sample ->
                    assertEquals(1, sample)
                    Bitmap.createBitmap(area.width, area.height, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(Color.GREEN) }.asImageBitmap()
                }
            }
            Box(Modifier.size(128.dp)) {
                ZoomableImage(overview, "Document", "document", detail = detail, showZoomControls = true)
            }
        }
        val node = compose.onNodeWithContentDescription("Document")
        fun canvasColor(): Int = node.captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 2, it.height / 4) }
        assertEquals(Color.RED, canvasColor())
        compose.onNodeWithText("1:1").performClick()
        compose.waitUntil(5_000) { canvasColor() == Color.GREEN }
        compose.onNodeWithText("Fit").performClick()
        assertEquals(Color.RED, canvasColor())
    }

    @Test fun fractionalDetailZoomFiltersAcrossTileBoundaries() {
        val source = IntSize(1024, 32)
        val viewport = ZoomImageViewport(Rect(-320.75f, 0f, 447.25f, 24f), IntSize(128, 24))
        compose.setContent {
            val overview = remember {
                BitmapPainter(Bitmap.createBitmap(32, 1, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.BLUE) }.asImageBitmap())
            }
            val original = remember { BitmapPainter(edgeBitmap(0, source.width, source.height).asImageBitmap()) }
            val detail = remember {
                ZoomImageDetail(source) { area, sample ->
                    assertEquals(1, sample)
                    edgeBitmap(area.left, area.width, area.height).asImageBitmap()
                }
            }
            Column {
                Box(Modifier.size(128.dp, 24.dp)) { ZoomImageSurface(original, "Original", null, viewport) }
                Box(Modifier.size(128.dp, 24.dp)) { ZoomImageSurface(overview, "Tiled", detail, viewport) }
            }
        }
        val tiled = compose.onNodeWithContentDescription("Tiled")
        compose.waitUntil(5_000) {
            val image = tiled.captureToImage().asAndroidBitmap()
            image.getPixel(62, 10) == Color.BLACK && image.getPixel(64, 10) == Color.WHITE
        }
        val expected = compose.onNodeWithContentDescription("Original").captureToImage().asAndroidBitmap().getPixel(63, 10)
        assertTrue(Color.red(expected) in 1..254)
        assertEquals(expected, tiled.captureToImage().asAndroidBitmap().getPixel(63, 10))
    }

    private fun edgeBitmap(left: Int, width: Int, height: Int): Bitmap = Bitmap.createBitmap(
        IntArray(width * height) { index -> if (left + index % width < 512) Color.BLACK else Color.WHITE },
        width, height, Bitmap.Config.ARGB_8888,
    )
}
