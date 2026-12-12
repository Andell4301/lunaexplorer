package com.lunaexplorer.app.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunaexplorer.core.AudioConversionFormat
import com.lunaexplorer.core.AudioConversionInfo
import com.lunaexplorer.core.readAudioConversionInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

@RunWith(AndroidJUnit4::class)
class AudioConversionInstrumentedTest {
    @Test fun roundTripsPcmThroughFlacWithIdenticalSamples() {
        val pcm = samples()
        val flac = convert(wave(pcm), EncodedAudioFormat.FLAC)
        assertEquals("fLaC", flac.decodeToString(endIndex = 4))
        val roundTrip = convert(flac, EncodedAudioFormat.WAV)
        MetadataMemoryChannel(roundTrip.copyOf()).use {
            assertEquals(AudioConversionInfo(44_100, 1, 16, 4096), readAudioConversionInfo(it, AudioConversionFormat.WAV))
        }
        assertArrayEquals(pcm, roundTrip.takeLast(pcm.size).toByteArray())
    }

    @Test fun encodesAndDecodesMp3ThroughThePackagedNativeLibrary() {
        val mp3 = convert(wave(samples()), EncodedAudioFormat.MP3)
        val wave = convert(mp3, EncodedAudioFormat.WAV)
        assertEquals("RIFF", wave.decodeToString(endIndex = 4))
        assertTrue(wave.size >= 4096 * 2)
    }

    private fun convert(input: ByteArray, format: EncodedAudioFormat): ByteArray =
        MetadataMemoryChannel(input).use { source ->
            PrivateAudioOutput(256 * 1024).use { output ->
                convertEncodedAudio(source, output, format) {}
                output.bytes {}
            }
        }

    private fun samples(): ByteArray = ByteBuffer.allocate(4096 * 2).order(LITTLE_ENDIAN).apply {
        repeat(4096) { index -> putShort((index % 401 * 37 - 7400).toShort()) }
    }.array()

    private fun wave(pcm: ByteArray): ByteArray = ByteBuffer.allocate(44 + pcm.size).order(LITTLE_ENDIAN)
        .put("RIFF".encodeToByteArray()).putInt(36 + pcm.size)
        .put("WAVEfmt ".encodeToByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(44_100).putInt(88_200).putShort(2).putShort(16)
        .put("data".encodeToByteArray()).putInt(pcm.size).put(pcm).array()
}
