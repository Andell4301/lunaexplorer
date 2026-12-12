package com.lunaexplorer.app.ui

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

internal data class ConversionPngHeader(
    val width: Int,
    val height: Int,
    val depth: Int,
    val color: Int,
    val interlace: Int,
) {
    val channels: Int get() = when (color) {
        0, 3 -> 1
        2 -> 3
        4 -> 2
        else -> 4
    }
    fun rawBytes(): Long {
        fun pass(x: Int, y: Int, dx: Int, dy: Int): Long {
            if (width <= x || height <= y) return 0
            val across = (width - x + dx - 1) / dx
            val rows = (height - y + dy - 1) / dy
            return rows * (1 + (across.toLong() * depth * channels + 7) / 8)
        }
        return if (interlace == 0) pass(0, 0, 1, 1) else
            pass(0, 0, 8, 8) + pass(4, 0, 8, 8) + pass(0, 4, 4, 8) + pass(2, 0, 4, 4) +
                pass(0, 2, 2, 4) + pass(1, 0, 2, 2) + pass(0, 1, 1, 2)
    }
}

internal fun inspectConversionPng(source: InputStream, checkCancelled: () -> Unit): ConversionPngHeader {
    val input = DataInputStream(source)
    val header = input.readConversionPngHeader()
    while (true) {
        checkCancelled()
        val chunk = input.readConversionChunk()
        when (chunk.type) {
            PNG_ANIMATION -> throw IOException("Animated images are unsupported")
            PNG_DATA -> return header
            PNG_END, PNG_HEADER -> invalidConversionPng()
            else -> input.skipConversionBytes(chunk.length.toLong() + 4, checkCancelled)
        }
    }
}

internal fun reducePngLosslessly(open: () -> InputStream, output: OutputStream, checkCancelled: () -> Unit) {
    val count = object : OutputStream() {
        var size = 0L
        override fun write(value: Int) { size++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { size += length }
    }
    val original = open().use { recompressPng(DataInputStream(it), null, DataOutputStream(count), checkCancelled) }
    if (count.size < original) {
        val png = DataOutputStream(output)
        open().use { recompressPng(DataInputStream(it), png, png, checkCancelled) }
    } else {
        open().use { it.copyConversionBytes(output, checkCancelled) }
    }
}

private fun recompressPng(input: DataInputStream, output: DataOutputStream?, data: DataOutputStream,
    checkCancelled: () -> Unit): Long {
    val header = input.readConversionPngHeader(output)
    val buffer = ByteArray(64 * 1024)
    var chunk = input.readConversionChunk()
    while (chunk.type != PNG_DATA) {
        checkCancelled()
        if (chunk.type in setOf(PNG_HEADER, PNG_ANIMATION, PNG_END)) invalidConversionPng()
        input.copyConversionChunk(chunk, output, buffer, checkCancelled)
        chunk = input.readConversionChunk()
    }
    val idat = ConversionPngIdat(input, chunk, checkCancelled)
    val inflater = Inflater()
    val deflater = Deflater(Deflater.BEST_COMPRESSION)
    val chunks = PngChunks(data)
    try {
        val raw = InflaterInputStream(idat, inflater, buffer.size)
        val compressed = DeflaterOutputStream(chunks, deflater, buffer.size)
        val expected = header.rawBytes()
        var length = 0L
        while (true) {
            checkCancelled()
            val read = raw.read(buffer)
            if (read < 0) break
            length += read
            if (length > expected) invalidConversionPng()
            compressed.write(buffer, 0, read)
        }
        if (length != expected || !inflater.finished() || inflater.remaining != 0 || idat.read() != -1) {
            invalidConversionPng()
        }
        compressed.finish()
        chunks.flush()
    } finally {
        inflater.end()
        deflater.end()
    }
    chunk = requireNotNull(idat.next)
    while (true) {
        checkCancelled()
        if (chunk.type in setOf(PNG_HEADER, PNG_ANIMATION, PNG_DATA)) invalidConversionPng()
        if (chunk.type == PNG_END && chunk.length != 0) invalidConversionPng()
        input.copyConversionChunk(chunk, output, buffer, checkCancelled)
        if (chunk.type == PNG_END) break
        chunk = input.readConversionChunk()
    }
    if (output != null) input.copyConversionBytes(output, checkCancelled)
    return idat.framedBytes
}

private class ConversionPngIdat(
    private val input: DataInputStream,
    first: PngConversionChunk,
    private val checkCancelled: () -> Unit,
) : InputStream() {
    private var remaining = first.length
    private val crc = CRC32().apply { update(PNG_DATA_BYTES) }
    var framedBytes = first.length + 12L
        private set
    var next: PngConversionChunk? = null
        private set

    private fun dataAvailable(): Boolean {
        if (next != null) return false
        while (remaining == 0) {
            checkCancelled()
            if (input.readInt() != crc.value.toInt()) invalidConversionPng()
            val following = input.readConversionChunk()
            if (following.type != PNG_DATA) {
                next = following
                return false
            }
            remaining = following.length
            framedBytes += remaining + 12L
            crc.reset()
            crc.update(PNG_DATA_BYTES)
        }
        return true
    }

    override fun read(): Int {
        if (!dataAvailable()) return -1
        val value = input.readUnsignedByte()
        crc.update(value)
        remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!dataAvailable()) return -1
        val count = minOf(remaining, length)
        input.readFully(buffer, offset, count)
        crc.update(buffer, offset, count)
        remaining -= count
        return count
    }
}

