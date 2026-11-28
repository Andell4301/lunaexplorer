package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AnimatedImageTest {
    @Test fun `an animated gif decodes to something that can be played`() {
        val moving = decodeAnimated(GifFramesFixture.twoFrames)

        assertNotNull("A GIF with more than one frame is an animation, not a picture", moving)
        assertTrue("And it knows how big it is", moving!!.intrinsicWidth > 0)
    }

    @Test fun `a still picture is not mistaken for an animation`() {
        val png = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also {
            png.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()

        assertNull(decodeAnimated(bytes))
    }

    @Test fun `rubbish is refused rather than thrown`() {
        assertNull(decodeAnimated(byteArrayOf(1, 2, 3, 4)))
    }
}
