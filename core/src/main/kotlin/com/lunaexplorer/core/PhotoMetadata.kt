package com.lunaexplorer.core

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

enum class PhotoMetadataFormat(val mimeType: String, val extension: String) {
    JPEG("image/jpeg", "jpg"),
    PNG("image/png", "png"),
    WEBP("image/webp", "webp");

    companion object {
        fun forEntry(entry: Entry): PhotoMetadataFormat? {
            if (entry.directory || Capability.READ !in entry.capabilities) return null
            return when (entry.name.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg", "jpe", "jfif" -> JPEG
                "png", "apng" -> PNG
                "webp" -> WEBP
                else -> entries.firstOrNull { it.mimeType == entry.mimeType.substringBefore(';').lowercase() }
            }
        }
    }
}

data class PhotoMetadataChanges(
    val fields: Map<PhotoMetadataField, String> = emptyMap(),
    val clearAll: Boolean = false,
    val clearLocation: Boolean = false,
    val clearExif: Boolean = false,
    val clearXmp: Boolean = false,
    val clearIptc: Boolean = false,
    val clearComments: Boolean = false,
    val clearColorProfile: Boolean = false,
)

class PhotoMetadataDocument private constructor(
    val format: PhotoMetadataFormat,
    private val source: PhotoInput,
    private val parts: List<PhotoPart>,
    private val end: Int,
    private val extendedXmp: Boolean,
    private val xmp: PhotoPart?,
    private val exif: PhotoPart?,
) {
    val values: Map<PhotoMetadataField, String> by lazy {
        val exifValues = exif?.let { readPhotoExif(body(it)) }.orEmpty()
        val xmpValues = xmp?.let { readPhotoXmp(xmpBody(it)) }.orEmpty()
        val legacy = buildMap {
            for (part in parts) when (part.kind) {
                PhotoKind.COMMENT -> {
                    if (format == PhotoMetadataFormat.JPEG) put(PhotoMetadataField.COMMENT, body(part).decodeToString())
                    else {
                        val field = pngField(pngKeyword(part)) ?: continue
                        put(field, pngText(part).decodeToString())
                    }
                }
                PhotoKind.IPTC -> putAll(readPhotoIptc(body(part)))
                else -> Unit
            }
        }
        legacy + exifValues + xmpValues
    }

    fun write(output: OutputStream, changes: PhotoMetadataChanges, checkCancelled: () -> Unit = {}) {
        if (extendedXmp && !changes.clearAll && !changes.clearXmp && changes.fields.isNotEmpty()) {
            throw IOException("Clear extended XMP before editing these fields")
        }
        val orientation = exif?.let { photoOrientation(body(it)) } ?: if (changes.clearAll || changes.clearXmp) {
            xmp?.let {
                try { photoXmpOrientation(xmpBody(it)) } catch (_: IOException) { null }
            }
        } else null
        val editExif = changes.fields.keys.any { it.exifTag != null }
        val replaceExif = changes.clearAll || changes.clearExif || changes.clearLocation || changes.clearComments ||
            changes.clearXmp && exif == null && orientation != null || editExif
        val newExif = if (!replaceExif) null else editPhotoExif(
            exif?.takeUnless { changes.clearAll || changes.clearExif }?.let(::body), orientation, changes,
        )
        val replaceXmp = changes.clearAll || changes.clearXmp || changes.clearLocation || changes.clearComments || changes.fields.isNotEmpty()
        val newXmp = if (!replaceXmp) null else editPhotoXmp(
            xmp?.takeUnless { changes.clearAll || changes.clearXmp || extendedXmp && (changes.clearLocation || changes.clearComments) }
                ?.let(::xmpBody), changes,
        )
        val kept = parts.filter { part ->
            when (part.kind) {
                PhotoKind.IMAGE, PhotoKind.DENSITY, PhotoKind.TRANSFORM -> true
                PhotoKind.COLOR -> !changes.clearColorProfile
                PhotoKind.EXIF -> !replaceExif
                PhotoKind.EXTENDED_XMP -> !replaceXmp
                PhotoKind.XMP -> !replaceXmp
                PhotoKind.IPTC -> !changes.clearAll && !changes.clearIptc
                PhotoKind.COMMENT -> !changes.clearAll && !changes.clearComments && when (format) {
                    PhotoMetadataFormat.JPEG -> PhotoMetadataField.COMMENT !in changes.fields
                    PhotoMetadataFormat.PNG -> {
                        val keyword = pngKeyword(part)
                        pngField(keyword) !in changes.fields && (!changes.clearLocation || keyword.lowercase() !in PNG_LOCATION_KEYS)
                    }
                    PhotoMetadataFormat.WEBP -> true
                }
                PhotoKind.OTHER -> !changes.clearAll
            }
        }
        checkCancelled()
        when (format) {
            PhotoMetadataFormat.JPEG -> writeJpeg(output, kept, newExif, newXmp, changes, checkCancelled)
            PhotoMetadataFormat.PNG -> writePng(output, kept, newExif, newXmp, checkCancelled)
            PhotoMetadataFormat.WEBP -> writeWebp(output, kept, newExif, newXmp, changes, checkCancelled)
        }
        if (!changes.clearAll && end < source.size) source.copy(output, end, source.size, checkCancelled)
    }

    private fun body(part: PhotoPart): ByteArray {
        val size = part.dataEnd - part.dataStart - part.prefix
        if (size > MAX_PACKET) throw IOException("Photo metadata packet is too large")
        return source.read(part.dataStart + part.prefix, size)
    }

    private fun xmpBody(part: PhotoPart): ByteArray = if (format == PhotoMetadataFormat.PNG) pngText(part) else body(part)

    private fun pngKeyword(part: PhotoPart): String {
        val prefix = source.read(part.dataStart, minOf(80, part.dataEnd - part.dataStart))
        val end = prefix.indexOf(0)
        if (end !in 1..79) return ""
        return prefix.copyOfRange(0, end).toString(Charsets.ISO_8859_1)
    }

    private fun pngText(part: PhotoPart): ByteArray {
        val bytes = body(part)
        val keywordEnd = bytes.indexOf(0)
        if (keywordEnd !in 1..79) throw IOException("Invalid PNG text")
        val textStart: Int
        val compressed: Boolean
        when (part.type) {
            "iTXt" -> {
                if (keywordEnd + 4 >= bytes.size || bytes[keywordEnd + 2] != 0.toByte()) throw IOException("Invalid PNG text")
                compressed = bytes[keywordEnd + 1] == 1.toByte()
                var at = keywordEnd + 3
                repeat(2) {
                    while (at < bytes.size && bytes[at] != 0.toByte()) at++
                    if (at == bytes.size) throw IOException("Invalid PNG text")
                    at++
                }
                textStart = at
            }
            "zTXt" -> {
                if (keywordEnd + 1 >= bytes.size || bytes[keywordEnd + 1] != 0.toByte()) throw IOException("Invalid PNG text")
                compressed = true
                textStart = keywordEnd + 2
            }
            else -> {
                compressed = false
                textStart = keywordEnd + 1
            }
        }
        val text = if (!compressed) bytes.copyOfRange(textStart, bytes.size) else {
            val output = ByteArrayOutputStream()
            InflaterInputStream(bytes.inputStream(textStart, bytes.size - textStart)).use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > MAX_PACKET - output.size()) throw IOException("PNG text is too large")
                    output.write(buffer, 0, count)
                }
            }
            output.toByteArray()
        }
        return if (part.type == "iTXt" || part.kind == PhotoKind.XMP) text else text.toString(Charsets.ISO_8859_1).encodeToByteArray()
    }

    private fun writeJpeg(output: OutputStream, kept: List<PhotoPart>, exif: ByteArray?, xmp: ByteArray?,
        changes: PhotoMetadataChanges, checkCancelled: () -> Unit) {
        output.write(JPEG_SIGNATURE)
        var wroteMetadata = false
        for (part in kept) {
            checkCancelled()
            if (!wroteMetadata && part.kind != PhotoKind.DENSITY) {
                if (exif != null) jpegPacket(output, 0xe1, JPEG_EXIF, exif)
                if (xmp != null) jpegPacket(output, 0xe1, JPEG_XMP, xmp)
                wroteMetadata = true
            }
            if (changes.clearAll && part.kind == PhotoKind.DENSITY) {
                val body = source.read(part.dataStart, 14)
                body[12] = 0
                body[13] = 0
                jpegPacket(output, 0xe0, byteArrayOf(), body)
            } else if (part.kind == PhotoKind.IPTC && (changes.clearLocation || changes.fields.keys.any { it in IPTC_FIELDS })) {
                editPhotoIptc(body(part), changes)?.let { jpegPacket(output, 0xed, byteArrayOf(), it) }
            } else {
                source.copy(output, part.start, part.end, checkCancelled)
            }
        }
    }

    private fun writePng(output: OutputStream, kept: List<PhotoPart>, exif: ByteArray?, xmp: ByteArray?,
        checkCancelled: () -> Unit) {
        output.write(PNG_SIGNATURE)
        var wroteMetadata = false
        for (part in kept) {
            if (!wroteMetadata && part.type == "IDAT") {
                if (exif != null) pngPacket(output, "eXIf", exif)
                if (xmp != null) pngPacket(output, "iTXt", PNG_XMP + xmp)
                wroteMetadata = true
            }
            source.copy(output, part.start, part.end, checkCancelled)
        }
    }

    private fun writeWebp(output: OutputStream, kept: List<PhotoPart>, exif: ByteArray?, xmp: ByteArray?,
        changes: PhotoMetadataChanges, checkCancelled: () -> Unit) {
        val sourceHeader = kept.firstOrNull { it.type == "VP8X" }
        val hasExif = exif != null || kept.any { it.kind == PhotoKind.EXIF }
        val hasXmp = xmp != null || kept.any { it.kind == PhotoKind.XMP }
        val header = sourceHeader?.let(::body) ?: if (hasExif || hasXmp) webpExtendedHeader(kept) else null
        val frames = if (changes.clearAll) kept.filter { it.type == "ANMF" }.associateWith { frame ->
            webpFrameParts(source, frame, checkCancelled).filter { it.type in WEBP_FRAME_TYPES }
        } else emptyMap()
        val payload = kept.filterNot { it.type == "VP8X" }
        val size = 4L + (header?.let { webpSize(it.size) } ?: 0) +
            payload.sumOf { part -> frames[part]?.let { webpSize(16 + it.sumOf { p -> p.end - p.start }).toLong() }
                ?: (part.end - part.start).toLong() } +
            (exif?.let { webpSize(it.size) } ?: 0) + (xmp?.let { webpSize(it.size) } ?: 0)
        if (size > Int.MAX_VALUE) throw IOException("Photo is too large")
        output.write("RIFF".encodeToByteArray())
        output.write(little(size.toInt()))
        output.write("WEBP".encodeToByteArray())
        if (header != null) {
            val flags = header[0].toInt() and 0x12
            header[0] = (flags or (if (hasExif) 8 else 0) or (if (hasXmp) 4 else 0) or
                (if (kept.any { it.kind == PhotoKind.COLOR }) 32 else 0)).toByte()
            webpPacket(output, "VP8X", header)
        }
        for (part in payload) {
            val frame = frames[part]
            if (frame == null) source.copy(output, part.start, part.end, checkCancelled)
            else {
                output.write("ANMF".encodeToByteArray())
                output.write(little(16 + frame.sumOf { it.end - it.start }))
                source.copy(output, part.dataStart, part.dataStart + 16, checkCancelled)
                for (chunk in frame) source.copy(output, chunk.start, chunk.end, checkCancelled)
            }
        }
        if (exif != null) webpPacket(output, "EXIF", exif)
        if (xmp != null) webpPacket(output, "XMP ", xmp)
    }

    private fun webpExtendedHeader(kept: List<PhotoPart>): ByteArray {
        val image = kept.singleOrNull { it.type == "VP8 " || it.type == "VP8L" } ?: invalidPhoto()
        val start = image.dataStart
        val alpha: Boolean
        val width: Int
        val height: Int
        if (image.type == "VP8L") {
            if (image.dataEnd - start < 5 || source.u8(start) != 0x2f) invalidPhoto()
            val dimensions = source.littleInt(start + 1)
            width = dimensions and 0x3fff
            height = (dimensions ushr 14) and 0x3fff
            alpha = dimensions and (1 shl 28) != 0
        } else {
            if (image.dataEnd - start < 10 || !source.starts(start + 3, byteArrayOf(-99, 1, 42))) invalidPhoto()
            width = (source.u8(start + 6) + (source.u8(start + 7) shl 8) and 0x3fff) - 1
            height = (source.u8(start + 8) + (source.u8(start + 9) shl 8) and 0x3fff) - 1
            alpha = false
        }
        if (width < 0 || height < 0) invalidPhoto()
        return byteArrayOf(if (alpha) 16 else 0, 0, 0, 0) + little(width).copyOf(3) + little(height).copyOf(3)
    }

    companion object {
        fun read(format: PhotoMetadataFormat, input: SeekableByteChannel, checkCancelled: () -> Unit = {}): PhotoMetadataDocument {
            val length = input.size()
            if (length !in 2L..Int.MAX_VALUE.toLong()) throw IOException("Photo is too large or empty")
            val source = PhotoInput(length.toInt(), checkCancelled) { at, target, length ->
                val buffer = ByteBuffer.wrap(target, 0, length)
                synchronized(input) {
                    input.position(at.toLong())
                    while (buffer.hasRemaining()) if (input.read(buffer) <= 0) invalidPhoto()
                }
            }
            return parse(format, source, checkCancelled)
        }

        fun read(format: PhotoMetadataFormat, input: ByteArray, checkCancelled: () -> Unit = {}): PhotoMetadataDocument =
            parse(format, PhotoInput(input.size, checkCancelled) { at, target, length -> input.copyInto(target, 0, at, at + length) }, checkCancelled)

        private fun parse(format: PhotoMetadataFormat, source: PhotoInput, checkCancelled: () -> Unit): PhotoMetadataDocument {
            val parts = when (format) {
                PhotoMetadataFormat.JPEG -> parseJpeg(source, checkCancelled)
                PhotoMetadataFormat.PNG -> parsePng(source, checkCancelled)
                PhotoMetadataFormat.WEBP -> parseWebp(source, checkCancelled)
            }
            return PhotoMetadataDocument(format, source, parts, parts.lastOrNull()?.end ?: invalidPhoto(),
                parts.any { it.kind == PhotoKind.EXTENDED_XMP }, parts.firstOrNull { it.kind == PhotoKind.XMP },
                parts.firstOrNull { it.kind == PhotoKind.EXIF })
        }
    }
}

