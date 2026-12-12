package com.lunaexplorer.core

import com.adobe.internal.xmp.XMPException
import com.adobe.internal.xmp.XMPMeta
import com.adobe.internal.xmp.XMPMetaFactory
import com.adobe.internal.xmp.XMPPathFactory
import com.adobe.internal.xmp.options.PropertyOptions
import com.adobe.internal.xmp.options.SerializeOptions
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun unsupportedMultiImage(): Nothing = throw IOException("Multi-image JPEG metadata cannot be rewritten")

internal class JpegMpf private constructor(
    val gainMapStart: Int,
    val gainMapLength: Int,
    private val order: ByteOrder,
    private val imageEntries: ByteArray,
) {
    fun encode(primaryLength: Int, gainMapLength: Int, gainMapOffset: Int): ByteArray {
        val bytes = ByteBuffer.allocate(TIFF_LENGTH).order(order)
        val byteOrder = if (order == ByteOrder.BIG_ENDIAN) 0x4d else 0x49
        bytes.put(byteOrder.toByte()).put(byteOrder.toByte()).putShort(42).putInt(8)
        bytes.putShort(3)
        bytes.putShort(0xb000.toShort()).putShort(7).putInt(4).put(byteArrayOf(48, 49, 48, 48))
        bytes.putShort(0xb001.toShort()).putShort(4).putInt(1).putInt(2)
        bytes.putShort(0xb002.toShort()).putShort(7).putInt(32).putInt(50)
        bytes.putInt(0)
        val firstEntry = bytes.position()
        bytes.put(imageEntries)
        bytes.putInt(firstEntry + 4, primaryLength)
        bytes.putInt(firstEntry + 20, gainMapLength)
        bytes.putInt(firstEntry + 24, gainMapOffset)
        return bytes.array()
    }

    companion object {
        const val TIFF_LENGTH = 82

        fun read(tiff: ByteArray, tiffStart: Int, primaryEnd: Int, fileSize: Int): JpegMpf {
            if (tiff.size < 10) unsupportedMultiImage()
            val order = when {
                tiff[0] == 0x49.toByte() && tiff[1] == 0x49.toByte() -> ByteOrder.LITTLE_ENDIAN
                tiff[0] == 0x4d.toByte() && tiff[1] == 0x4d.toByte() -> ByteOrder.BIG_ENDIAN
                else -> unsupportedMultiImage()
            }
            val bytes = ByteBuffer.wrap(tiff).order(order)
            val ifd = bytes.getInt(4)
            if (bytes.getShort(2) != 42.toShort() || ifd !in 8..(tiff.size - 6)) unsupportedMultiImage()
            val count = bytes.getShort(ifd).toInt() and 0xffff
            if (count > (tiff.size - ifd - 6) / 12) unsupportedMultiImage()
            var hasCount = false
            var entries = -1
            for (i in 0 until count) {
                val at = ifd + 2 + i * 12
                val type = bytes.getShort(at + 2).toInt()
                val values = bytes.getInt(at + 4)
                val value = bytes.getInt(at + 8)
                when (bytes.getShort(at).toInt() and 0xffff) {
                    0xb000 -> if (type != 7 || values != 4 || tiff.copyOfRange(at + 8, at + 12).decodeToString() != "0100") {
                        unsupportedMultiImage()
                    }
                    0xb001 -> {
                        if (hasCount || type != 4 || values != 1 || value != 2) unsupportedMultiImage()
                        hasCount = true
                    }
                    0xb002 -> {
                        if (entries >= 0 || type != 7 || values != 32 || value !in (ifd + 6 + count * 12)..(tiff.size - 32)) {
                            unsupportedMultiImage()
                        }
                        entries = value
                    }
                }
            }
            if (!hasCount || entries < 0) unsupportedMultiImage()
            val primaryLength = bytes.getInt(entries + 4)
            val gainMapLength = bytes.getInt(entries + 20)
            val gainMapStart = tiffStart.toLong() + bytes.getInt(entries + 24)
            // Some cameras write an out-of-date size for the primary JPEG. Its EOI sets the boundary.
            if (bytes.getInt(entries + 8) != 0 || primaryLength <= 0 ||
                gainMapStart !in primaryEnd.toLong()..fileSize.toLong() || primaryLength > gainMapStart ||
                gainMapLength <= 0 || gainMapLength > fileSize - gainMapStart ||
                bytes.getInt(entries) and 0x07000000 != 0 || bytes.getInt(entries + 16) and 0x07000000 != 0) {
                unsupportedMultiImage()
            }
            return JpegMpf(gainMapStart.toInt(), gainMapLength, order, tiff.copyOfRange(entries, entries + 32))
        }
    }
}

internal class UltraHdrXmp private constructor(private val original: XMPMeta) {
    val hasVersion: Boolean get() = hdrXmp { original.getPropertyString(HDR, "Version") == "1.0" }

    val hasGainMapParameters: Boolean get() = hasVersion &&
        original.doesPropertyExist(HDR, "GainMapMax") && original.doesPropertyExist(HDR, "HDRCapacityMax")

    val extendedId: String? get() = hdrXmp { original.getPropertyString(XMP_NOTE, "HasExtendedXMP") }

    fun contains(fields: Set<PhotoMetadataField>): Boolean = fields.any { original.doesPropertyExist(it.ns, it.property) }

