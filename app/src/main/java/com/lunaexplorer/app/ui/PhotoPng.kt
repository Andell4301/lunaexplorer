package com.lunaexplorer.app.ui

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

internal fun writePhotoPng(
    width: Int,
    height: Int,
    output: OutputStream,
    readRows: (firstRow: Int, count: Int) -> IntArray,
    checkCancelled: () -> Unit,
    stripPixelBudget: Int = 2 * 1024 * 1024,
) {
    require(width in 1..300_000 && height in 1..300_000 && stripPixelBudget > 0)
    val png = DataOutputStream(output)
    png.writeLong(0x89504e470d0a1a0aUL.toLong())
    val header = ByteArrayOutputStream(13)
    DataOutputStream(header).apply {
        writeInt(width)
        writeInt(height)
        writeByte(8)
        writeByte(6)
        writeByte(0)
        writeByte(0)
        writeByte(0)
    }
    png.chunk(IHDR, header.toByteArray(), 13)
    png.chunk(SRGB, byteArrayOf(0), 1)
    val chunks = PngChunks(png)
    val deflater = Deflater(Deflater.BEST_SPEED)
    try {
        val compressed = DeflaterOutputStream(chunks, deflater, 64 * 1024)
        val row = ByteArray(width * 4 + 1)
        row[0] = 1
        val stripHeight = maxOf(1, stripPixelBudget / width)
        for (first in 0 until height step stripHeight) {
            checkCancelled()
            val rows = minOf(stripHeight, height - first)
            val pixels = readRows(first, rows)
            require(pixels.size == width * rows)
            for (y in 0 until rows) {
                checkCancelled()
                var previous = 0
                var offset = 1
                for (x in 0 until width) {
                    val pixel = pixels[y * width + x]
                    row[offset++] = ((pixel ushr 16) - (previous ushr 16)).toByte()
                    row[offset++] = ((pixel ushr 8) - (previous ushr 8)).toByte()
                    row[offset++] = (pixel - previous).toByte()
                    row[offset++] = ((pixel ushr 24) - (previous ushr 24)).toByte()
                    previous = pixel
                }
                compressed.write(row)
            }
        }
        compressed.finish()
        chunks.flush()
    } finally {
        deflater.end()
    }
    checkCancelled()
    png.chunk(IEND, byteArrayOf(), 0)
}

private val IHDR = "IHDR".encodeToByteArray()
private val SRGB = "sRGB".encodeToByteArray()
private val IDAT = "IDAT".encodeToByteArray()
private val IEND = "IEND".encodeToByteArray()

private fun DataOutputStream.chunk(type: ByteArray, bytes: ByteArray, length: Int) {
    val crc = CRC32().apply {
        update(type)
        update(bytes, 0, length)
    }
    writeInt(length)
    write(type)
    write(bytes, 0, length)
    writeInt(crc.value.toInt())
}

internal class PngChunks(private val png: DataOutputStream) : OutputStream() {
    private val pending = ByteArray(64 * 1024)
    private var used = 0

    override fun write(value: Int) {
        if (used == pending.size) flush()
        pending[used++] = value.toByte()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var copied = 0
        while (copied < length) {
            if (used == pending.size) flush()
            val count = minOf(length - copied, pending.size - used)
            bytes.copyInto(pending, used, offset + copied, offset + copied + count)
            used += count
            copied += count
        }
    }

    override fun flush() {
        if (used == 0) return
        png.chunk(IDAT, pending, used)
        used = 0
    }
}
