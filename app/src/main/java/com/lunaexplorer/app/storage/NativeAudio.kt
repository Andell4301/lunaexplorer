package com.lunaexplorer.app.storage

import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonReadableChannelException
import java.nio.channels.SeekableByteChannel

internal enum class EncodedAudioFormat(val label: String, val extension: String, val mimeType: String, val codec: Int,
    val sourceExtensions: Set<String>, val sourceMimeTypes: Set<String>) {
    FLAC("FLAC", "flac", "audio/flac", 1, setOf("flac"), setOf("audio/flac", "audio/x-flac")),
    MP3("MP3", "mp3", "audio/mpeg", 0, setOf("mp3"), setOf("audio/mpeg", "audio/mp3")),
    WAV("WAV", "wav", "audio/wav", 2, setOf("wav", "wave"), setOf("audio/wav", "audio/wave", "audio/x-wav", "audio/vnd.wave")),
    M4A("M4A", "m4a", "audio/mp4", 3, setOf("m4a"), setOf("audio/mp4", "audio/x-m4a")),
}

internal fun encodedAudioChoices(entry: Entry): List<EncodedAudioFormat> {
    if (entry.directory || Capability.READ !in entry.capabilities) return emptyList()
    val extension = entry.name.substringAfterLast('.', "").lowercase()
    val mime = entry.mimeType.substringBefore(';').trim().lowercase()
    if (extension in extraAudioExtensions) return EncodedAudioFormat.entries
    val known = EncodedAudioFormat.entries.firstOrNull { extension in it.sourceExtensions }
        ?: EncodedAudioFormat.entries.firstOrNull { mime in it.sourceMimeTypes }
    if (known == null && mime !in extraAudioTypes) return emptyList()
    return EncodedAudioFormat.entries.filterNot { it == known }
}

private val extraAudioExtensions = setOf("aif", "aiff", "aifc", "au", "snd", "aac", "ac3", "eac3", "ogg", "oga", "opus",
    "m4b", "mp4", "m4v", "mov", "3gp", "3g2", "mkv", "mka", "webm", "avi", "ts", "mts", "m2ts")
private val extraAudioTypes = setOf("audio/aiff", "audio/x-aiff", "audio/aifc", "audio/basic", "audio/aac", "audio/ac3",
    "audio/eac3", "audio/ogg", "application/ogg", "audio/opus", "video/mp4", "video/quicktime", "video/3gpp", "video/3gpp2",
    "video/x-matroska", "audio/x-matroska", "video/webm", "audio/webm", "video/x-msvideo", "video/mp2t")

internal fun convertEncodedAudio(input: SeekableByteChannel, output: SeekableByteChannel, format: EncodedAudioFormat,
    checkCancelled: () -> Unit) {
    checkCancelled()
    val result = try {
        NativeAudio.encode(AudioConversionStreams(input, output, checkCancelled), format.codec)
    } catch (_: LinkageError) {
        throw IOException("Audio conversion is unavailable")
    }
    checkCancelled()
    when (result) {
        0 -> if (output.size() == 0L) throw IOException("The converted audio is empty")
        1 -> throw IOException("The audio could not be read")
        2 -> throw IOException("This file has no audio track")
        4 -> throw IOException("This audio cannot be converted to ${format.label}")
        else -> throw IOException("The converted audio could not be written")
    }
}

internal object NativeAudio {
    init { System.loadLibrary("luna_audio") }
    external fun encode(streams: AudioConversionStreams, format: Int): Int
}

internal class AudioConversionStreams(private val input: SeekableByteChannel, private val output: SeekableByteChannel,
    private val checkCancelled: () -> Unit) {
    fun ensureActive() { checkCancelled() }

    fun read(bytes: ByteArray, length: Int): Int {
        checkCancelled()
        return input.read(ByteBuffer.wrap(bytes, 0, length))
    }

    fun write(bytes: ByteArray, length: Int) {
        val data = ByteBuffer.wrap(bytes, 0, length)
        while (data.hasRemaining()) {
            checkCancelled()
            if (output.write(data) <= 0) throw IOException("The converted audio could not be written")
        }
    }

    fun seekInput(offset: Long, mode: Int): Long = seek(input, offset, mode, writing = false)
    fun seekOutput(offset: Long, mode: Int): Long = seek(output, offset, mode, writing = true)

    private fun seek(channel: SeekableByteChannel, offset: Long, mode: Int, writing: Boolean): Long {
        checkCancelled()
        if (mode == 0x10000) return channel.size()
        val start = when (mode) {
            0 -> 0L
            1 -> channel.position()
            2 -> channel.size()
            else -> return -1L
        }
        val target = try { Math.addExact(start, offset) } catch (_: ArithmeticException) { return -1L }
        if (target < 0 || !writing && target > channel.size()) return -1L
        channel.position(target)
        return target
    }
}

internal class PrivateAudioOutput(private val limit: Int) : SeekableByteChannel {
    private val blocks = ArrayList<ByteArray>()
    private var cursor = 0
    private var length = 0
    private var opened = true

    override fun isOpen(): Boolean = opened

    override fun close() {
        opened = false
        blocks.forEach { it.fill(0) }
        blocks.clear()
    }

    override fun read(dst: ByteBuffer): Int = throw NonReadableChannelException()

    override fun write(src: ByteBuffer): Int {
        checkOpen()
        val count = src.remaining()
        checkLimit(cursor.toLong() + count)
        while (src.hasRemaining()) {
            while (blocks.size <= cursor / BLOCK) blocks.add(ByteArray(BLOCK))
            val offset = cursor % BLOCK
            val copied = minOf(src.remaining(), BLOCK - offset)
            src.get(blocks[cursor / BLOCK], offset, copied)
            cursor += copied
        }
        length = maxOf(length, cursor)
        return count
    }

    override fun position(): Long {
        checkOpen()
        return cursor.toLong()
    }

    override fun position(newPosition: Long): SeekableByteChannel {
        checkOpen()
        require(newPosition >= 0)
        checkLimit(newPosition)
        cursor = newPosition.toInt()
        return this
    }

    override fun size(): Long {
        checkOpen()
        return length.toLong()
    }

    override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()

    fun bytes(checkCancelled: () -> Unit): ByteArray {
        checkOpen()
        val result = ByteArray(length)
        try {
            blocks.forEachIndexed { index, block ->
                checkCancelled()
                val offset = index * BLOCK
                block.copyInto(result, offset, endIndex = minOf(BLOCK, length - offset))
            }
            return result
        } catch (error: Throwable) {
            result.fill(0)
            throw error
        }
    }

    private fun checkOpen() { if (!opened) throw ClosedChannelException() }

    private fun checkLimit(size: Long) {
        if (size > limit) throw IOException("The converted audio is too large to keep in memory")
    }

    private companion object { const val BLOCK = 64 * 1024 }
}