    fun container(gainMapLength: Int, primaryPadding: Int, gainMapPadding: Int): Boolean = hdrXmp {
        if (!original.doesPropertyExist(CONTAINER, "Directory")) return@hdrXmp false
        if (original.countArrayItems(CONTAINER, "Directory") != 2 ||
            item(1, "Semantic") != "Primary" || item(2, "Semantic") != "GainMap" ||
            item(1, "Mime") != "image/jpeg" || item(2, "Mime") != "image/jpeg" ||
            item(1, "URI") != null || item(2, "URI") != null ||
            item(2, "Length")?.toIntOrNull() != gainMapLength ||
            (item(1, "Padding") ?: "0").toIntOrNull() != primaryPadding ||
            item(2, "Padding")?.let { it.toIntOrNull() != gainMapPadding } == true) unsupportedMultiImage()
        true
    }

    fun update(clear: Boolean, dropExtended: Boolean, gainMapLength: Int? = null, dropPadding: Boolean = false): ByteArray? =
        hdrXmp {
            val xmp = if (clear) renderingMetadata() else original.clone() as XMPMeta
            if (dropExtended) xmp.deleteProperty(XMP_NOTE, "HasExtendedXMP")
            if (gainMapLength != null) {
                if (clear) {
                    for ((i, semantic) in listOf("Primary", "GainMap").withIndex()) {
                        xmp.appendArrayItem(CONTAINER, "Directory", PropertyOptions().setArrayOrdered(true), null,
                            PropertyOptions().setStruct(true))
                        xmp.setStructField(CONTAINER, itemPath(i + 1), ITEM, "Semantic", semantic, null)
                        xmp.setStructField(CONTAINER, itemPath(i + 1), ITEM, "Mime", "image/jpeg", null)
                    }
                }
                xmp.setStructField(CONTAINER, itemPath(2), ITEM, "Length", gainMapLength.toString(), null)
                xmp.deleteStructField(CONTAINER, itemPath(1), ITEM, "Length")
                for (i in 1..2) {
                    if (dropPadding) xmp.deleteStructField(CONTAINER, itemPath(i), ITEM, "Padding")
                    else if (clear) item(i, "Padding")?.let {
                        xmp.setStructField(CONTAINER, itemPath(i), ITEM, "Padding", it, null)
                    }
                }
            }
            if (!xmp.iterator().hasNext()) null
            else XMPMetaFactory.serializeToBuffer(xmp, SerializeOptions().setPadding(0).setUseCompactFormat(true))
        }

    private fun renderingMetadata(): XMPMeta {
        val clean = XMPMetaFactory.create()
        if (!hasVersion) return clean
        clean.setProperty(HDR, "Version", "1.0")
        for (field in HDR_REAL_FIELDS) {
            val property = original.getProperty(HDR, field) ?: continue
            if (property.options.isArrayOrdered && field in HDR_CHANNEL_FIELDS) {
                val count = original.countArrayItems(HDR, field)
                if (count !in setOf(1, 3)) unsupportedMultiImage()
                for (i in 1..count) {
                    clean.appendArrayItem(HDR, field, PropertyOptions().setArrayOrdered(true),
                        real(original.getArrayItem(HDR, field, i)?.value), null)
                }
            } else {
                clean.setProperty(HDR, field, real(property.value))
            }
        }
        val hdr = original.getPropertyString(HDR, "BaseRenditionIsHDR")
        if (hdr != null) {
            if (hdr.lowercase() !in setOf("true", "false", "0", "1")) unsupportedMultiImage()
            clean.setProperty(HDR, "BaseRenditionIsHDR", hdr)
        }
        return clean
    }

    private fun item(index: Int, field: String): String? = original.getStructField(CONTAINER, itemPath(index), ITEM, field)?.value

    companion object {
        fun read(bytes: ByteArray): UltraHdrXmp = UltraHdrXmp(parseXmp(bytes))
    }
}

internal fun checkIsoGainMap(primary: ByteArray, gainMap: ByteArray) {
    if (primary.size != 4 || gainMap.size < 5 || primary.any { it != 0.toByte() } ||
        (0..3).any { gainMap[it] != 0.toByte() }) unsupportedMultiImage()
    val flags = gainMap[4].toInt() and 255
    val channels = if (flags and 1 == 0) 1 else 3
    val commonDenominator = flags and 8 != 0
    val expectedSize = if (commonDenominator) 5 + 12 + channels * 20 else 5 + 16 + channels * 40
    if (flags and 0xf0 != 0 || gainMap.size != expectedSize) unsupportedMultiImage()
    val data = ByteBuffer.wrap(gainMap)
    if (commonDenominator) {
        if (data.getInt(5) == 0) unsupportedMultiImage()
    } else {
        for (at in 9 until expectedSize step 8) if (data.getInt(at) == 0) unsupportedMultiImage()
    }
}

private fun itemPath(index: Int): String =
    XMPPathFactory.composeArrayItemPath("Directory", index) + XMPPathFactory.composeStructFieldPath(CONTAINER, "Item")

private fun real(value: String?): String {
    if (value == null || value.length > 64 || !REAL.matches(value) || value.toDoubleOrNull()?.isFinite() != true) {
        unsupportedMultiImage()
    }
    return value
}

private inline fun <T> hdrXmp(read: () -> T): T = try {
    read()
} catch (_: XMPException) {
    unsupportedMultiImage()
}

private const val HDR = "http://ns.adobe.com/hdr-gain-map/1.0/"
private const val CONTAINER = "http://ns.google.com/photos/1.0/container/"
private const val ITEM = "http://ns.google.com/photos/1.0/container/item/"
private const val XMP_NOTE = "http://ns.adobe.com/xmp/note/"
private val HDR_CHANNEL_FIELDS = setOf("GainMapMin", "GainMapMax", "Gamma", "OffsetSDR", "OffsetHDR")
private val HDR_REAL_FIELDS = HDR_CHANNEL_FIELDS + setOf("HDRCapacityMin", "HDRCapacityMax")
private val REAL = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?")