private enum class PhotoKind { IMAGE, DENSITY, TRANSFORM, COLOR, EXIF, XMP, EXTENDED_XMP, IPTC, COMMENT, OTHER }
private data class PhotoPart(val type: String, val start: Int, val end: Int, val dataStart: Int, val dataEnd: Int,
    val kind: PhotoKind, val prefix: Int = 0)

private fun parseJpeg(input: PhotoInput, checkCancelled: () -> Unit): List<PhotoPart> = buildList {
    if (!input.starts(0, JPEG_SIGNATURE)) invalidPhoto()
    var at = 2
    var scans = 0
    while (at < input.size) {
        checkCancelled()
        if (size == MAX_PARTS || input.u8(at) != 0xff) invalidPhoto()
        val start = at++
        while (input.u8(at) == 0xff) at++
        val marker = input.u8(at++)
        if (marker == 0xd9) {
            if (scans == 0) invalidPhoto()
            add(PhotoPart("", start, at, at, at, PhotoKind.IMAGE))
            return@buildList
        }
        if (marker < 0xc0 || marker in 0xd0..0xd8) invalidPhoto()
        val length = (input.u8(at) shl 8) or input.u8(at + 1)
        if (length < 2 || length > input.size - at) invalidPhoto()
        val data = at + 2
        at += length
        fun has(prefix: ByteArray): Boolean = prefix.size <= at - data && input.starts(data, prefix)
        if (marker == 0xe2 && has(JPEG_MPF)) throw IOException("Multi-image JPEG metadata cannot be rewritten")
        val (kind, skip) = when {
            marker == 0xe0 && at - data >= 14 && has(JPEG_JFIF) -> PhotoKind.DENSITY to 0
            marker == 0xe1 && has(JPEG_EXIF) -> PhotoKind.EXIF to JPEG_EXIF.size
            marker == 0xe1 && has(JPEG_XMP) -> PhotoKind.XMP to JPEG_XMP.size
            marker == 0xe1 && has(JPEG_EXTENDED_XMP) -> PhotoKind.EXTENDED_XMP to JPEG_EXTENDED_XMP.size
            marker == 0xe2 && has(JPEG_ICC) -> PhotoKind.COLOR to 0
            marker == 0xed && has(JPEG_PHOTOSHOP) -> PhotoKind.IPTC to 0
            marker == 0xee && at - data == 12 && has(JPEG_ADOBE) -> PhotoKind.TRANSFORM to 0
            marker == 0xfe -> PhotoKind.COMMENT to 0
            marker in 0xe0..0xef -> PhotoKind.OTHER to 0
            else -> PhotoKind.IMAGE to 0
        }
        add(PhotoPart("", start, at, data, at, kind, skip))
        if (marker == 0xda) {
            scans++
            val entropy = at
            at = input.jpegMarkerAfter(at)
            if (at > entropy) add(PhotoPart("", entropy, at, entropy, at, PhotoKind.IMAGE))
        }
    }
    invalidPhoto()
}

