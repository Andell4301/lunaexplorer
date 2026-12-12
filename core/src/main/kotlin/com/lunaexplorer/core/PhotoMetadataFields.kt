package com.lunaexplorer.core

import com.adobe.internal.xmp.XMPException
import com.adobe.internal.xmp.XMPMeta
import com.adobe.internal.xmp.XMPMetaFactory
import com.adobe.internal.xmp.options.ParseOptions
import com.adobe.internal.xmp.options.PropertyOptions
import com.adobe.internal.xmp.options.SerializeOptions
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PhotoMetadataField(val label: String, internal val ns: String, internal val property: String,
    internal val exifTag: Int? = null, internal val exifDirectory: Int = 0, internal val alternateTags: List<Int> = emptyList()) {
    TITLE("Title", DC, "title", 0x010d, alternateTags = listOf(0x9c9b)),
    DESCRIPTION("Description", DC, "description", 0x010e, alternateTags = listOf(0x9c9f)),
    CREATOR("Creator", DC, "creator", 0x013b, alternateTags = listOf(0x9c9d)),
    COPYRIGHT("Copyright", DC, "rights", 0x8298),
    COMMENT("Comment", EXIF, "UserComment", 0x9286, EXIF_POINTER, listOf(0x9c9c)),
    KEYWORDS("Keywords", DC, "subject", 0x9c9e),
    RATING("Rating", XMP, "Rating", 0x4746, alternateTags = listOf(0x4749)),
    DATE_TAKEN("Date taken", EXIF, "DateTimeOriginal", 0x9003, EXIF_POINTER, listOf(0x9291, 0x9011)),
    CAMERA_MAKE("Camera make", TIFF, "Make", 0x010f),
    CAMERA_MODEL("Camera model", TIFF, "Model", 0x0110),
    LENS("Lens", EXIF_EXT, "LensModel", 0xa434, EXIF_POINTER),
    SOFTWARE("Software", XMP, "CreatorTool", 0x0131),
    LATITUDE("Latitude", EXIF, "GPSLatitude", 2, GPS_POINTER),
    LONGITUDE("Longitude", EXIF, "GPSLongitude", 4, GPS_POINTER);

    internal val location: Boolean get() = exifDirectory == GPS_POINTER
}

internal fun readPhotoXmp(bytes: ByteArray): Map<PhotoMetadataField, String> {
    val xmp = try { parseXmp(bytes) } catch (_: IOException) { return emptyMap() }
    return PhotoMetadataField.entries.mapNotNull { field ->
        val value = try {
            when (field) {
                PhotoMetadataField.TITLE, PhotoMetadataField.DESCRIPTION, PhotoMetadataField.COPYRIGHT ->
                    xmp.getLocalizedText(field.ns, field.property, null, "x-default")?.value
                PhotoMetadataField.CREATOR, PhotoMetadataField.KEYWORDS -> (1..xmp.countArrayItems(field.ns, field.property))
                    .take(128).mapNotNull { xmp.getArrayItem(field.ns, field.property, it)?.value }.joinToString(", ")
                PhotoMetadataField.COMMENT -> xmp.getLocalizedText(field.ns, field.property, null, "x-default")?.value
                    ?: xmp.getPropertyString(field.ns, field.property)
                PhotoMetadataField.LATITUDE, PhotoMetadataField.LONGITUDE -> xmp.getPropertyString(field.ns, field.property)
                    ?.let(::decimalCoordinate)
                else -> xmp.getPropertyString(field.ns, field.property)
            }
        } catch (_: XMPException) { null }
        value?.takeUnless(String::isEmpty)?.let { field to it }
    }.toMap()
}

internal fun photoXmpOrientation(bytes: ByteArray): Int? = try {
    parseXmp(bytes).getPropertyInteger(TIFF, "Orientation")?.takeIf { it in 1..8 }
} catch (_: XMPException) { null }

private fun decimalCoordinate(value: String): String? {
    value.toDoubleOrNull()?.let { return it.toString() }
    val suffix = value.lastOrNull() ?: return null
    if (suffix !in "NSEW") return null
    val parts = value.dropLast(1).split(',').map { it.toDoubleOrNull() ?: return null }
    if (parts.size !in 2..3) return null
    val decimal = parts[0] + parts[1] / 60 + parts.getOrElse(2) { 0.0 } / 3600
    return (if (suffix == 'S' || suffix == 'W') -decimal else decimal).toString()
}

