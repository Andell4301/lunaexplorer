package com.lunaexplorer.core

import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.concurrent.CancellationException

class AudioConversionTest {
    @Test fun `unsigned eight bit WAV switches to signed samples and back`() {
        val wav = wave(byteArrayOf(0, -128, -1), 8, 1)
        val aiff = convert(wav, AudioConversionFormat.WAV, AudioConversionFormat.AIFF)
        assertEquals(AudioConversionInfo(44_100, 1, 8, 3), info(aiff, AudioConversionFormat.AIFF))
        assertArrayEquals(byteArrayOf(-128, 0, 127), aiff.copyOfRange(54, 57))
        assertEquals(0.toByte(), aiff.last())

        val roundTrip = convert(aiff, AudioConversionFormat.AIFF, AudioConversionFormat.WAV)
        assertEquals(AudioConversionInfo(44_100, 1, 8, 3), info(roundTrip, AudioConversionFormat.WAV))
        assertArrayEquals(byteArrayOf(0, -128, -1), roundTrip.copyOfRange(44, 47))
    }

    @Test fun `AIFF-C little endian stereo transfers sample order to AU and WAV`() {
        val aifc = form("FORM", "AIFC", BIG_ENDIAN, listOf(
            "COMM" to fields(24) {
                putShort(2)
                putInt(1)
                putShort(24)
                putShort(0x400e)
                putLong(0xbb80000000000000UL.toLong())
                put("sowt".encodeToByteArray())
                putShort(0)
            },
            "SSND" to fields(17) {
                putInt(3)
                putInt(0)
                put(byteArrayOf(0, 0, 0, 1, 2, 3, 4, 5, 6))
            },
        ))
        val au = convert(aifc, AudioConversionFormat.AIFF, AudioConversionFormat.AU)
        assertEquals(AudioConversionInfo(48_000, 2, 24, 1), info(au, AudioConversionFormat.AU))
        assertArrayEquals(byteArrayOf(3, 2, 1, 6, 5, 4), au.copyOfRange(24, 30))

        val wav = convert(au, AudioConversionFormat.AU, AudioConversionFormat.WAV)
        assertEquals(AudioConversionInfo(48_000, 2, 24, 1), info(wav, AudioConversionFormat.WAV))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), wav.takeLast(6).toByteArray())
    }

    @Test fun `AU until end audio preserves signed 32 bit samples and validates partial frames`() {
        val header = fields(24) {
            put(".snd".encodeToByteArray())
            putInt(24)
            putInt(-1)
            putInt(5)
            putInt(8_000)
            putInt(1)
        }
        val au = header + byteArrayOf(-128, 0, 0, 7)
        val wav = convert(au, AudioConversionFormat.AU, AudioConversionFormat.WAV)
        assertEquals(AudioConversionInfo(8_000, 1, 32, 1), info(wav, AudioConversionFormat.WAV))
        assertArrayEquals(byteArrayOf(7, 0, 0, -128), wav.takeLast(4).toByteArray())
        assertThrows(IOException::class.java) { info(au.copyOf(au.size - 1), AudioConversionFormat.AU) }
    }

    @Test fun `rejects encoded audio and truncated chunks before writing`() {
        val wav = wave(byteArrayOf(1, 2, 3, 4), 16, 1, format = 3)
        val valid = wave(byteArrayOf(1, 2, 3, 4), 16, 1)
        for (bad in listOf(wav, valid.copyOf(valid.size - 1))) {
            val output = ByteArrayOutputStream()
            SeekableInMemoryByteChannel(bad).use {
                assertThrows(IOException::class.java) { convertAudio(it, AudioConversionFormat.WAV, AudioConversionFormat.AIFF, output) }
            }
            assertEquals(0, output.size())
        }
    }

    @Test fun `conversion checks cancellation while streaming sample blocks`() {
        val wav = wave(ByteArray(600_000), 8, 1)
        val output = ByteArrayOutputStream()
        SeekableInMemoryByteChannel(wav).use {
            assertThrows(CancellationException::class.java) {
                convertAudio(it, AudioConversionFormat.WAV, AudioConversionFormat.AIFF, output) {
                    if (output.size() > 100_000) throw CancellationException()
                }
            }
        }
        assertEquals(true, output.size() in 100_001 until wav.size)
    }

    private fun info(bytes: ByteArray, format: AudioConversionFormat): AudioConversionInfo =
        SeekableInMemoryByteChannel(bytes).use { readAudioConversionInfo(it, format) }

    private fun convert(bytes: ByteArray, from: AudioConversionFormat, to: AudioConversionFormat): ByteArray {
        val output = ByteArrayOutputStream()
        SeekableInMemoryByteChannel(bytes).use { convertAudio(it, from, to, output) }
        return output.toByteArray()
    }

    private fun wave(samples: ByteArray, bits: Int, channels: Int, format: Int = 1): ByteArray {
        val frameBytes = bits / 8 * channels
        val properties = fields(16, LITTLE_ENDIAN) {
            putShort(format.toShort())
            putShort(channels.toShort())
            putInt(44_100)
            putInt(44_100 * frameBytes)
            putShort(frameBytes.toShort())
            putShort(bits.toShort())
        }
        return form("RIFF", "WAVE", LITTLE_ENDIAN, listOf("fmt " to properties, "JUNK" to byteArrayOf(0), "data" to samples))
    }

    private fun form(
        magic: String, kind: String, order: java.nio.ByteOrder, chunks: List<Pair<String, ByteArray>>,
    ): ByteArray {
        val size = 4 + chunks.sumOf { (_, data) -> 8 + data.size + data.size % 2 }
        return fields(8 + size, order) {
            put(magic.encodeToByteArray())
            putInt(size)
            put(kind.encodeToByteArray())
            for ((id, data) in chunks) {
                put(id.encodeToByteArray())
                putInt(data.size)
                put(data)
                if (data.size % 2 != 0) put(0)
            }
        }
    }

    private fun fields(size: Int, order: java.nio.ByteOrder = BIG_ENDIAN, write: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(order).apply(write).array()
}
