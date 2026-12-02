package com.lunaexplorer.app.storage

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SvgPreviewInstrumentedTest {
    @Test fun rendersSvgAtRequestedSizeWithTransparency() {
        val bytes = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 80 40">
            <rect width="40" height="40" fill="#de2530"/>
            <image href="https://example.invalid/marker.png" x="40" width="40" height="40"/>
            </svg>""".encodeToByteArray()

        val rendered = SvgPreview.decode(bytes, maxEdge = 64)
        try {
            assertEquals(64, rendered.width)
            assertEquals(32, rendered.height)
            assertEquals(0xffde2530.toInt(), rendered.getPixel(16, 16))
            assertEquals(Color.TRANSPARENT, rendered.getPixel(48, 16))
        } finally {
            rendered.recycle()
        }
    }
}