private fun parsePng(input: PhotoInput, checkCancelled: () -> Unit): List<PhotoPart> = buildList {
    if (!input.starts(0, PNG_SIGNATURE)) invalidPhoto()
    var at = PNG_SIGNATURE.size
    var pixels = false
    while (at < input.size) {
        checkCancelled()
        if (size == MAX_PARTS || input.size - at < 12) invalidPhoto()
        val length = input.bigInt(at)
        if (length < 0 || length > input.size - at - 12) invalidPhoto()
        val type = input.read(at + 4, 4).decodeToString()
        val data = at + 8
        val next = data + length + 4
        if (isEmpty() && (type != "IHDR" || length != 13)) invalidPhoto()
        val xmp = type in PNG_TEXT_CHUNKS && length >= PNG_XMP_KEY.size && input.starts(data, PNG_XMP_KEY)
        val kind = when {
            type in PNG_IMAGE_CHUNKS -> PhotoKind.IMAGE
            type == "iCCP" -> PhotoKind.COLOR
            type == "eXIf" -> PhotoKind.EXIF
            xmp -> PhotoKind.XMP
            type in PNG_TEXT_CHUNKS -> PhotoKind.COMMENT
            type.firstOrNull() in 'A'..'Z' -> invalidPhoto()
            else -> PhotoKind.OTHER
        }
        add(PhotoPart(type, at, next, data, data + length, kind))
        if (type == "IDAT") pixels = true
        if (type == "IEND") {
            if (!pixels || length != 0) invalidPhoto()
            return@buildList
        }
        at = next
    }
    invalidPhoto()
}