internal fun editPhotoXmp(original: ByteArray?, changes: PhotoMetadataChanges): ByteArray? {
    val fields = changes.effectiveFields()
    if (original == null && fields.values.all(String::isEmpty)) return null
    val xmp = original?.let(::parseXmp) ?: XMPMetaFactory.create()
    try {
        if (changes.clearLocation) {
            for (property in GPS_PROPERTIES) xmp.deleteProperty(EXIF, property)
            for (property in listOf("City", "Country", "State")) xmp.deleteProperty(PHOTOSHOP, property)
            for (property in listOf("Location", "CountryCode")) xmp.deleteProperty(IPTC_CORE, property)
            for (property in listOf("LocationCreated", "LocationShown")) xmp.deleteProperty(IPTC_EXT, property)
        }
        for ((field, value) in fields) {
            validateField(field, value)
            if (value.isEmpty()) {
                xmp.deleteProperty(field.ns, field.property)
                continue
            }
            when (field) {
                PhotoMetadataField.TITLE, PhotoMetadataField.DESCRIPTION, PhotoMetadataField.COPYRIGHT, PhotoMetadataField.COMMENT ->
                    xmp.setLocalizedText(field.ns, field.property, null, "x-default", value, null)
                PhotoMetadataField.CREATOR, PhotoMetadataField.KEYWORDS -> {
                    xmp.deleteProperty(field.ns, field.property)
                    val array = PropertyOptions().setArray(true)
                    if (field == PhotoMetadataField.CREATOR) array.setArrayOrdered(true)
                    val items = if (field == PhotoMetadataField.KEYWORDS) value.split(',').map(String::trim).filter(String::isNotEmpty)
                        else listOf(value)
                    for (item in items) xmp.appendArrayItem(field.ns, field.property, array, item, null)
                }
                PhotoMetadataField.LATITUDE, PhotoMetadataField.LONGITUDE -> {
                    val coordinate = checkNotNull(value.toDoubleOrNull())
                    val degrees = abs(coordinate).toInt()
                    val minutes = (abs(coordinate) - degrees) * 60
                    val direction = if (field == PhotoMetadataField.LATITUDE) {
                        if (coordinate < 0) 'S' else 'N'
                    } else if (coordinate < 0) 'W' else 'E'
                    xmp.setProperty(field.ns, field.property, "$degrees,$minutes$direction")
                }
                else -> xmp.setProperty(field.ns, field.property, value)
            }
        }
        if (!xmp.iterator().hasNext()) return null
        return XMPMetaFactory.serializeToBuffer(xmp, SerializeOptions().setPadding(0).setUseCompactFormat(true))
    } catch (error: XMPException) {
        throw IOException("Photo XMP could not be updated", error)
    }
}

internal fun parseXmp(bytes: ByteArray): XMPMeta = try {
    XMPMetaFactory.parseFromBuffer(bytes, ParseOptions().setDisallowDoctype(true))
} catch (error: XMPException) {
    throw IOException("XMP is damaged. Clear XMP before editing these fields", error)
}

private fun PhotoMetadataChanges.effectiveFields(): Map<PhotoMetadataField, String> {
    val added = if (clearComments && PhotoMetadataField.COMMENT !in fields) fields + (PhotoMetadataField.COMMENT to "") else fields
    return if (clearLocation) added.filterKeys { !it.location } else added
}

private fun validateField(field: PhotoMetadataField, value: String) {
    if (value.length > 16_384 || value.any { it.code < 32 && it !in "\n\r\t" }) {
        throw IOException("${field.label} contains invalid or excessive text")
    }
    if (value.isEmpty()) return
    if (field.location) {
        val limit = if (field == PhotoMetadataField.LATITUDE) 90.0 else 180.0
        val coordinate = value.toDoubleOrNull()
        if (coordinate == null || coordinate !in -limit..limit) throw IOException("Invalid ${field.label.lowercase()}")
    }
    if (field == PhotoMetadataField.RATING && value.toIntOrNull() !in -1..5) throw IOException("Rating must be between -1 and 5")
}

internal fun photoOrientation(bytes: ByteArray): Int? = try {
    val exif = PhotoExif(bytes)
    exif.main.firstOrNull { it.tag == ORIENTATION }?.let { exif.integer(it)?.takeIf { value -> value in 1..8 } }
} catch (_: IOException) { null }

