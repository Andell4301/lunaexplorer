package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.util.Size
import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoEditsTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `a large photo opens with an aspect-preserving preview and keeps its PNG export size`() {
        val input = Bitmap.createBitmap(6000, 3000, Bitmap.Config.ARGB_8888)
        val file = files.newFile("large.png")
        file.outputStream().use { input.compress(Bitmap.CompressFormat.PNG, 100, it) }
        input.recycle()

        val source = openPhotoSource(file, maxPixels = 2_000_000)
        assertTrue(source.preview.width * source.preview.height <= 2_000_000)
        assertEquals(source.preview.height * 2, source.preview.width)
        val edits = PhotoEdits().rotate()
        assertEquals(Size(3000, 6000), source.exportSize(edits, PhotoFormat.PNG))
        assertEquals(Size(source.preview.height, source.preview.width), source.exportSize(edits, PhotoFormat.JPEG))
    }

    @Test fun `crop follows rotation and keeps the selected source pixels`() {
        val input = photo()
        val edits = PhotoEdits(crop = PhotoCrop(0f, 0f, 0.5f, 1f)).rotate()
        val result = renderPhoto(input, edits)

        assertEquals(2, result.width)
        assertEquals(1, result.height)
        assertEquals(Color.BLUE, result.getPixel(0, 0))
        assertEquals(Color.RED, result.getPixel(1, 0))
    }

    @Test fun `flipping after rotation leaves alpha and pixel positions intact`() {
        val input = photo()
        val result = renderPhoto(input, PhotoEdits().rotate().flipHorizontal())

        assertEquals(Color.RED, result.getPixel(0, 0))
        assertEquals(Color.BLUE, result.getPixel(1, 0))
        assertEquals(Color.GREEN, result.getPixel(0, 1))
        assertEquals(Color.TRANSPARENT, result.getPixel(1, 1))
    }

    @Test fun `zero saturation removes colour without changing alpha`() {
        val input = Bitmap.createBitmap(intArrayOf(0x80ff0000.toInt()), 1, 1, Bitmap.Config.ARGB_8888)
        val pixel = renderPhoto(input, PhotoEdits(saturation = 0f)).getPixel(0, 0)

        assertEquals(128, Color.alpha(pixel))
        assertEquals(Color.red(pixel), Color.green(pixel))
        assertEquals(Color.red(pixel), Color.blue(pixel))
    }

    @Test fun `detail follows edits and cropping in output pixel coordinates`() {
        val input = Bitmap.createBitmap(intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE,
            Color.YELLOW, Color.CYAN), 2, 3, Bitmap.Config.ARGB_8888)
        val edits = PhotoEdits(crop = PhotoCrop(0f, 0f, 1f, 2f / 3f), saturation = 0.6f).rotate().flipHorizontal()
        val expected = renderPhoto(input, edits)
        val source = PhotoSource(input, Size(input.width, input.height))
        assertEquals(Size(expected.width, expected.height), source.displaySize(edits))
        val tile = source.renderRegion(edits, Rect(1, 0, 2, 2), sample = 1) {}

        assertEquals(1, tile.width)
        assertEquals(2, tile.height)
        for (y in 0 until 2) assertEquals(expected.getPixel(1, y), tile.getPixel(0, y))
    }

    @Test fun `drawing stays on the same source pixels through crop rotation and flip`() {
        val input = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val stroke = PhotoStroke(listOf(Offset(.75f, .25f)), .15f, Color.RED)
        val edits = PhotoEdits(crop = PhotoCrop(.5f, 0f, 1f, 1f), saturation = 0f, strokes = listOf(stroke))
            .rotate().flipHorizontal()
        val preview = renderPhoto(input, edits, maxSide = 40)
        assertEquals(Color.RED, preview.getPixel(10, 15))
        assertEquals(Color.BLACK, preview.getPixel(3, 3))

        val source = PhotoSource(input, Size(input.width, input.height))
        val tile = source.renderRegion(edits, Rect(12, 22, 29, 39), sample = 1) {}
        assertEquals(Color.RED, tile.getPixel(8, 8))
        assertEquals(Color.BLACK, tile.getPixel(0, 0))
    }

    @Test fun `eraser exposes the photo under part of a stroke and allows drawing again`() {
        val input = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(0x800000ff.toInt()) }
        val base = PhotoStroke(listOf(Offset(.1f, .5f), Offset(.9f, .5f)), .16f, Color.RED)
        val erase = PhotoStroke(listOf(Offset(.5f, .5f)), .28f, Color.WHITE, erase = true)
        val repaint = PhotoStroke(listOf(Offset(.5f, .5f)), .06f, Color.GREEN)
        val edits = PhotoEdits(strokes = listOf(base, erase, repaint))
        val output = renderPhoto(input, edits)
        try {
            assertEquals(Color.RED, output.getPixel(28, 40))
            assertEquals(input.getPixel(54, 40), output.getPixel(54, 40))
            assertEquals(Color.GREEN, output.getPixel(60, 40))
            assertEquals(Color.RED, output.getPixel(90, 40))
        } finally {
            input.recycle()
            output.recycle()
        }
    }

    @Test fun `text placed after rotating and flipping stays upright during cropped PNG export`() {
        val input = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val upright = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val crop = PhotoCrop(.125f, .125f, .875f, .875f)
        val style = PhotoTextStyle(Color.CYAN, .18f, PhotoTextFont.MONOSPACE, bold = true, italic = true)
        val label = PhotoText(1, "Luna\nWide", Offset(.5f, .5f), style)
        val plain = PhotoEdits(crop = crop, texts = listOf(label))
        val transformed = PhotoEdits(crop = crop, turns = 1, mirrored = true, texts = listOf(label.copy(turns = 1, mirrored = true)),
            strokes = listOf(
                PhotoStroke(listOf(Offset(.5f, .5f)), .6f, Color.RED),
                PhotoStroke(listOf(Offset(.5f, .5f)), .8f, Color.WHITE, erase = true),
            ))
        val expected = renderPhoto(upright, plain)
        try {
            PhotoSource(input, Size(input.width, input.height)).use { source ->
                val png = ByteArrayOutputStream().apply { source.encode(transformed, PhotoFormat.PNG, this) {} }.toByteArray()
                val saved = BitmapFactory.decodeByteArray(png, 0, png.size)
                val region = Rect(20, 40, 103, 128)
                val tile = source.renderRegion(transformed, region, sample = 1) {}
                try {
                    assertEquals(expected.width, saved.width)
                    assertEquals(expected.height, saved.height)
                    var textPixels = 0
                    for (y in 0 until saved.height) for (x in 0 until saved.width) {
                        val pixel = expected.getPixel(x, y)
                        assertEquals(pixel, saved.getPixel(x, y))
                        if (region.contains(x, y)) assertEquals(pixel, tile.getPixel(x - region.left, y - region.top))
                        if (pixel == Color.CYAN) textPixels++
                    }
                    assertTrue(textPixels > 100)
                } finally {
                    tile.recycle()
                    saved.recycle()
                }
            }
        } finally {
            expected.recycle()
            input.recycle()
            upright.recycle()
        }
    }

    private fun photo() = Bitmap.createBitmap(
        intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.TRANSPARENT), 2, 2, Bitmap.Config.ARGB_8888,
    )
}
