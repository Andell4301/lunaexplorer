package com.lunaexplorer.app.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoPngTest {
    @Test fun `streamed PNG chunks preserve rows and alpha across strips`() {
        val width = 1024
        val height = 5000
        var next = 0
        var strips = 0
        val output = ByteArrayOutputStream()
        writePhotoPng(width, height, output, readRows = { first, count ->
            assertEquals(next, first)
            next += count
            strips++
            IntArray(width * count) { pixel((first + it / width) % 256, it % width) }
        }, checkCancelled = {})
        assertEquals(height, next)
        check(strips > 1)

        val input = DataInputStream(ByteArrayInputStream(output.toByteArray()))
        assertEquals(0x89504e470d0a1a0aUL.toLong(), input.readLong())
        val compressed = ByteArrayOutputStream()
        var idat = 0
        while (true) {
            val length = input.readInt()
            val type = ByteArray(4).also(input::readFully)
            val data = ByteArray(length).also(input::readFully)
            val crc = CRC32().apply { update(type); update(data) }
            assertEquals(crc.value.toInt(), input.readInt())
            when (type.decodeToString()) {
                "IHDR" -> {
                    val header = DataInputStream(data.inputStream())
                    assertEquals(width, header.readInt())
                    assertEquals(height, header.readInt())
                    assertEquals(8, header.readUnsignedByte())
                    assertEquals(6, header.readUnsignedByte())
                }
                "IDAT" -> { idat++; compressed.write(data) }
                "IEND" -> break
            }
        }
        check(idat > 1)
        val decoded = DataInputStream(InflaterInputStream(compressed.toByteArray().inputStream()))
        val row = ByteArray(width * 4)
        repeat(height) { y ->
            val filter = decoded.readUnsignedByte()
            decoded.readFully(row)
            if (filter == 1) for (i in 4 until row.size) row[i] = (row[i] + row[i - 4]).toByte()
            else assertEquals(0, filter)
            repeat(width) { x ->
                val offset = x * 4
                val argb = ((row[offset + 3].toInt() and 255) shl 24) or ((row[offset].toInt() and 255) shl 16) or
                    ((row[offset + 1].toInt() and 255) shl 8) or (row[offset + 2].toInt() and 255)
                if (x == 0 || x == width - 1) assertEquals(pixel(y % 256, x), argb)
            }
        }
        assertEquals(-1, decoded.read())
    }

    private fun pixel(row: Int, x: Int): Int {
        val rgb = (x * 0x45d9f3b + row * 0x114b3) xor ((x + row) * 0x5bd1e995)
        return ((255 - row) shl 24) or (rgb and 0x00ffffff)
    }
}