internal fun readPhotoExif(bytes: ByteArray): Map<PhotoMetadataField, String> = try {
    val exif = PhotoExif(bytes)
    PhotoMetadataField.entries.mapNotNull { field ->
        val entries = exif.directory(field.exifDirectory)
        val tag = field.exifTag
        val candidate = entries.firstOrNull { it.tag == tag } ?: entries.firstOrNull { it.tag in field.alternateTags }
        val value = when {
            candidate == null -> null
            field == PhotoMetadataField.LATITUDE || field == PhotoMetadataField.LONGITUDE -> exif.coordinate(entries, field)
            field == PhotoMetadataField.RATING -> exif.integer(candidate)?.toString()
            else -> exif.text(candidate)
        }
        value?.takeUnless(String::isEmpty)?.let { field to it }
    }.toMap()
} catch (_: IOException) { emptyMap() }

internal fun editPhotoExif(original: ByteArray?, orientation: Int?, changes: PhotoMetadataChanges): ByteArray? {
    val fields = changes.effectiveFields()
    for ((field, value) in fields) validateField(field, value)
    if (original == null && fields.none { it.key.exifTag != null && it.value.isNotEmpty() }) {
        return orientation?.takeIf { it != 1 }?.let(::orientationExif)
    }
    val exif = PhotoExif(original ?: orientationExif(orientation ?: 1))
    val replacements = fields.filterKeys { it.exifTag != null }
    val main = exif.main.toMutableList()
    val exifFields = exif.directory(EXIF_POINTER).toMutableList()
    val coords = exif.directory(GPS_POINTER).toMutableList()
    val mutableBytes = exif.bytes.copyOf()
    val extra = ByteArrayOutputStream()

    fun erase(entries: MutableList<ExifEntry>, tags: Set<Int>) {
        for (old in entries) {
            if (old.tag !in tags || old.original == null) continue
            val raw = exif.rawRange(old)
            if (raw != null && raw.first != old.original + 8) mutableBytes.fill(0, raw.first, raw.last + 1)
            mutableBytes.fill(0, old.original, old.original + 12)
        }
        entries.removeAll { it.tag in tags }
    }

    fun appendValue(tag: Int, type: Int, count: Int, bytes: ByteArray): ExifEntry {
        val descriptor = ByteBuffer.allocate(12).order(exif.order).putShort(tag.toShort()).putShort(type.toShort()).putInt(count)
        if (bytes.size <= 4) descriptor.put(bytes)
        else {
            if ((mutableBytes.size + extra.size()) and 1 != 0) extra.write(0)
            descriptor.putInt(mutableBytes.size + extra.size())
            extra.write(bytes)
        }
        return ExifEntry(tag, descriptor.array())
    }

    fun appendDirectory(entries: List<ExifEntry>, next: Int): Int {
        if (entries.size > 65535) throw IOException("Too many EXIF tags")
        if ((mutableBytes.size + extra.size()) and 1 != 0) extra.write(0)
        val offset = mutableBytes.size + extra.size()
        val directory = ByteBuffer.allocate(6 + entries.size * 12).order(exif.order).putShort(entries.size.toShort())
        for (entry in entries.sortedBy { it.tag }) directory.put(entry.bytes)
        directory.putInt(next)
        extra.write(directory.array())
        return offset
    }

    val changedExif = replacements.any { it.key.exifDirectory == EXIF_POINTER }
    var changedGps = changes.clearLocation
    if (changes.clearLocation) {
        erase(coords, coords.map { it.tag }.toSet())
    }
    for ((field, value) in replacements) {
        val tag = field.exifTag ?: continue
        if (field.location) {
            changedGps = true
            erase(coords, setOf(tag, tag - 1))
            if (value.isNotEmpty()) {
                val coord = checkNotNull(value.toDoubleOrNull())
                val dms = abs(coord)
                val deg = dms.toInt()
                val minutes = (dms - deg) * 60
                val min = minutes.toInt()
                val seconds = ((minutes - min) * 60_000_000).roundToInt()
                val ref = if (field == PhotoMetadataField.LATITUDE) {
                    if (coord < 0) 'S' else 'N'
                } else if (coord < 0) 'W' else 'E'
                coords += appendValue(tag - 1, 2, 2, byteArrayOf(ref.code.toByte(), 0))
                val ratios = ByteBuffer.allocate(24).order(exif.order).putInt(deg).putInt(1).putInt(min).putInt(1)
                    .putInt(seconds).putInt(1_000_000).array()
                coords += appendValue(tag, 5, 3, ratios)
            }
            continue
        }
        val target = if (field.exifDirectory == 0) main else exifFields
        erase(target, setOf(tag) + field.alternateTags)
        if (target !== main) erase(main, field.alternateTags.toSet())
        if (value.isEmpty()) continue
        val ascii = value.all { it.code in 1..127 }
        when {
            field == PhotoMetadataField.RATING -> {
                val score = value.toInt()
                if (score >= 0) target += appendValue(tag, 3, 1,
                    ByteBuffer.allocate(2).order(exif.order).putShort(score.toShort()).array())
            }
            field == PhotoMetadataField.COMMENT -> if (ascii) {
                val bytes = ASCII_COMMENT + value.encodeToByteArray()
                target += appendValue(tag, 7, bytes.size, bytes)
            }
            ascii -> {
                val text = if (field == PhotoMetadataField.DATE_TAKEN && value.length >= 19 &&
                    value[4] == '-' && value[7] == '-' && value[10] == 'T') {
                    value.substring(0, 10).replace('-', ':') + " " + value.substring(11, 19)
                } else value
                val bytes = text.encodeToByteArray() + byteArrayOf(0)
                target += appendValue(tag, 2, bytes.size, bytes)
            }
            field.alternateTags.firstOrNull() in 0x9c9b..0x9c9f -> {
                val bytes = value.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)
                main += appendValue(field.alternateTags.first(), 1, bytes.size, bytes)
            }
        }
    }
    fun point(tag: Int, entries: List<ExifEntry>) {
        erase(main, setOf(tag))
        if (entries.isNotEmpty()) {
            val offset = appendDirectory(entries, 0)
            main += appendValue(tag, 4, 1, ByteBuffer.allocate(4).order(exif.order).putInt(offset).array())
        }
    }
    if (changedExif) point(EXIF_POINTER, exifFields)
    if (changedGps) point(GPS_POINTER, coords)
    if (main.size == 1 && main.first().tag == ORIENTATION && exif.nextDirectory == 0) {
        return orientation?.takeIf { it != 1 }?.let(::orientationExif)
    }
    if (main.isEmpty() && exif.nextDirectory == 0) return null
    val offset = appendDirectory(main, exif.nextDirectory)
    ByteBuffer.wrap(mutableBytes).order(exif.order).putInt(4, offset)
    return mutableBytes + extra.toByteArray()
}

