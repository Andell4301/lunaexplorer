package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.zip.DeflaterOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdRegionTest {
    @Test fun `reads a full resolution tile near the end of a large file with bounded input`() {
        val width = 25_000
        val height = 20_000
        val prefix = header(width, height, compression = 0)
        val plane = width.toLong() * height
        val size = prefix.size + plane * 3
        val channel = object : ReadOnlyChannel(size) {
            override fun byteAt(offset: Long): Byte {
                if (offset < prefix.size) return prefix[offset.toInt()]
                val pixel = offset - prefix.size
                val x = (pixel % width).toInt()
                val y = (pixel / width % height).toInt()
                return (when (pixel / plane) {
                    0L -> x
                    1L -> y
                    else -> x + y
                } and 255).toByte()
            }
        }
        val document = PsdDocument.read(channel)
        val left = 24_996
        val top = 19_997
        val image = document.renderRegion(left, top, 4, 3)!!
        assertEquals(4, image.width)
        assertEquals(3, image.height)
        assertArrayEquals(IntArray(12) { i ->
            val x = left + i % 4
            val y = top + i / 4
            (0xff shl 24) or ((x and 255) shl 16) or ((y and 255) shl 8) or ((x + y) and 255)
        }, image.argb)
        assertTrue(channel.loaded < 32_768)
        assertTrue(channel.isOpen)
    }

    @Test fun `rle and zip regions select pixel coordinates inside their rows`() {
        val width = 6
        val height = 4
        val raw = ByteArray(width * height * 3) { index -> (index * 3).toByte() }
        val rle = data {
            repeat(3 * height) { writeShort(width + 1) }
            repeat(3 * height) { row ->
                writeByte(width - 1)
                write(raw, row * width, width)
            }
        }
        val zip = ByteArrayOutputStream().apply { DeflaterOutputStream(this).use { it.write(raw) } }.toByteArray()
        for ((compression, pixels) in listOf(0 to raw, 1 to rle, 2 to zip)) {
            val document = PsdDocument.read(header(width, height, compression) + pixels)
            val image = document.renderRegion(left = 1, top = 1, width = 5, height = 3, sampling = 2)!!
            assertEquals(3, image.width)
            assertEquals(2, image.height)
            assertArrayEquals(IntArray(6) { i ->
                val source = (1 + 2 * (i / 3)) * width + 1 + 2 * (i % 3)
                (0xff shl 24) or ((raw[source].toInt() and 255) shl 16) or
                    ((raw[width * height + source].toInt() and 255) shl 8) or (raw[2 * width * height + source].toInt() and 255)
            }, image.argb)
        }
    }

    @Test fun `cached zip prediction preserves exact pixels without rereading the source`() {
        val width = 1024
        val height = 64
        val raw = Random(42).nextBytes(width * height * 3)
        val predicted = ByteArray(raw.size) { index ->
            if (index % width == 0) raw[index] else (raw[index] - raw[index - 1]).toByte()
        }
        val zip = ByteArrayOutputStream().apply { DeflaterOutputStream(this).use { it.write(predicted) } }.toByteArray()
        val encoded = header(width, height, compression = 3) + zip
        val channel = object : ReadOnlyChannel(encoded.size.toLong()) {
            override fun byteAt(offset: Long): Byte = encoded[offset.toInt()]
        }
        val document = PsdDocument.read(channel)
        val expected = document.renderRegion(75, 24, 9, 8)!!
        val file = Files.createTempFile("luna-psd-cache-", ".raw")
        try {
            Files.newByteChannel(file, READ, WRITE).use { scratch ->
                assertTrue(document.prepareCompositeCache(scratch))
                val before = channel.loaded
                val actual = document.renderRegion(75, 24, 9, 8)!!
                assertArrayEquals(expected.argb, actual.argb)
                assertEquals(before, channel.loaded)
                assertTrue(scratch.isOpen)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun header(width: Int, height: Int, compression: Int): ByteArray = data {
        writeBytes("8BPS")
        writeShort(1)
        write(ByteArray(6))
        writeShort(3)
        writeInt(height)
        writeInt(width)
        writeShort(8)
        writeShort(3)
        repeat(3) { writeInt(0) }
        writeShort(compression)
    }

    private fun data(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().run {
        DataOutputStream(this).use { it.write() }
        toByteArray()
    }

    private abstract class ReadOnlyChannel(private val length: Long) : SeekableByteChannel {
        private var open = true
        private var offset = 0L
        var loaded = 0L
            private set
        abstract fun byteAt(offset: Long): Byte
        override fun size(): Long = length
        override fun position(): Long = offset
        override fun position(newPosition: Long): SeekableByteChannel = apply { offset = newPosition }
        override fun isOpen(): Boolean = open
        override fun close() { open = false }
        override fun read(dst: ByteBuffer): Int {
            if (offset >= length) return -1
            val count = minOf(dst.remaining().toLong(), length - offset).toInt()
            repeat(count) { dst.put(byteAt(offset++)) }
            loaded += count
            return count
        }
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
    }
}