private fun parseWebp(input: PhotoInput, checkCancelled: () -> Unit): List<PhotoPart> {
    if (!input.starts(0, "RIFF".encodeToByteArray()) || !input.starts(8, "WEBP".encodeToByteArray())) invalidPhoto()
    val size = input.littleInt(4)
    if (size !in 4..(input.size - 8)) invalidPhoto()
    val parts = webpParts(input, 12, size + 8, checkCancelled)
    if (parts.none { it.type in setOf("VP8 ", "VP8L", "ANMF") } ||
        parts.any { it.type == "VP8X" && (it.start != 12 || it.dataEnd - it.dataStart != 10) }) invalidPhoto()
    return parts
}

private fun webpParts(input: PhotoInput, start: Int, end: Int, checkCancelled: () -> Unit): List<PhotoPart> = buildList {
    var at = start
    while (at < end) {
        checkCancelled()
        if (size == MAX_PARTS || end - at < 8) invalidPhoto()
        val type = input.read(at, 4).decodeToString()
        val length = input.littleInt(at + 4)
        if (length < 0 || length.toLong() + (length and 1) > end - at - 8) invalidPhoto()
        val body = at + 8
        val next = body + length + (length and 1)
        val kind = when (type) {
            "VP8X", "VP8 ", "VP8L", "ANIM", "ANMF", "ALPH" -> PhotoKind.IMAGE
            "ICCP" -> PhotoKind.COLOR
            "EXIF" -> PhotoKind.EXIF
            "XMP " -> PhotoKind.XMP
            else -> PhotoKind.OTHER
        }
        add(PhotoPart(type, at, next, body, body + length, kind))
        at = next
    }
}

