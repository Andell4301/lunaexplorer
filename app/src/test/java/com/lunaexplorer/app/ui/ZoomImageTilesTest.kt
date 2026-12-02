package com.lunaexplorer.app.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomImageTilesTest {
    @Test fun `fitting a large photo can use the overview until native samples are visible`() {
        val source = IntSize(20_000, 15_000)
        val overview = IntSize(1600, 1200)
        val bounds = IntSize(1000, 1000)
        val fitted = ZoomImageViewport(Rect(0f, 125f, 1000f, 875f), bounds)
        assertTrue(zoomImageTiles(fitted, source, overview).isEmpty())

        val zoomed = ZoomImageViewport(Rect(-9500f, -7000f, 10_500f, 8000f), bounds)
        val tiles = zoomImageTiles(zoomed, source, overview)
        assertFalse(tiles.isEmpty())
        assertTrue(tiles.all { it.sample == 1 && it.area.width <= 512 && it.area.height <= 512 })
        assertTrue(tiles.any { it.area.left <= 9500 && it.area.right > 9500 &&
            it.area.top <= 7000 && it.area.bottom > 7000 })
        assertTrue(tiles.any { it.area.left <= 10499 && it.area.right > 10499 &&
            it.area.top <= 7999 && it.area.bottom > 7999 })
    }

    @Test fun `slow panning reuses detail tiles from the same sampling grid`() {
        val source = IntSize(8000, 6000)
        val overview = IntSize(1600, 1200)
        val bounds = IntSize(640, 480)
        val first = ZoomImageViewport(Rect(-720f, -420f, 1280f, 1080f), bounds)
        val second = ZoomImageViewport(Rect(-710f, -417f, 1290f, 1083f), bounds)
        val tiles = zoomImageTiles(first, source, overview)
        assertTrue(tiles.isNotEmpty())
        assertTrue(tiles.all { it.sample == 4 })
        assertEquals(tiles, zoomImageTiles(second, source, overview))
    }

    @Test fun `the last tile stops at the source edge`() {
        val source = IntSize(1001, 513)
        val view = ZoomImageViewport(Rect(-800f, -350f, 201f, 163f), IntSize(240, 240))
        val tiles = zoomImageTiles(view, source, IntSize(125, 64))
        assertTrue(ZoomImageTile(IntRect(512, 512, 1001, 513), 1) in tiles)
        assertTrue(tiles.all { it.area.right <= source.width && it.area.bottom <= source.height })
    }
}
