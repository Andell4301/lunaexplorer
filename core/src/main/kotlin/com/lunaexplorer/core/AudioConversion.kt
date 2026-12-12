package com.lunaexplorer.core

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.channels.SeekableByteChannel

enum class AudioConversionFormat(val label: String, val extension: String, val mimeType: String) {
    WAV("WAV", "wav", "audio/wav"),
    AIFF("AIFF", "aiff", "audio/aiff"),
    AU("AU", "au", "audio/basic");

    companion object {
        fun forEntry(entry: Entry): AudioConversionFormat? {
            if (entry.directory || Capability.READ !in entry.capabilities) return null
            return when (entry.name.substringAfterLast('.', "").lowercase()) {
                "wav", "wave" -> WAV
                "aiff", "aif", "aifc" -> AIFF
                "au", "snd" -> AU
                else -> when (entry.mimeType.substringBefore(';').trim().lowercase()) {
                    "audio/wav", "audio/wave", "audio/x-wav", "audio/vnd.wave" -> WAV
                    "audio/aiff", "audio/aifc", "audio/x-aiff", "audio/x-aifc" -> AIFF
                    "audio/basic", "audio/au", "audio/x-au" -> AU
                    else -> null
                }
            }
        }
    }
}

data class AudioConversionInfo(val sampleRate: Int, val channels: Int, val bitsPerSample: Int, val frames: Long)

fun readAudioConversionInfo(source: SeekableByteChannel, from: AudioConversionFormat,
    checkCancelled: () -> Unit = {}): AudioConversionInfo =
    AudioConversionInput(source, from, checkCancelled).layout().info

fun convertAudio(source: SeekableByteChannel, from: AudioConversionFormat, to: AudioConversionFormat,
    output: OutputStream, checkCancelled: () -> Unit = {}) {
    require(from != to)
    val input = AudioConversionInput(source, from, checkCancelled)
    val layout = input.layout()
    val header = audioHeader(to, layout.info, layout.data.length)
    checkCancelled()
    output.write(header)
    input.copySamples(layout, to, output)
    if (to != AudioConversionFormat.AU && layout.data.length % 2 != 0L) output.write(0)
    checkCancelled()
}

private data class AudioSamples(val rate: Int, val channels: Int, val bits: Int) {
    val sampleBytes: Int get() = bits / 8
    val frameBytes: Int get() = sampleBytes * channels
}

private data class AudioChunk(val offset: Long, val length: Long)

private data class AudioLayout(val samples: AudioSamples, val data: AudioChunk, val order: ByteOrder,
    val unsigned8: Boolean = false) {
    val info get() = AudioConversionInfo(samples.rate, samples.channels, samples.bits, data.length / samples.frameBytes)
}