private fun webpFrameParts(input: PhotoInput, frame: PhotoPart, checkCancelled: () -> Unit): List<PhotoPart> {
    if (frame.dataEnd - frame.dataStart < 16) invalidPhoto()
    return webpParts(input, frame.dataStart + 16, frame.dataEnd, checkCancelled).also { items ->
        if (items.none { it.type == "VP8 " || it.type == "VP8L" }) invalidPhoto()
    }
}

private class PhotoInput(val size: Int, private val checkCancelled: () -> Unit,
    private val load: (Int, ByteArray, Int) -> Unit) {
    private val cache = ByteArray(64 * 1024)
    private var cacheStart = -1
    private var cacheEnd = 0

    fun u8(at: Int): Int {
        if (at !in 0 until size) invalidPhoto()
        if (at !in cacheStart until cacheEnd) {
            cacheStart = at
            cacheEnd = at + minOf(cache.size, size - at)
            checkCancelled()
            load(at, cache, cacheEnd - at)
        }
        return cache[at - cacheStart].toInt() and 255
    }

    fun starts(at: Int, bytes: ByteArray): Boolean =
        at >= 0 && bytes.size <= size - at && bytes.indices.all { u8(at + it) == (bytes[it].toInt() and 255) }

    fun littleInt(at: Int): Int = u8(at) or (u8(at + 1) shl 8) or (u8(at + 2) shl 16) or (u8(at + 3) shl 24)
    fun bigInt(at: Int): Int = (u8(at) shl 24) or (u8(at + 1) shl 16) or (u8(at + 2) shl 8) or u8(at + 3)

    fun read(at: Int, count: Int): ByteArray {
        if (at !in 0..size || count !in 0..(size - at)) invalidPhoto()
        return ByteArray(count).also { load(at, it, count) }
    }

    fun copy(output: OutputStream, first: Int, end: Int, checkCancelled: () -> Unit) {
        if (first !in 0..end || end > size) invalidPhoto()
        val buffer = ByteArray(minOf(128 * 1024, end - first))
        var at = first
        while (at < end) {
            checkCancelled()
            val count = minOf(buffer.size, end - at)
            load(at, buffer, count)
            output.write(buffer, 0, count)
            at += count
        }
    }

    fun jpegMarkerAfter(start: Int): Int {
        var at = start
        while (at < size) {
            if (u8(at++) != 0xff) continue
            val markerStart = at - 1
            while (u8(at) == 0xff) at++
            val code = u8(at++)
            if (code != 0 && code !in 0xd0..0xd7) return markerStart
        }
        invalidPhoto()
    }
}