private data class PngConversionChunk(val length: Int, val type: Int)

private fun DataInputStream.readConversionPngHeader(output: DataOutputStream? = null): ConversionPngHeader {
    if (readLong() != PNG_SIGNATURE_BITS) invalidConversionPng()
    output?.writeLong(PNG_SIGNATURE_BITS)
    val chunk = readConversionChunk()
    if (chunk.length != 13 || chunk.type != PNG_HEADER) invalidConversionPng()
    val bytes = ByteArray(chunk.length)
    readFully(bytes)
    val crc = readInt()
    val header = DataInputStream(bytes.inputStream()).use {
        val width = it.readInt()
        val height = it.readInt()
        val depth = it.readUnsignedByte()
        val color = it.readUnsignedByte()
        val compression = it.readUnsignedByte()
        val filter = it.readUnsignedByte()
        val interlace = it.readUnsignedByte()
        val depths = when (color) {
            0 -> setOf(1, 2, 4, 8, 16)
            3 -> setOf(1, 2, 4, 8)
            2, 4, 6 -> setOf(8, 16)
            else -> emptySet()
        }
        if (!validImageConversionSize(width, height) || depth !in depths ||
            compression != 0 || filter != 0 || interlace !in 0..1) invalidConversionPng()
        ConversionPngHeader(width, height, depth, color, interlace)
    }
    if (CRC32().apply { update(PNG_HEADER_BYTES); update(bytes) }.value.toInt() != crc) invalidConversionPng()
    output?.apply { writeInt(chunk.length); writeInt(PNG_HEADER); write(bytes); writeInt(crc) }
    return header
}

private fun DataInputStream.copyConversionChunk(
    chunk: PngConversionChunk, output: DataOutputStream?, buffer: ByteArray, checkCancelled: () -> Unit,
) {
    val crc = CRC32().apply {
        for (shift in 24 downTo 0 step 8) update(chunk.type ushr shift)
    }
    output?.apply { writeInt(chunk.length); writeInt(chunk.type) }
    var remaining = chunk.length
    while (remaining > 0) {
        checkCancelled()
        val count = minOf(remaining, buffer.size)
        readFully(buffer, 0, count)
        crc.update(buffer, 0, count)
        output?.write(buffer, 0, count)
        remaining -= count
    }
    val expected = readInt()
    if (expected != crc.value.toInt()) invalidConversionPng()
    output?.writeInt(expected)
}

private fun DataInputStream.readConversionChunk(): PngConversionChunk {
    val length = readInt()
    if (length < 0) invalidConversionPng()
    return PngConversionChunk(length, readInt())
}

internal fun InputStream.skipConversionBytes(length: Long, checkCancelled: () -> Unit) {
    var remaining = length
    while (remaining > 0) {
        checkCancelled()
        val count = skip(remaining)
        if (count == 0L) {
            if (read() < 0) throw IOException("The image is incomplete")
            remaining--
        } else remaining -= count
    }
}

private fun InputStream.copyConversionBytes(output: OutputStream, checkCancelled: () -> Unit) {
    val buffer = ByteArray(64 * 1024)
    while (true) {
        checkCancelled()
        val count = read(buffer)
        if (count < 0) return
        output.write(buffer, 0, count)
    }
}

private fun invalidConversionPng(): Nothing = throw IOException("Invalid PNG data")

private val PNG_SIGNATURE_BITS = 0x89504e470d0a1a0aUL.toLong()
private const val PNG_HEADER = 0x49484452
private const val PNG_ANIMATION = 0x6163544c
private const val PNG_DATA = 0x49444154
private const val PNG_END = 0x49454e44
private val PNG_HEADER_BYTES = "IHDR".encodeToByteArray()
private val PNG_DATA_BYTES = "IDAT".encodeToByteArray()
