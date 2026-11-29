package com.lunaexplorer.app.ui

import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import com.lunaexplorer.app.playback.PlaybackSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.DeflaterOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AssSubtitleExtractionTest {
    @Test fun `Matroska ASS preserves compressed events with overlapping layers and attached fonts`() = runBlocking {
        val style = "[Script Info]\nScriptType: v4.00+\nPlayResX: 1920\nPlayResY: 1080\n".encodeToByteArray()
        val event = "41,2,Default,,0,0,0,,{\\move(0,0,100,80)}Original shape".encodeToByteArray()
        val drawing = "42,7,Default,,0,0,0,,{\\p1}m 0 0 l 10 10".encodeToByteArray()
        val font = byteArrayOf(0, 1, 0, 0, 3, 4, 5, 6)
        val scale = ByteBuffer.allocate(8).putDouble(1.5).array()
        val compression = element(0x6D80, element(0x6240, element(0x5034, element(0x4254, integer(0)))))
        val tracks = element(0x1654AE6B,
            track(2, style, element(0x23314F, scale) + element(0x56AA, integer(5_000_000)) + compression) +
                track(3, style, byteArrayOf()))
        val cluster = element(0x1F43B675, element(0xE7, integer(600_020)) +
            block(2, -20, 1507, compressed(event), durationFirst = true) +
            block(3, -21, 900, "43,6,Default,,0,0,0,,Other track".encodeToByteArray()) +
            block(2, 12, 983, compressed(drawing)))
        val attachments = element(0x1941A469, element(0x61A7,
            element(0x465C, font) + element(0x466E, "Attached.ttf".encodeToByteArray())) +
            element(0x61A7, element(0x466E, "Unrelated.txt".encodeToByteArray()) +
                element(0x465C, "test text".encodeToByteArray())))
        val movie = element(0x1A45DFA3, element(0x4282, "matroska".encodeToByteArray()) + element(0x4285, integer(2))) +
            element(0x18538067, element(0x1549A966, element(0x2AD7B1, integer(500_000))) + tracks + cluster + attachments)
        val source = source(movie)
        val track = MediaTrackIdentity("2", null, "eng", MimeTypes.APPLICATION_MEDIA3_CUES, 0)
        val result = readAssSubtitles(source, track)

        assertArrayEquals(style, result.codecPrivate)
        assertEquals(listOf(299_990L to 1131L, 300_014L to 738L), result.events.map { it.startMs to it.durationMs })
        assertArrayEquals(event, result.events[0].bytes)
        assertArrayEquals(drawing, result.events[1].bytes)
        assertEquals("Attached.ttf", result.fonts.single().name)
        assertArrayEquals(font, result.fonts.single().bytes)

        val clip = readAssSubtitles(source, track, endTimeUs = 300_000_000)
        assertArrayEquals(event, clip.events.single().bytes)
        assertArrayEquals(font, clip.fonts.single().bytes)
    }

    @Test fun `external UTF16 ASS decodes to UTF8 without losing formatting tags`() = runBlocking {
        val text = "[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\an8}日本語"
        val bytes = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val data = readAssSidecar(source(bytes), Uri.parse("luna-subtitle://playback/sidecar"))
        assertArrayEquals(text.encodeToByteArray(), data.script)
    }

    private fun source(bytes: ByteArray) = PlaybackSource(Uri.parse("luna-media://playback/advanced.mkv"),
        DataSource.Factory { ByteArrayDataSource(bytes) })

    private fun track(number: Long, header: ByteArray, extras: ByteArray) = element(0xAE,
        element(0xD7, integer(number)) + element(0x83, integer(17)) +
            element(0x86, "S_TEXT/ASS".encodeToByteArray()) + element(0x63A2, header) + extras)

    private fun block(track: Int, relative: Int, duration: Long, bytes: ByteArray, durationFirst: Boolean = false): ByteArray {
        val payload = element(0xA1, byteArrayOf((0x80 + track).toByte(), (relative shr 8).toByte(), relative.toByte(), 0) + bytes)
        val timing = element(0x9B, integer(duration))
        return element(0xA0, if (durationFirst) timing + payload else payload + timing)
    }

    private fun compressed(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        DeflaterOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    private fun integer(value: Long) = ByteBuffer.allocate(8).putLong(value).array()
        .dropWhile { it == 0.toByte() }.toByteArray().let { if (it.isEmpty()) byteArrayOf(0) else it }

    private fun element(id: Int, bytes: ByteArray): ByteArray {
        val tag = ByteBuffer.allocate(4).putInt(id).array().dropWhile { it == 0.toByte() }.toByteArray()
        return tag + ByteBuffer.allocate(4).putInt(bytes.size or 0x10000000).array() + bytes
    }
}