private class AudioConversionInput(private val source: SeekableByteChannel, private val format: AudioConversionFormat,
    private val checkCancelled: () -> Unit) {
    private val length = source.size()

    fun layout(): AudioLayout = when (format) {
        AudioConversionFormat.WAV -> wave()
        AudioConversionFormat.AIFF -> aiff()
        AudioConversionFormat.AU -> au()
    }

    private fun wave(): AudioLayout {
        val header = read(0, 12)
        val order = when (header.fourCc()) {
            "RIFF" -> LITTLE_ENDIAN
            "RIFX" -> BIG_ENDIAN
            else -> invalid()
        }
        val end = header.order(order).u32() + 8
        if (header.fourCc() != "WAVE") invalid()
        var properties: AudioChunk? = null
        var data: AudioChunk? = null
        chunks(end, order) { name, chunk ->
            when (name) {
                "fmt " -> { if (properties != null) invalid(); properties = chunk }
                "data" -> { if (data != null) invalid(); data = chunk }
            }
        }
        val samples = waveSamples(properties ?: invalid(), order)
        val audio = data ?: invalid()
        if (audio.length % samples.frameBytes != 0L) invalid()
        return AudioLayout(samples, audio, order, unsigned8 = true)
    }

    private fun waveSamples(chunk: AudioChunk, order: ByteOrder): AudioSamples {
        if (chunk.length < 16) invalid()
        val values = read(chunk.offset, minOf(40, chunk.length).toInt(), order)
        val encoding = values.u16()
        val channels = values.u16()
        val sampleRate = values.u32()
        val byteRate = values.u32()
        val frameBytes = values.u16()
        val bits = values.u16()
        if (encoding == 0xfffe) {
            if (chunk.length < 40) invalid()
            val extensionBytes = values.u16()
            val validBits = values.u16()
            val channelMask = values.u32()
            val guid = ByteArray(16).also(values::get)
            if (extensionBytes < 22 || chunk.length < 18L + extensionBytes) invalid()
            if (order != LITTLE_ENDIAN || validBits != bits || !guid.contentEquals(WAVE_INTEGER_PCM)) unsupported()
            if (channelMask != 0L && (channels != 1 || channelMask != 4L) && (channels != 2 || channelMask != 3L)) {
                throw IOException("This WAV channel layout cannot be preserved")
            }
        } else if (encoding != 1) unsupported()
        val samples = samples(sampleRate, channels.toLong(), bits)
        if (samples.frameBytes != frameBytes || frameBytes.toLong() * samples.rate != byteRate) invalid()
        return samples
    }

    private fun aiff(): AudioLayout {
        val header = read(0, 12)
        if (header.fourCc() != "FORM") invalid()
        val end = header.u32() + 8
        val compressedContainer = when (header.fourCc()) {
            "AIFF" -> false
            "AIFC" -> true
            else -> invalid()
        }
        var properties: AudioChunk? = null
        var data: AudioChunk? = null
        chunks(end, BIG_ENDIAN) { name, chunk ->
            when (name) {
                "COMM" -> { if (properties != null) invalid(); properties = chunk }
                "SSND" -> { if (data != null) invalid(); data = chunk }
            }
        }
        val common = properties ?: invalid()
        val propertyBytes = if (compressedContainer) 22 else 18
        if (common.length < propertyBytes) invalid()
        val values = read(common.offset, propertyBytes)
        val channels = values.u16()
        val frames = values.u32()
        val bits = values.u16()
        val samples = samples(aiffRate(values).toLong(), channels.toLong(), bits)
        val encoding = if (compressedContainer) values.fourCc() else "NONE"
        val order = when (encoding) {
            "NONE", "twos" -> BIG_ENDIAN
            "sowt" -> LITTLE_ENDIAN
            "raw " -> if (bits == 8) BIG_ENDIAN else unsupported()
            else -> unsupported()
        }
        if (data == null && frames == 0L) {
            return AudioLayout(samples, AudioChunk(end, 0), order, unsigned8 = encoding == "raw ")
        }
        val sound = data ?: invalid()
        if (sound.length < 8) invalid()
        val soundHeader = read(sound.offset, 8)
        val offset = soundHeader.u32()
        val blockSize = soundHeader.u32()
        val expected = frames * samples.frameBytes
        val surplus = sound.length - 8 - offset - expected
        if (surplus < 0 || surplus > 0 && (blockSize == 0L || surplus >= blockSize)) invalid()
        return AudioLayout(samples, AudioChunk(sound.offset + 8 + offset, expected), order, unsigned8 = encoding == "raw ")
    }

    private fun aiffRate(values: ByteBuffer): Int {
        val exponent = values.u16()
        val mantissa = values.long.toULong()
        val shift = 63 + 16_383 - exponent
        if (shift !in 33..63 || mantissa shr 63 != 1UL) unsupported()
        val rate = mantissa shr shift
        if (rate shl shift != mantissa) throw IOException("Fractional audio sample rates are unsupported")
        return rate.toInt()
    }

    private fun au(): AudioLayout {
        val header = read(0, 24)
        if (header.fourCc() != ".snd") invalid()
        val offset = header.u32()
        val declaredBytes = header.u32()
        val bits = when (header.u32()) {
            2L -> 8
            3L -> 16
            4L -> 24
            5L -> 32
            else -> unsupported()
        }
        val samples = samples(header.u32(), header.u32(), bits)
        if (offset !in 24..length) invalid()
        val size = if (declaredBytes == MAX_U32) length - offset else declaredBytes
        if (size > length - offset || size % samples.frameBytes != 0L) invalid()
        return AudioLayout(samples, AudioChunk(offset, size), BIG_ENDIAN)
    }

    private fun samples(rate: Long, channels: Long, bits: Int): AudioSamples {
        if (bits !in setOf(8, 16, 24, 32)) unsupported()
        if (rate !in 1..Int.MAX_VALUE.toLong() || channels !in 1..65_535) invalid()
        return AudioSamples(rate.toInt(), channels.toInt(), bits)
    }

    private fun chunks(end: Long, order: ByteOrder, apply: (String, AudioChunk) -> Unit) {
        if (end !in 12..length) invalid()
        var offset = 12L
        val header = ByteBuffer.allocate(8).order(order)
        while (offset < end) {
            checkCancelled()
            if (end - offset < 8) invalid()
            source.position(offset)
            header.clear()
            fill(header)
            val name = header.fourCc()
            val size = header.u32()
            val start = offset + 8
            val next = start + size + size % 2
            if (next > end) invalid()
            apply(name, AudioChunk(start, size))
            offset = next
        }
    }

    private fun read(offset: Long, count: Int, order: ByteOrder = BIG_ENDIAN): ByteBuffer {
        checkCancelled()
        if (offset < 0 || count > length - offset) invalid()
        source.position(offset)
        return ByteBuffer.allocate(count).order(order).also(::fill)
    }

    private fun fill(target: ByteBuffer) {
        while (target.hasRemaining()) {
            checkCancelled()
            if (source.read(target) <= 0) invalid()
        }
        target.flip()
    }

    fun copySamples(layout: AudioLayout, to: AudioConversionFormat, output: OutputStream) {
        val sampleBytes = layout.samples.sampleBytes
        val targetOrder = if (to == AudioConversionFormat.WAV) LITTLE_ENDIAN else BIG_ENDIAN
        val flipSign = sampleBytes == 1 && layout.unsigned8 != (to == AudioConversionFormat.WAV)
        val swapBytes = sampleBytes > 1 && layout.order != targetOrder
        val blockSize = 64 * 1024 / sampleBytes * sampleBytes
        val buffer = ByteBuffer.allocate(blockSize)
        source.position(layout.data.offset)
        var remaining = layout.data.length
        while (remaining > 0) {
            checkCancelled()
            val count = minOf(remaining, blockSize.toLong()).toInt()
            buffer.clear().limit(count)
            fill(buffer)
            val bytes = buffer.array()
            if (flipSign) {
                for (index in 0 until count) bytes[index] = (bytes[index].toInt() xor 0x80).toByte()
            } else if (swapBytes) {
                for (start in 0 until count step sampleBytes) {
                    for (offset in 0 until sampleBytes / 2) {
                        val first = start + offset
                        val last = start + sampleBytes - offset - 1
                        val byte = bytes[first]
                        bytes[first] = bytes[last]
                        bytes[last] = byte
                    }
                }
            }
            output.write(bytes, 0, count)
            remaining -= count
        }
    }

    private fun invalid(): Nothing = throw IOException("Invalid or incomplete ${format.label} audio")
}

