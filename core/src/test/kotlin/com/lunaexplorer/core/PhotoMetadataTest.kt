package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class PhotoMetadataTest {
    @Test fun `JPEG erase removes private application data after a scan and trims trailing bytes`() {
        val orientation = byteArrayOf(73, 73, 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0)
        val exif = JPEG_EXIF_TEST + orientation
        val original = SOI + marker(0xe1, exif) + marker(0xe3, "private camera tags".encodeToByteArray()) +
            SCAN + marker(0xfe, "private between scans".encodeToByteArray()) + SCAN + EOI + "trailing photo".encodeToByteArray()
        val clean = edit(PhotoMetadataFormat.JPEG, original, PhotoMetadataChanges(clearAll = true))
        assertArrayEquals(SOI + marker(0xe1, exif) + SCAN + SCAN + EOI, clean)
    }

    @Test fun `WebP erase repairs the extended metadata flags and RIFF length`() {
        val private = "private caption".encodeToByteArray()
        val vp8x = byteArrayOf(4, 0, 0, 0, 3, 0, 0, 3, 0, 0)
        val pixels = byteArrayOf(0x2f, 3, 0xc0.toByte(), 0, 0, 0)
        val original = webp(chunk("VP8X", vp8x), chunk("VP8L", pixels), chunk("XMP ", private), chunk("data", private))
        val clean = edit(PhotoMetadataFormat.WEBP, original, PhotoMetadataChanges(clearAll = true))
        assertArrayEquals(webp(chunk("VP8X", vp8x.copyOf().also { it[0] = 0 }), chunk("VP8L", pixels)), clean)
    }

    @Test fun `Unicode annotation edits merge the XMP packet and can be cleared again`() {
        val original = SOI + SCAN + EOI
        val changes = PhotoMetadataChanges(fields = mapOf(PhotoMetadataField.TITLE to "雪 🌙", PhotoMetadataField.CREATOR to "Luna"))
        val first = edit(PhotoMetadataFormat.JPEG, original, changes)
        val next = edit(PhotoMetadataFormat.JPEG, first, PhotoMetadataChanges(fields = mapOf(PhotoMetadataField.TITLE to "")))
        val values = PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, next).values
        assertFalse(PhotoMetadataField.TITLE in values)
        assertEquals("Luna", values[PhotoMetadataField.CREATOR])
        assertArrayEquals(original, edit(PhotoMetadataFormat.JPEG, next, PhotoMetadataChanges(clearAll = true)))
    }

    @Test fun `cleaning rejects JPEGs whose auxiliary image would be dropped`() {
        val original = SOI + marker(0xe2, "MPF\u0000".encodeToByteArray()) + SCAN + EOI
        assertThrows(IOException::class.java) { PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, original) }
    }

    @Test fun `PNG text fields are editable and clear removes private chunks without changing image data`() {
        val base = PNG + pngChunk("IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0))
        val pixels = pngChunk("IDAT", byteArrayOf(1, 2, 3)) + pngChunk("IEND", byteArrayOf())
        val original = base + pngChunk("tEXt", "Author\u0000Existing name".encodeToByteArray()) +
            pngChunk("prIv", "private chunk".encodeToByteArray()) + pixels
        assertEquals("Existing name", PhotoMetadataDocument.read(PhotoMetadataFormat.PNG, original).values[PhotoMetadataField.CREATOR])
        val edited = edit(PhotoMetadataFormat.PNG, original, PhotoMetadataChanges(fields = mapOf(PhotoMetadataField.CREATOR to "New name")))
        assertFalse(edited.decodeToString().contains("Existing name"))
        assertEquals("New name", PhotoMetadataDocument.read(PhotoMetadataFormat.PNG, edited).values[PhotoMetadataField.CREATOR])
        assertArrayEquals(base + pixels, edit(PhotoMetadataFormat.PNG, edited, PhotoMetadataChanges(clearAll = true)))
    }

    @Test fun `clearing PNG location text preserves unrelated text`() {
        val header = PNG + pngChunk("IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0))
        val caption = pngChunk("tEXt", "Title\u0000Unrelated caption".encodeToByteArray())
        val location = pngChunk("tEXt", "Location\u0000Private location".encodeToByteArray())
        val pixels = pngChunk("IDAT", byteArrayOf(1, 2, 3)) + pngChunk("IEND", byteArrayOf())
        assertArrayEquals(header + caption + pixels,
            edit(PhotoMetadataFormat.PNG, header + caption + location + pixels, PhotoMetadataChanges(clearLocation = true)))
    }

    private fun edit(format: PhotoMetadataFormat, input: ByteArray, changes: PhotoMetadataChanges): ByteArray =
        ByteArrayOutputStream().also { PhotoMetadataDocument.read(format, input).write(it, changes) }.toByteArray()

    private fun marker(type: Int, body: ByteArray): ByteArray = byteArrayOf(-1, type.toByte(),
        ((body.size + 2) ushr 8).toByte(), (body.size + 2).toByte()) + body

    private fun webp(vararg chunks: ByteArray): ByteArray = "RIFF".encodeToByteArray() +
        little(chunks.sumOf { it.size } + 4) + "WEBP".encodeToByteArray() + chunks.reduce(ByteArray::plus)

    private fun chunk(type: String, body: ByteArray): ByteArray = type.encodeToByteArray() + little(body.size) +
        body + ByteArray(body.size and 1)

    private fun pngChunk(type: String, body: ByteArray): ByteArray {
        val payload = type.encodeToByteArray() + body
        val crc = CRC32().apply { update(payload) }
        return ByteBuffer.allocate(4).putInt(body.size).array() + payload + ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
    }

    private fun little(value: Int) = ByteArray(4) { (value ushr (8 * it)).toByte() }
}

private val JPEG_EXIF_TEST = "Exif\u0000\u0000".encodeToByteArray()
private val SOI = byteArrayOf(-1, -40)
private val EOI = byteArrayOf(-1, -39)
private val SCAN = byteArrayOf(-1, -38, 0, 8, 1, 1, 0, 0, 63, 0, 1, -1, 0, 2, -1, -48, 3)
private val PNG = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