private data class ExifEntry(val tag: Int, val bytes: ByteArray, val original: Int? = null)

private class PhotoExif(input: ByteArray) {
    val bytes = if (input.startsWith(EXIF_HEADER)) input.copyOfRange(EXIF_HEADER.size, input.size) else input
    val order = when {
        bytes.startsWith(byteArrayOf(73, 73, 42, 0)) -> ByteOrder.LITTLE_ENDIAN
        bytes.startsWith(byteArrayOf(77, 77, 0, 42)) -> ByteOrder.BIG_ENDIAN
        else -> invalidExif()
    }
    private val buffer = ByteBuffer.wrap(bytes).order(order)
    private val first = if (bytes.size >= 8) buffer.getInt(4) else invalidExif()
    val main = entries(first)
    val nextDirectory = buffer.getInt(first + 2 + main.size * 12)

    fun directory(tag: Int): List<ExifEntry> {
        if (tag == 0) return main
        val pointer = main.firstOrNull { it.tag == tag }?.let(::integer) ?: return emptyList()
        return entries(pointer)
    }

    fun rawRange(entry: ExifEntry): IntRange? {
        val at = entry.original ?: return null
        val type = buffer.getShort(at + 2).toInt() and 0xffff
        val units = TYPE_LENGTHS.getOrNull(type) ?: return null
        val count = buffer.getInt(at + 4).toLong() and 0xffffffffL
        val length = units * count
        val start = if (length <= 4) at + 8 else buffer.getInt(at + 8)
        if (length <= 0 || start !in 0..bytes.size || length > bytes.size - start) return null
        return start until (start + length.toInt())
    }

    fun integer(entry: ExifEntry): Int? {
        val at = entry.original ?: return null
        val raw = rawRange(entry) ?: return null
        return when (buffer.getShort(at + 2).toInt()) {
            1 -> bytes[raw.first].toInt() and 255
            3 -> if (raw.count() >= 2) buffer.getShort(raw.first).toInt() and 0xffff else null
            4 -> if (raw.count() >= 4) buffer.getInt(raw.first) else null
            else -> null
        }
    }

