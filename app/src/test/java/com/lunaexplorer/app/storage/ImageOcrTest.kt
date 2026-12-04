package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageOcrTest {
    @Test
    fun `recognition takes the selected pixels and composites transparent pixels onto white`() {
        val preview = Bitmap.createBitmap(intArrayOf(Color.BLUE, Color.RED, Color.TRANSPARENT, Color.GREEN),
            4, 1, Bitmap.Config.ARGB_8888)
        try {
            val selected = prepareImageOcrBitmap(preview, ImageOcrRegion(.25f, 0f, .75f, 1f))
            try {
                assertEquals(2, selected.width)
                assertEquals(1, selected.height)
                assertEquals(Color.RED, selected.getPixel(0, 0))
                assertEquals(Color.WHITE, selected.getPixel(1, 0))
                assertFalse(preview.isRecycled)
                assertEquals(Color.TRANSPARENT, preview.getPixel(2, 0))
            } finally { selected.recycle() }
        } finally { preview.recycle() }
    }
}
