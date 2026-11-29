package com.lunaexplorer.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Size
import androidx.media3.datasource.DefaultDataSource
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunaexplorer.app.model.SubtitleAppearance
import com.lunaexplorer.app.model.SubtitlePosition
import com.lunaexplorer.app.playback.PlaybackSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AssClipSubtitleInstrumentedTest {
    @Test fun clipBurnInRendersDialogueAndMovingAssAtSourceTimeWithDelay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("clip-subtitle-", ".ass", context.cacheDir)
        try {
            file.writeText("""
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 320
                PlayResY: 180

                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,sans-serif,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,2,5,5,5,1

                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:02.00,0:00:04.00,Default,,0,0,0,[linked],Plain caption
                Dialogue: 0,0:00:02.00,0:00:04.00,Default,,0,0,0,,{\an7\move(20,100,280,100)\1c&H0000FF&\p1}m 0 0 l 24 0 24 24 0 24
            """.trimIndent())
            val source = PlaybackSource(Uri.parse("luna-media://playback/unused"), DefaultDataSource.Factory(context))
            val subtitle = VideoClipSubtitle(MediaTrackIdentity(null, null, null, MimeTypes.TEXT_SSA, 0), file)
            val appearance = SubtitleAppearance(enabled = true, position = SubtitlePosition.TOP, textColor = Color.YELLOW,
                backgroundOpacityPercent = 0, preserveColors = false)
            val request = VideoClipRequest(2300, 5000, true, VideoClipSelection(null, true, subtitle, 500, appearance))
            val overlays = prepareVideoClipSubtitleOverlays(context, source, request) {}
            try {
                assertEquals(2, overlays.size)
                val (dialogue, effects) = overlays
                overlays.forEach { it.configure(Size(320, 180)) }
                assertEquals(-1, firstVisibleX(dialogue.getBitmap(0)))
                assertEquals(-1, firstVisibleX(effects.getBitmap(0)))
                assertCustomizedDialogue(dialogue.getBitmap(500_000))
                val first = effects.getBitmap(500_000)
                val firstX = firstVisibleX(first)
                assertTrue(firstX in 55..65)
                assertAuthoredRed(first.getPixel(firstX + 10, 112))
                val generation = first.generationId
                val later = effects.getBitmap(1_500_000)
                val laterX = firstVisibleX(later)
                assertTrue(laterX in 185..195)
                assertAuthoredRed(later.getPixel(laterX + 10, 112))
                assertNotEquals(generation, later.generationId)
                assertEquals(-1, firstVisibleX(dialogue.getBitmap(2_200_000)))
                assertEquals(-1, firstVisibleX(effects.getBitmap(2_200_000)))
            } finally {
                releaseVideoClipSubtitleOverlays(overlays)
            }
        } finally {
            file.delete()
        }
    }

    private fun firstVisibleX(bitmap: Bitmap): Int =
        (0 until bitmap.width).firstOrNull { x ->
            (0 until bitmap.height).any { y -> Color.alpha(bitmap.getPixel(x, y)) != 0 }
        } ?: -1

    private fun assertAuthoredRed(pixel: Int) {
        assertTrue(Color.alpha(pixel) > 200 && Color.red(pixel) > 200 && Color.green(pixel) < 30 && Color.blue(pixel) < 30)
    }

    private fun assertCustomizedDialogue(bitmap: Bitmap) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val visible = pixels.withIndex().filter { Color.alpha(it.value) > 0 }
        assertTrue(visible.any { Color.red(it.value) > 200 && Color.green(it.value) > 200 && Color.blue(it.value) < 50 })
        assertTrue(visible.all { it.index / bitmap.width < bitmap.height / 2 })
    }
}
