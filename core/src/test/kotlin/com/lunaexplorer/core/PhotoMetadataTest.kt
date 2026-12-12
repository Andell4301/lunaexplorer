package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    @Test fun `cleaning rejects a malformed multi-picture index`() {
        val original = SOI + marker(0xe2, "MPF\u0000".encodeToByteArray()) + SCAN + EOI
        assertThrows(IOException::class.java) { PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, original) }
    }

    @Test fun `Ultra HDR erase removes private metadata from both JPEGs and repairs the picture index`() {
        val original = ultraHdrJpeg(extendedXmp = true, stalePrimarySize = true) + "private trailer".encodeToByteArray()
        assertEquals("private author", PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, original).values[PhotoMetadataField.CREATOR])
        val clean = edit(PhotoMetadataFormat.JPEG, original, PhotoMetadataChanges(clearAll = true))

        val (primary, gain) = assertUltraHdrImages(clean)
        assertEquals(clean.size, gain.last + 1)
        assertContainerLength(clean, primary, gain)
        val content = clean.decodeToString()
        assertFalse(content.contains("private"))
        assertFalse(content.contains("HasExtendedXMP"))
        assertTrue(content.contains("GainMapMax"))
        assertTrue(content.contains("ICC_PROFILE"))
        assertFalse(PhotoMetadataField.CREATOR in PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, clean).values)
    }

    @Test fun `Ultra HDR annotation changes preserve the untouched gain-map JPEG`() {
        val original = ultraHdrJpeg(byteOrder = ByteOrder.LITTLE_ENDIAN)
        val title = "A longer replacement title for the photograph"
        val edited = edit(PhotoMetadataFormat.JPEG, original,
            PhotoMetadataChanges(fields = mapOf(PhotoMetadataField.TITLE to title)))

        val (primary, gain) = assertUltraHdrImages(edited)
        assertContainerLength(edited, primary, gain)
        assertArrayEquals(original.sliceArray(pictureRanges(original).second), edited.sliceArray(gain))
        assertEquals(title, PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, edited).values[PhotoMetadataField.TITLE])
    }

    @Test fun `ISO gain-map metadata survives cleaning without an XMP container`() {
        val original = ultraHdrJpeg(useHdrXmp = false, useIso = true)
        val clean = edit(PhotoMetadataFormat.JPEG, original, PhotoMetadataChanges(clearAll = true))

        val (primary, gain) = assertUltraHdrImages(clean)
        assertTrue(clean.sliceArray(primary).hasSequence(ISO_GAIN_MAP + ByteArray(4)))
        assertTrue(clean.sliceArray(gain).hasSequence(ISO_GAIN_MAP + ISO_GAIN_MAP_VALUES))
        assertFalse(clean.decodeToString().contains("private"))
        assertArrayEquals(clean, edit(PhotoMetadataFormat.JPEG, clean, PhotoMetadataChanges(clearAll = true)))
    }

    @Test fun `cleaning rejects unsupported multi-picture JPEGs and inconsistent gain-map offsets`() {
        val unexplained = ultraHdrJpeg(useHdrXmp = false)
        val incorrectOffset = ultraHdrJpeg(gainOffsetError = 1)
        assertThrows(IOException::class.java) { edit(PhotoMetadataFormat.JPEG, unexplained, PhotoMetadataChanges(clearAll = true)) }
        assertThrows(IOException::class.java) { edit(PhotoMetadataFormat.JPEG, incorrectOffset, PhotoMetadataChanges(clearAll = true)) }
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

    private fun ultraHdrJpeg(extendedXmp: Boolean = false, stalePrimarySize: Boolean = false,
        byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN, useHdrXmp: Boolean = true, gainOffsetError: Int = 0,
        useIso: Boolean = false): ByteArray {
        val gainMetadata = if (useHdrXmp) xmp("""
            hdrgm:Version="1.0" hdrgm:GainMapMin="0" hdrgm:GainMapMax="2" hdrgm:Gamma="1"
            hdrgm:OffsetSDR="0.015625" hdrgm:OffsetHDR="0.015625" hdrgm:HDRCapacityMin="0"
            hdrgm:HDRCapacityMax="2" hdrgm:BaseRenditionIsHDR="False" xmp:CreatorTool="private gain map tool"
        """.trimIndent()) else byteArrayOf()
        val gainIso = if (useIso) marker(0xe2, ISO_GAIN_MAP + ISO_GAIN_MAP_VALUES) else byteArrayOf()
        val gain = SOI + gainMetadata + gainIso + marker(0xfe, "private gain map comment".encodeToByteArray()) + GAIN_SCAN + EOI
        val extensionId = "0123456789ABCDEF0123456789ABCDEF"
        val extensionProperty = if (extendedXmp) "xmpNote:HasExtendedXMP=\"$extensionId\"" else ""
        val primaryMetadata = if (useHdrXmp) xmp("""
            hdrgm:Version="1.0" xmp:CreatorTool="private camera tool" $extensionProperty
        """.trimIndent(), """
            <Container:Directory><rdf:Seq>
              <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/></rdf:li>
              <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="GainMap"
                Item:Length="${gain.size}"/></rdf:li>
            </rdf:Seq></Container:Directory>
            <dc:creator><rdf:Seq><rdf:li>private author</rdf:li></rdf:Seq></dc:creator>
        """.trimIndent()) else byteArrayOf()
        val extension = if (extendedXmp) {
            val payload = "private extended packet".encodeToByteArray()
            marker(0xe1, "http://ns.adobe.com/xmp/extension/\u0000$extensionId".encodeToByteArray() +
                ByteBuffer.allocate(8).putInt(payload.size).putInt(0).array() + payload)
        } else byteArrayOf()
        val primaryIso = if (useIso) marker(0xe2, ISO_GAIN_MAP + ByteArray(4)) else byteArrayOf()
        val beforeIndex = SOI + primaryMetadata + primaryIso + extension +
            marker(0xe2, "ICC_PROFILE\u0000\u0001\u0001color profile".encodeToByteArray())
        val iptcTitle = "private IPTC".encodeToByteArray()
        val iptcDataset = byteArrayOf(0x1c, 2, 5, 0, iptcTitle.size.toByte()) + iptcTitle
        val iptc = "Photoshop 3.0\u00008BIM".encodeToByteArray() + byteArrayOf(4, 4, 0, 0) +
            ByteBuffer.allocate(4).putInt(iptcDataset.size).array() + iptcDataset + ByteArray(iptcDataset.size and 1)
        val afterIndex = marker(0xed, iptc) + SCAN + EOI
        val primaryLength = beforeIndex.size + mpf(0, 0, 0, byteOrder).size + afterIndex.size
        val declaredPrimaryLength = if (stalePrimarySize) primaryLength - 4 else primaryLength
        val gainOffset = primaryLength - (beforeIndex.size + 8) + gainOffsetError
        return beforeIndex + mpf(declaredPrimaryLength, gain.size, gainOffset, byteOrder) + afterIndex + gain
    }

    private fun xmp(attributes: String, body: String = ""): ByteArray = marker(0xe1, ("http://ns.adobe.com/xap/1.0/\u0000" + """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description rdf:about="" xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/"
                xmlns:Container="http://ns.google.com/photos/1.0/container/"
                xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                xmlns:dc="http://purl.org/dc/elements/1.1/"
                xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmlns:xmpNote="http://ns.adobe.com/xmp/note/" $attributes>
              $body
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
    """.trimIndent()).encodeToByteArray())

    private fun mpf(primaryLength: Int, gainLength: Int, gainOffset: Int, byteOrder: ByteOrder): ByteArray {
        val tiff = ByteBuffer.allocate(82).order(byteOrder)
        tiff.putShort(if (byteOrder == ByteOrder.BIG_ENDIAN) 0x4d4d else 0x4949).putShort(42).putInt(8)
        tiff.putShort(3)
        tiff.putShort(0xb000.toShort()).putShort(7).putInt(4).put("0100".encodeToByteArray())
        tiff.putShort(0xb001.toShort()).putShort(4).putInt(1).putInt(2)
        tiff.putShort(0xb002.toShort()).putShort(7).putInt(32).putInt(50)
        tiff.putInt(0)
        tiff.putInt(0x00030000).putInt(primaryLength).putInt(0).putInt(0)
        tiff.putInt(0).putInt(gainLength).putInt(gainOffset).putInt(0)
        return marker(0xe2, "MPF\u0000".encodeToByteArray() + tiff.array())
    }

    private fun pictureRanges(jpeg: ByteArray): Pair<IntRange, IntRange> {
        val tiffStart = jpeg.offsetOf("MPF\u0000".encodeToByteArray()) + 4
        val entries = ByteBuffer.wrap(jpeg, tiffStart, jpeg.size - tiffStart).slice()
        if (entries.getShort(0) == 0x4949.toShort()) entries.order(ByteOrder.LITTLE_ENDIAN)
        val index = entries.getInt(4)
        val records = (0 until entries.getShort(index)).map { index + 2 + it * 12 }
            .first { entries.getShort(it) == 0xb002.toShort() }
            .let { entries.getInt(it + 8) }
        val auxiliary = tiffStart + entries.getInt(records + 24)
        return (0 until entries.getInt(records + 4)) to (auxiliary until auxiliary + entries.getInt(records + 20))
    }

    private fun assertUltraHdrImages(jpeg: ByteArray): Pair<IntRange, IntRange> {
        val (primary, gain) = pictureRanges(jpeg)
        assertEquals(primary.last + 1, gain.first)
        assertArrayEquals(SCAN + EOI, jpeg.sliceArray((primary.last + 1 - SCAN.size - EOI.size)..primary.last))
        assertArrayEquals(SOI, jpeg.copyOfRange(gain.first, gain.first + SOI.size))
        assertArrayEquals(GAIN_SCAN + EOI, jpeg.sliceArray((gain.last + 1 - GAIN_SCAN.size - EOI.size)..gain.last))
        return primary to gain
    }

    private fun assertContainerLength(jpeg: ByteArray, primary: IntRange, gain: IntRange) {
        val primaryHeader = jpeg.sliceArray(primary).decodeToString()
        val gainLength = Regex("Item:Length=\"(\\d+)\"").find(primaryHeader)?.groupValues?.get(1)?.toInt()
        assertEquals(gain.last + 1 - gain.first, gainLength)
    }

    private fun ByteArray.hasSequence(sequence: ByteArray): Boolean = offsetOf(sequence) >= 0

    private fun ByteArray.offsetOf(sequence: ByteArray): Int = (0..size - sequence.size).firstOrNull { start ->
        sequence.indices.all { this[start + it] == sequence[it] }
    } ?: -1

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
private val GAIN_SCAN = byteArrayOf(-1, -38, 0, 8, 1, 1, 0, 0, 63, 0, 6, -1, 0, 7)
private val ISO_GAIN_MAP = "urn:iso:std:iso:ts:21496:-1\u0000".encodeToByteArray()
private val ISO_GAIN_MAP_VALUES = ByteBuffer.allocate(37).putInt(0).put(0x0a).putInt(10).putInt(0).putInt(20)
    .putInt(0).putInt(20).putInt(10).putInt(0).putInt(0).array()
private val PNG = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
