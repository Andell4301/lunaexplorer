package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer

internal val IPTC_FIELDS = mapOf(
    PhotoMetadataField.TITLE to 5,
    PhotoMetadataField.KEYWORDS to 25,
    PhotoMetadataField.DATE_TAKEN to 55,
    PhotoMetadataField.CREATOR to 80,
    PhotoMetadataField.COPYRIGHT to 116,
    PhotoMetadataField.DESCRIPTION to 120,
)

internal fun readPhotoIptc(bytes: ByteArray): Map<PhotoMetadataField, String> = try {
    val entries = resources(bytes).filter { it.id == IPTC }.flatMap { datasets(bytes, it) }
    val utf8 = entries.any { it.record == 1 && it.id == 90 &&
        bytes.copyOfRange(it.dataStart, it.end).contentEquals(byteArrayOf(27, 37, 71)) }
    val encoding = if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1
    IPTC_FIELDS.mapNotNull { (field, id) ->
        val items = entries.filter { it.record == 2 && it.id == id }
        if (items.isEmpty()) null else field to items.joinToString(", ") { item ->
            String(bytes, item.dataStart, item.end - item.dataStart, encoding)
        }
    }.toMap()
} catch (_: IOException) { emptyMap() }

internal fun editPhotoIptc(bytes: ByteArray, changes: PhotoMetadataChanges): ByteArray? {
    val removal = changes.fields.keys.mapNotNullTo(mutableSetOf()) { IPTC_FIELDS[it] }
    if (PhotoMetadataField.DATE_TAKEN in changes.fields) removal.add(60)
    if (changes.clearLocation) removal.addAll(listOf(26, 27, 90, 92, 95, 100, 101))
    val resources = resources(bytes)
    val output = ByteArrayOutputStream()
    val data = DataOutputStream(output)
    output.write(PHOTOSHOP_IRB)
    for (resource in resources) {
        if (resource.id == IPTC_DIGEST) continue
        if (resource.id != IPTC) {
            output.write(bytes, resource.start, resource.end - resource.start)
            continue
        }
        val kept = datasets(bytes, resource).filterNot { it.record == 2 && it.id in removal }
        if (kept.isEmpty()) continue
        val size = kept.sumOf { it.end - it.start }
        output.write(bytes, resource.start, resource.dataStart - resource.start - 4)
        data.writeInt(size)
        for (item in kept) output.write(bytes, item.start, item.end - item.start)
        if (size and 1 != 0) output.write(0)
    }
    return output.toByteArray().takeIf { it.size > PHOTOSHOP_IRB.size }
}

private data class Resource(val id: Int, val start: Int, val dataStart: Int, val dataEnd: Int, val end: Int)
private data class Dataset(val record: Int, val id: Int, val start: Int, val dataStart: Int, val end: Int)

private fun resources(body: ByteArray): List<Resource> = buildList {
    val input = ByteBuffer.wrap(body)
    var at = PHOTOSHOP_IRB.size
    while (at < body.size) {
        if (body.size - at < 12 || input.getInt(at) != 0x3842494d) invalidIptc()
        val id = input.getShort(at + 4).toInt() and 65535
        val name = (body[at + 6].toInt() and 255) + 1
        val lengthAt = at + 6 + name + (name and 1)
        if (lengthAt > body.size - 4) invalidIptc()
        val length = input.getInt(lengthAt)
        val start = lengthAt + 4
        if (length < 0 || length.toLong() + (length and 1) > body.size - start) invalidIptc()
        val end = start + length + (length and 1)
        add(Resource(id, at, start, start + length, end))
        at = end
    }
}

private fun datasets(body: ByteArray, resource: Resource): List<Dataset> = buildList {
    val input = ByteBuffer.wrap(body)
    var at = resource.dataStart
    while (at < resource.dataEnd) {
        if (resource.dataEnd - at < 5 || body[at] != 0x1c.toByte()) invalidIptc()
        val start = at
        val record = body[at + 1].toInt() and 255
        val id = body[at + 2].toInt() and 255
        var length = input.getShort(at + 3).toInt() and 65535
        at += 5
        if (length >= 32768) {
            val bytes = length and 32767
            if (bytes !in 1..4 || bytes > resource.dataEnd - at) invalidIptc()
            length = 0
            repeat(bytes) { length = (length shl 8) or (body[at++].toInt() and 255) }
        }
        if (length < 0 || length > resource.dataEnd - at) invalidIptc()
        add(Dataset(record, id, start, at, at + length))
        at += length
    }
}

private fun invalidIptc(): Nothing = throw IOException("IPTC is damaged. Clear IPTC before editing these fields")

private const val IPTC = 0x0404
private const val IPTC_DIGEST = 0x0425
private val PHOTOSHOP_IRB = "Photoshop 3.0\u0000".encodeToByteArray()