    fun text(entry: ExifEntry): String? {
        val raw = rawRange(entry) ?: return null
        if (raw.count() > 16_384) return null
        val data = bytes.copyOfRange(raw.first, raw.last + 1)
        return when {
            entry.tag in 0x9c9b..0x9c9f -> data.toString(Charsets.UTF_16LE).trimEnd('\u0000')
            data.startsWith(ASCII_COMMENT) -> data.copyOfRange(ASCII_COMMENT.size, data.size).decodeToString().trimEnd('\u0000')
            data.startsWith(UNICODE_COMMENT) -> data.copyOfRange(UNICODE_COMMENT.size, data.size)
                .toString(if (order == ByteOrder.LITTLE_ENDIAN) Charsets.UTF_16LE else Charsets.UTF_16BE).trimEnd('\u0000')
            else -> data.decodeToString().trimEnd('\u0000')
        }
    }

    fun coordinate(entries: List<ExifEntry>, field: PhotoMetadataField): String? {
        val tag = field.exifTag ?: return null
        val angle = entries.firstOrNull { it.tag == tag }?.let(::rawRange) ?: return null
        if (angle.count() != 24) return null
        val direction = entries.firstOrNull { it.tag == tag - 1 }?.let(::text) ?: return null
        var value = 0.0
        for (index in 0..2) {
            val start = angle.first + index * 8
            val numerator = buffer.getInt(start).toLong() and 0xffffffffL
            val denominator = buffer.getInt(start + 4).toLong() and 0xffffffffL
            if (denominator == 0L) return null
            value += numerator.toDouble() / denominator / when (index) { 0 -> 1; 1 -> 60; else -> 3600 }
        }
        if (direction == "S" || direction == "W") value = -value
        return value.toString()
    }

    private fun entries(start: Int): List<ExifEntry> {
        if (start !in 8..(bytes.size - 6)) invalidExif()
        val count = buffer.getShort(start).toInt() and 0xffff
        if (count > (bytes.size - start - 6) / 12) invalidExif()
        return List(count) { index ->
            val at = start + 2 + index * 12
            ExifEntry(buffer.getShort(at).toInt() and 0xffff, bytes.copyOfRange(at, at + 12), at)
        }
    }
}

private fun orientationExif(orientation: Int): ByteArray = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN)
    .put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
    .putShort(1).putShort(ORIENTATION.toShort()).putShort(3).putInt(1).putShort(orientation.toShort())
    .putShort(0).putInt(0).array()

private fun ByteArray.startsWith(prefix: ByteArray): Boolean = prefix.size <= size && prefix.indices.all { this[it] == prefix[it] }
private fun invalidExif(): Nothing = throw IOException("EXIF is damaged. Clear EXIF before editing these fields")

private const val DC = "http://purl.org/dc/elements/1.1/"
private const val TIFF = "http://ns.adobe.com/tiff/1.0/"
private const val EXIF = "http://ns.adobe.com/exif/1.0/"
private const val EXIF_EXT = "http://cipa.jp/exif/1.0/"
private const val XMP = "http://ns.adobe.com/xap/1.0/"
private const val PHOTOSHOP = "http://ns.adobe.com/photoshop/1.0/"
private const val IPTC_CORE = "http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/"
private const val IPTC_EXT = "http://iptc.org/std/Iptc4xmpExt/2008-02-29/"
private const val ORIENTATION = 0x0112
private const val EXIF_POINTER = 0x8769
private const val GPS_POINTER = 0x8825
private val EXIF_HEADER = "Exif\u0000\u0000".encodeToByteArray()
private val ASCII_COMMENT = "ASCII\u0000\u0000\u0000".encodeToByteArray()
private val UNICODE_COMMENT = "UNICODE\u0000".encodeToByteArray()
private val TYPE_LENGTHS = intArrayOf(0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4)
private val GPS_PROPERTIES = listOf("GPSVersionID", "GPSLatitude", "GPSLongitude", "GPSAltitudeRef", "GPSAltitude",
    "GPSTimeStamp", "GPSSatellites", "GPSStatus", "GPSMeasureMode", "GPSDOP", "GPSSpeedRef", "GPSSpeed",
    "GPSTrackRef", "GPSTrack", "GPSImgDirectionRef", "GPSImgDirection", "GPSMapDatum", "GPSDestLatitude",
    "GPSDestLongitude", "GPSDestBearingRef", "GPSDestBearing", "GPSDestDistanceRef", "GPSDestDistance",
    "GPSProcessingMethod", "GPSAreaInformation", "GPSDateStamp", "GPSDifferential", "GPSHPositioningError")