private fun jpegPacket(output: OutputStream, marker: Int, prefix: ByteArray, bytes: ByteArray) {
    val length = prefix.size + bytes.size + 2
    if (length > 65535) throw IOException("JPEG metadata is too large")
    output.write(byteArrayOf(-1, marker.toByte(), (length ushr 8).toByte(), length.toByte()))
    output.write(prefix)
    output.write(bytes)
}

private fun pngPacket(output: OutputStream, name: String, bytes: ByteArray) {
    val type = name.encodeToByteArray()
    val crc = CRC32().apply { update(type); update(bytes) }
    output.write(little(bytes.size).reversedArray())
    output.write(type)
    output.write(bytes)
    output.write(little(crc.value.toInt()).reversedArray())
}

private fun webpPacket(output: OutputStream, name: String, bytes: ByteArray) {
    output.write(name.encodeToByteArray())
    output.write(little(bytes.size))
    output.write(bytes)
    if (bytes.size and 1 != 0) output.write(0)
}

private fun little(value: Int): ByteArray = ByteArray(4) { (value ushr (it * 8)).toByte() }
private fun webpSize(size: Int): Int = size + (size and 1) + 8
private fun invalidPhoto(): Nothing = throw IOException("Invalid or unsupported photo container")

private const val MAX_PACKET = 4 * 1024 * 1024
private const val MAX_PARTS = 131_072
private val JPEG_SIGNATURE = byteArrayOf(-1, -40)
private val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
private val JPEG_EXIF = "Exif\u0000\u0000".encodeToByteArray()
private val JPEG_XMP = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()
private val JPEG_EXTENDED_XMP = "http://ns.adobe.com/xmp/extension/\u0000".encodeToByteArray()
private val JPEG_JFIF = "JFIF\u0000".encodeToByteArray()
private val JPEG_ICC = "ICC_PROFILE\u0000".encodeToByteArray()
private val JPEG_ADOBE = "Adobe".encodeToByteArray()
private val JPEG_MPF = "MPF\u0000".encodeToByteArray()
private val JPEG_PHOTOSHOP = "Photoshop 3.0\u0000".encodeToByteArray()
private val PNG_XMP = "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000".encodeToByteArray()
private val PNG_XMP_KEY = "XML:com.adobe.xmp\u0000".encodeToByteArray()
private val PNG_TEXT_CHUNKS = setOf("tEXt", "iTXt", "zTXt")
private val PNG_LOCATION_KEYS = setOf("location", "latitude", "longitude", "gps", "city", "country", "state")
private val PNG_IMAGE_CHUNKS = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "sBIT", "cICP",
    "mDCV", "cLLI", "bKGD", "pHYs", "acTL", "fcTL", "fdAT")
private val WEBP_FRAME_TYPES = setOf("ALPH", "VP8 ", "VP8L")

private fun pngField(keyword: String): PhotoMetadataField? = when (keyword.lowercase()) {
    "author" -> PhotoMetadataField.CREATOR
    "creation time" -> PhotoMetadataField.DATE_TAKEN
    else -> PhotoMetadataField.entries.firstOrNull { it.label.equals(keyword, ignoreCase = true) }
}
