package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageConversionCodecTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `lossless PNG reduction preserves 16 bit samples and non image chunks`() {
        val width = 32
        val height = 32
        val scanlines = ByteArray(height * (1 + width * 8)) { (it % 7).toByte() }
        repeat(height) { scanlines[it * (1 + width * 8)] = 0 }
        val original = sixteenBitPng(width, height, scanlines)
        val source = openImageConversion(original)
        assertEquals(Size(width, height), source.size)
        val reduced = source.write(ImageConversionPlan(ImageConversionFormat.PNG, width, height))
        assertTrue(reduced.size < original.size)
        val originalChunks = pngChunks(original)
        val reducedChunks = pngChunks(reduced)
        originalChunks.filterKeys { it != "IDAT" }.forEach { (type, bytes) ->
            assertArrayEquals(bytes, reducedChunks[type])
        }
        val imageData = reducedChunks.getValue("IDAT")
        assertArrayEquals(scanlines, InflaterInputStream(imageData.inputStream()).use { it.readBytes() })
    }

    @Test fun `PNG color reduction preserves dimensions and transparency with lower color precision`() {
        val width = 128
        val height = 64
        val original = png(width, height) { x, y ->
            if (x == 0) Color.TRANSPARENT else Color.rgb((x * 3) % 256, (y * 5) % 256, (x * y * 13) % 256)
        }
        val reduced = openImageConversion(original).write(ImageConversionPlan(ImageConversionFormat.PNG, width, height, 1))
        val bitmap = decode(reduced)
        try {
            assertEquals(width, bitmap.width)
            assertEquals(height, bitmap.height)
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 10))
            val colors = (1 until width).flatMap { x -> (0 until height).map { y -> bitmap.getPixel(x, y) } }.toSet()
            assertTrue(colors.size in 2..8)
            assertTrue(reduced.size < original.size)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun `PNG resize uses each requested dimension and retains transparency`() {
        val original = png(10, 8) { x, _ -> if (x < 5) Color.TRANSPARENT else Color.RED }
        val resized = openImageConversion(original).write(ImageConversionPlan(ImageConversionFormat.PNG, 6, 9))
        val bitmap = decode(resized)
        try {
            assertEquals(6, bitmap.width)
            assertEquals(9, bitmap.height)
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 0))
            assertEquals(Color.RED, bitmap.getPixel(5, 8))
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun `JPEG orientation is applied to dimensions and pixels when converting to PNG`() {
        val file = files.newFile("rotated.jpg")
        val original = Bitmap.createBitmap(20, 12, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until original.height) for (x in 0 until original.width) {
                original.setPixel(x, y, if (x < original.width / 2) Color.RED else Color.BLUE)
            }
            file.outputStream().use { assertTrue(original.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
        } finally {
            original.recycle()
        }
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val source = openImageConversion(file)
        assertEquals(Size(12, 20), source.size)
        val bitmap = decode(source.write(ImageConversionPlan(ImageConversionFormat.PNG, 12, 20)))
        try {
            assertEquals(12, bitmap.width)
            assertEquals(20, bitmap.height)
            val upper = bitmap.getPixel(6, 3)
            val lower = bitmap.getPixel(6, 16)
            assertTrue(Color.red(upper) > 180 && Color.blue(upper) < 60)
            assertTrue(Color.blue(lower) > 180 && Color.red(lower) < 60)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun `WebP lossless retains opaque and transparent PNG pixels`() {
        val original = png(4, 4) { x, y ->
            when ((x + y) % 4) {
                0 -> Color.TRANSPARENT
                1 -> Color.MAGENTA
                2 -> 0x8000ff00.toInt()
                else -> Color.BLUE
            }
        }
        val converted = openImageConversion(original).write(ImageConversionPlan(ImageConversionFormat.WEBP_LOSSLESS, 4, 4))
        val png = decode(original)
        val webp = decode(converted)
        try {
            for (y in 0 until 4) for (x in 0 until 4) assertEquals(png.getPixel(x, y), webp.getPixel(x, y))
        } finally {
            png.recycle()
            webp.recycle()
        }
    }

    @Test fun `opaque formats flatten transparent pixels onto white`() {
        val source = openImageConversion(png(8, 8) { _, _ -> Color.TRANSPARENT })
        for (format in listOf(ImageConversionFormat.JPEG, ImageConversionFormat.BMP)) {
            val bitmap = decode(source.write(ImageConversionPlan(format, 8, 8, 100.takeIf { format.adjustableQuality })))
            try {
                assertEquals(Color.WHITE, bitmap.getPixel(4, 4))
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test fun `TIFF writes exact RGB and alpha samples`() {
        val source = openImageConversion(png(2, 1) { x, _ -> if (x == 0) Color.RED else 0x8000ff00.toInt() })
        val tiff = ByteBuffer.wrap(source.write(ImageConversionPlan(ImageConversionFormat.TIFF, 2, 1)))
        assertEquals(0x4d4d, tiff.short.toInt())
        assertEquals(42, tiff.short.toInt())
        val directory = tiff.int
        tiff.position(directory)
        val count = tiff.short.toInt()
        val tags = buildMap {
            repeat(count) {
                val tag = tiff.short.toInt()
                val type = tiff.short.toInt()
                val values = tiff.int
                val value = tiff.int
                put(tag, if (type == 3 && values == 1) value ushr 16 else value)
            }
        }
        assertEquals(2, tags[256])
        assertEquals(1, tags[257])
        assertEquals(1, tags[259])
        assertEquals(4, tags[277])
        assertEquals(2, tags[338])
        tiff.position(tags.getValue(273))
        assertArrayEquals(byteArrayOf(-1, 0, 0, -1, 0, -1, 0, -128), ByteArray(8).also(tiff::get))
    }

    @Test fun `conversion rejects animation before saving`() {
        val animated = "47494638396101000100800000000000ffffff" +
            "2c0000000001000100000202440100" + "2c0000000001000100000202440100" + "3b"
        assertThrows(IOException::class.java) {
            openImageConversion(ByteArray(animated.length / 2) { animated.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }
    }

    @Test fun `lossless reduction rejects inflated samples beyond the dimensions`() {
        val invalid = sixteenBitPng(1, 1, ByteArray(10))
        assertThrows(IOException::class.java) {
            reducePngLosslessly(invalid::inputStream, ByteArrayOutputStream()) {}
        }
    }

    private fun ImageConversionSource.write(plan: ImageConversionPlan): ByteArray =
        ByteArrayOutputStream().apply { encode(plan, this) {} }.toByteArray()

    private fun png(width: Int, height: Int, at: (Int, Int) -> Int): ByteArray {
        val pixels = IntArray(width * height) { at(it % width, it / width) }
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().apply { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun decode(bytes: ByteArray): Bitmap =
        requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))

    private fun sixteenBitPng(width: Int, height: Int, samples: ByteArray): ByteArray {
        val pixels = ByteArrayOutputStream().apply {
            val deflater = Deflater(Deflater.NO_COMPRESSION)
            try { DeflaterOutputStream(this, deflater).apply { write(samples); finish() } }
            finally { deflater.end() }
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            val png = DataOutputStream(this)
            png.writeLong(0x89504e470d0a1a0aUL.toLong())
            val header = ByteBuffer.allocate(13).putInt(width).putInt(height).put(16).put(6).array()
            png.chunk("IHDR", header)
            png.chunk("tEXt", byteArrayOf(65, 0, 66))
            png.chunk("IDAT", pixels.copyOfRange(0, 5))
            png.chunk("IDAT", pixels.copyOfRange(5, pixels.size))
            png.chunk("tIME", byteArrayOf(7, -23, 1, 1, 0, 0, 0))
            png.chunk("IEND", byteArrayOf())
        }.toByteArray()
    }

    private fun DataOutputStream.chunk(type: String, bytes: ByteArray) {
        val name = type.encodeToByteArray()
        writeInt(bytes.size)
        write(name)
        write(bytes)
        writeInt(CRC32().apply { update(name); update(bytes) }.value.toInt())
    }

    private fun pngChunks(png: ByteArray): Map<String, ByteArray> {
        val input = DataInputStream(png.inputStream())
        input.readLong()
        return buildMap {
            while (true) {
                val len = input.readInt()
                val type = ByteArray(4).also(input::readFully).decodeToString()
                val bytes = ByteArray(len).also(input::readFully)
                input.readInt()
                put(type, get(type)?.plus(bytes) ?: bytes)
                if (type == "IEND") break
            }
        }
    }
}