private fun audioHeader(to: AudioConversionFormat, info: AudioConversionInfo, size: Long): ByteArray = when (to) {
    AudioConversionFormat.WAV -> waveHeader(info, size)
    AudioConversionFormat.AIFF -> aiffHeader(info, size)
    AudioConversionFormat.AU -> ByteBuffer.allocate(24).apply {
        putFourCc(".snd")
        putInt(24)
        putInt(AudioConversionFormat.AU.checkedU32(size))
        putInt(info.bitsPerSample / 8 + 1)
        putInt(info.sampleRate)
        putInt(info.channels)
    }.array()
}

private fun waveHeader(info: AudioConversionInfo, size: Long): ByteArray {
    val format = AudioConversionFormat.WAV
    val frameBytes = info.channels * (info.bitsPerSample / 8)
    if (frameBytes > 65_535) throw IOException("WAV cannot store audio with this channel count")
    val extended = info.channels > 2 || info.bitsPerSample > 16
    val fmtSize = if (extended) 40 else 16
    return ByteBuffer.allocate(28 + fmtSize).order(LITTLE_ENDIAN).apply {
        putFourCc("RIFF")
        putInt(format.checkedU32(20 + fmtSize.toLong() + size + size % 2))
        putFourCc("WAVE")
        putFourCc("fmt ")
        putInt(fmtSize)
        putShort(if (extended) 0xfffe.toShort() else 1)
        putShort(info.channels.toShort())
        putInt(info.sampleRate)
        putInt(format.checkedU32(info.sampleRate.toLong() * frameBytes))
        putShort(frameBytes.toShort())
        putShort(info.bitsPerSample.toShort())
        if (extended) {
            putShort(22)
            putShort(info.bitsPerSample.toShort())
            putInt(0)
            put(WAVE_INTEGER_PCM)
        }
        putFourCc("data")
        putInt(format.checkedU32(size))
    }.array()
}

private fun aiffHeader(info: AudioConversionInfo, size: Long): ByteArray {
    val format = AudioConversionFormat.AIFF
    val exponent = 31 - Integer.numberOfLeadingZeros(info.sampleRate)
    return ByteBuffer.allocate(54).apply {
        putFourCc("FORM")
        putInt(format.checkedU32(46 + size + size % 2))
        putFourCc("AIFF")
        putFourCc("COMM")
        putInt(18)
        putShort(info.channels.toShort())
        putInt(format.checkedU32(info.frames))
        putShort(info.bitsPerSample.toShort())
        putShort((16_383 + exponent).toShort())
        putLong(info.sampleRate.toLong() shl (63 - exponent))
        putFourCc("SSND")
        putInt(format.checkedU32(8 + size))
        putInt(0)
        putInt(0)
    }.array()
}

private fun ByteBuffer.fourCc(): String = ByteArray(4).also(::get).toString(Charsets.ISO_8859_1)
private fun ByteBuffer.putFourCc(value: String) { put(value.encodeToByteArray()) }
private fun ByteBuffer.u16() = short.toInt() and 0xffff
private fun ByteBuffer.u32() = int.toLong() and MAX_U32
private fun AudioConversionFormat.checkedU32(size: Long): Int {
    if (size !in 0..MAX_U32) throw IOException("$label cannot store audio with these dimensions")
    return size.toInt()
}
private fun unsupported(): Nothing = throw IOException("Only 8-, 16-, 24-, and 32-bit integer PCM audio is supported")

private const val MAX_U32 = 0xffff_ffffL
private val WAVE_INTEGER_PCM = byteArrayOf(1, 0, 0, 0, 0, 0, 16, 0, -128, 0, 0, -86, 0, 56, -101, 113)
