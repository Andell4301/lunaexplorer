package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class IsoVideoMetadataTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `clean copy keeps audio and video samples and zeros unused media and nested tags`() {
        val input = movie()
        val actual = rewrite(input)
        assertEquals(input.size, actual.size)
        val media = 28
        assertArrayEquals(video, actual.copyOfRange(media, media + video.size))
        val audioStart = media + video.size + secret.size
        assertArrayEquals(audio, actual.copyOfRange(audioStart, audioStart + audio.size))
        assertArrayEquals(ByteArray(secret.size), actual.copyOfRange(media + video.size, audioStart))
        assertFalse(actual.decodeToString().contains(secret.decodeToString()))
        assertFalse(actual.decodeToString().contains("cdef"))
        val orientation = byteArrayOf(1, 0, 0, 0, 0, 1, 0, 0)
        val rotationStart = input.indexOfSequence(orientation)
        assertArrayEquals(orientation, actual.copyOfRange(rotationStart, rotationStart + orientation.size))
    }

    @Test fun `metadata tracks and fragmented files are refused before writing`() {
        for (input in listOf(movie(secondHandler = "meta"), movie() + atom("moof", ByteArray(0)))) {
            val output = ByteArrayOutputStream()
            assertThrows(IOException::class.java) { rewrite(input, output) }
            assertEquals(0, output.size())
        }
    }

    @Test fun `sample offsets into headers and external data references are refused`() {
        assertThrows(IOException::class.java) { rewrite(movie(offset = 10)) }
        assertThrows(IOException::class.java) { rewrite(movie(external = true)) }
    }

    @Test fun `unexpected data trailing a structural sample table prevents clean export`() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) { rewrite(movie(timingSuffix = secret), output) }
        assertEquals(0, output.size())
    }

    private fun rewrite(bytes: ByteArray, output: ByteArrayOutputStream = ByteArrayOutputStream()): ByteArray {
        val source = files.newFile().apply { writeBytes(bytes) }
        Files.newByteChannel(source.toPath()).use { IsoVideoMetadata.strip(it, output) }
        return output.toByteArray()
    }

    private fun movie(offset: Int = 28, secondHandler: String = "soun", external: Boolean = false,
        timingSuffix: ByteArray = ByteArray(0)): ByteArray =
        atom("ftyp", "isom\u0000\u0000\u0000\u0000isom".encodeToByteArray()) +
            atom("mdat", video + secret + audio) +
            atom("moov", atom("mvhd", datedHeader(100)) + atom("udta", atom("meta", secret)) +
                track("vide", offset, video.size, external, timingSuffix) +
                track(secondHandler, 28 + video.size + secret.size, audio.size, false)) +
            atom("free", secret) + atom("uuid", ByteArray(16) + secret)

    private fun track(handler: String, offset: Int, size: Int, external: Boolean,
        timingSuffix: ByteArray = ByteArray(0)): ByteArray {
        val video = handler == "vide"
        val sample = if (video) atom("avc1", ByteArray(78).apply { this[7] = 1 } +
            atom("avcC", byteArrayOf(1, 66, 0, 30, -1, -32, 0)))
        else atom("mp4a", ByteArray(28).apply { this[7] = 1 } + atom("esds", byteArrayOf(
            0, 0, 0, 0, 3, 25, 0, 1, 0, 4, 17, 64, 21, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            5, 2, 18, 16, 6, 1, 2,
        )))
        val table = atom("stbl", atom("stsd", words(0, 1) + sample) + atom("stts", words(0, 1, 1, 1000) + timingSuffix) +
            atom("stsc", words(0, 1, 1, 1, 1)) + atom("stsz", words(0, size, 1)) + atom("stco", words(0, 1, offset)))
        val local = if (external) words(0) + secret else words(1)
        val minf = atom("minf", atom(if (video) "vmhd" else "smhd", ByteArray(if (video) 12 else 8)) +
            atom("dinf", atom("dref", words(0, 1) + atom("url ", local))) + table)
        val media = atom("mdia", atom("mdhd", datedHeader(24)) +
            atom("hdlr", words(0, 0) + handler.encodeToByteArray() + ByteArray(12) + secret) + minf)
        val trackHeader = datedHeader(84).apply { byteArrayOf(1, 0, 0, 0, 0, 1, 0, 0).copyInto(this, 40) }
        return atom("trak", atom("tkhd", trackHeader) + media + atom("udta", secret))
    }

    private fun datedHeader(size: Int) = ByteArray(size).apply { "abcdefgh".encodeToByteArray().copyInto(this, 4) }

    private fun atom(type: String, content: ByteArray): ByteArray = words(content.size + 8) + type.encodeToByteArray() + content

    private fun words(vararg words: Int): ByteArray = ByteArrayOutputStream().apply {
        DataOutputStream(this).use { out -> words.forEach(out::writeInt) }
    }.toByteArray()

    private fun ByteArray.indexOfSequence(needle: ByteArray): Int =
        (0..size - needle.size).first { offset -> needle.indices.all { this[offset + it] == needle[it] } }

    private val video = byteArrayOf(0, 0, 0, 4, 0x65, 0x11, 0x22, 0x33)
    private val audio = byteArrayOf(0x44, 0x55, 0x66, 0x77)
    private val secret = "Test location and camera serial".encodeToByteArray()
}
