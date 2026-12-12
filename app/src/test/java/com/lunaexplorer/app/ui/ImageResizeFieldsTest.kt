package com.lunaexplorer.app.ui

import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ImageResizeFieldsTest {
    @Test fun `either dimension drives a locked aspect ratio`() {
        val fields = ImageResizeFields(Size(4032, 3024))
        val narrower = fields.edit(ImageDimension.WIDTH, "2001")
        assertEquals(Size(2001, 1501), narrower.sizeFor(ImageConversionFormat.PNG))
        val shorter = narrower.edit(ImageDimension.HEIGHT, "1001")
        assertEquals(Size(1335, 1001), shorter.sizeFor(ImageConversionFormat.PNG))
    }

    @Test fun `unlocking allows independent dimensions and relocking uses the last edit`() {
        val fields = ImageResizeFields(Size(120, 80)).lock(false)
            .edit(ImageDimension.WIDTH, "90").edit(ImageDimension.HEIGHT, "20")
        assertEquals(Size(90, 20), fields.sizeFor(ImageConversionFormat.PNG))
        assertEquals(Size(30, 20), fields.lock(true).sizeFor(ImageConversionFormat.PNG))
    }

    @Test fun `invalid dimensions cannot be submitted and extreme ratios keep positive dimensions`() {
        val fields = ImageResizeFields(Size(120, 1))
        assertNull(fields.edit(ImageDimension.HEIGHT, "0").sizeFor(ImageConversionFormat.PNG))
        assertNull(fields.edit(ImageDimension.WIDTH, "2147483647").sizeFor(ImageConversionFormat.PNG))
        assertEquals(Size(1, 1), fields.edit(ImageDimension.WIDTH, "1").sizeFor(ImageConversionFormat.PNG))
    }
}
