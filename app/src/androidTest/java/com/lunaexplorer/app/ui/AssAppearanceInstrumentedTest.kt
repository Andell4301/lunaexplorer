package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssAppearanceInstrumentedTest {
    @Test fun authoredOverlayPreservesDrawingWithoutDuplicatingDialogue() {
        val script = """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 320
            PlayResY: 180
            ScaledBorderAndShadow: yes

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,sans-serif,20,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,2,10,10,12,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.00,0:00:04.00,Default,,0,0,0,[linked],Test dialogue
            Dialogue: 1,0:00:00.00,0:00:04.00,Default,,0,0,0,,{\an7\move(20,72,280,72)\1c&H0000FF&\p1}m 0 0 l 20 0 20 20 0 20
        """.trimIndent()
        val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        try {
            val mixedTrack = AssSubtitleData(script = script.encodeToByteArray())
            LibassRenderer(mixedTrack).use { renderer ->
                assertTrue(renderer.render(bitmap, 1500, 320, 180))
                assertTrue(slice(bitmap, 65, 40).any { Color.alpha(it) == 255 && Color.red(it) == 255 && Color.green(it) == 0 })
                assertTrue(slice(bitmap, 120, 60).any { Color.alpha(it) != 0 })
            }
            val originalDrawing = slice(bitmap, 65, 40)
            LibassRenderer(requireNotNull(mixedTrack.authoredOnly())).use { renderer ->
                assertTrue(renderer.render(bitmap, 1500, 320, 180))
                assertArrayEquals(originalDrawing, slice(bitmap, 65, 40))
                assertTrue(slice(bitmap, 120, 60).all { Color.alpha(it) == 0 })
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun slice(bitmap: Bitmap, y: Int, height: Int): IntArray =
        IntArray(bitmap.width * height).also { bitmap.getPixels(it, 0, bitmap.width, 0, y, bitmap.width, height) }
}
