package com.lunaexplorer.app.storage

import androidx.media3.extractor.MpegAudioUtil
import com.lunaexplorer.core.Entry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel

internal fun Entry.isMp3(): Boolean = name.endsWith(".mp3", ignoreCase = true) ||
    mimeType.substringBefore(';').equals("audio/mpeg", ignoreCase = true)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun mp3Recovery(channel: SeekableByteChannel, checkActive: () -> Unit): Mp3Recovery? {
    val originalPosition = channel.position()
    try {
        val fileSize = channel.size()
        val header = ByteBuffer.allocate(ID3_HEADER_BYTES)
        val tagsEnd = channel.leadingId3End(fileSize, header, checkActive) ?: return null
        val bytesAfterTags = fileSize - tagsEnd
        val frameLookahead = FRAME_COUNT * MpegAudioUtil.MAX_FRAME_SIZE_BYTES
        val headerLimit = minOf(bytesAfterTags, frameLookahead.toLong()).toInt()
        val startsWithFrames = hasMp3Frames(0, headerLimit) { offset ->
            channel.readAt(tagsEnd + offset, header, Int.SIZE_BYTES, checkActive)
            if (header.remaining() == Int.SIZE_BYTES) header.int else 0
        }
        if (startsWithFrames) return null

        val lastCandidate = minOf(bytesAfterTags - Int.SIZE_BYTES, MAX_SKIP_BYTES.toLong())
        if (lastCandidate < 1) return null
        val window = ByteBuffer.allocate(SCAN_CHUNK_BYTES + frameLookahead)
        var skipped = 1L
        while (skipped <= lastCandidate) {
            val candidates = minOf(lastCandidate - skipped + 1, SCAN_CHUNK_BYTES.toLong()).toInt()
            val start = tagsEnd + skipped
            val count = minOf(fileSize - start, (candidates + frameLookahead).toLong()).toInt()
            channel.readAt(start, window, count, checkActive)
            val end = minOf(candidates, window.limit() - Int.SIZE_BYTES + 1)
            for (offset in 0 until end) {
                if (window[offset] == 0xff.toByte() && hasMp3Frames(offset, window.limit()) { window.getInt(it) }) {
                    return Mp3Recovery(tagsEnd, start + offset)
                }
            }
            skipped += candidates
        }
        return null
    } finally {
        if (channel.isOpen) channel.position(originalPosition)
    }
}

private fun SeekableByteChannel.leadingId3End(fileSize: Long, header: ByteBuffer, checkActive: () -> Unit): Long? {
    var position = 0L
    var tags = 0
    while (fileSize - position >= 3) {
        readAt(position, header, minOf(fileSize - position, ID3_HEADER_BYTES.toLong()).toInt(), checkActive)
        if (header.remaining() < 3 || header[0] != 'I'.code.toByte() ||
            header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) return position
        if (tags++ == MAX_ID3_TAGS || header.remaining() != ID3_HEADER_BYTES) return null
        val version = header[3].toInt()
        val allowedFlags = when (version) {
            2 -> 0xc0
            3 -> 0xe0
            4 -> 0xf0
            else -> return null
        }
        val flags = header[5].toInt() and 0xff
        if (header[4] == 0xff.toByte() || flags and allowedFlags.inv() != 0) return null
        var size = 0
        for (offset in 6 until ID3_HEADER_BYTES) {
            val value = header[offset].toInt()
            if (value < 0) return null
            size = (size shl 7) or value
        }
        val hasFooter = version == 4 && flags and 0x10 != 0
        val total = ID3_HEADER_BYTES + size + if (hasFooter) ID3_HEADER_BYTES else 0
        if (total > fileSize - position) return null
        position += total
        if (hasFooter) {
            val footer = ByteBuffer.allocate(ID3_HEADER_BYTES)
            readAt(position - ID3_HEADER_BYTES, footer, ID3_HEADER_BYTES, checkActive)
            if (footer.remaining() != ID3_HEADER_BYTES || footer[0] != '3'.code.toByte() ||
                footer[1] != 'D'.code.toByte() || footer[2] != 'I'.code.toByte() ||
                (3 until ID3_HEADER_BYTES).any { footer[it] != header[it] }) return null
        }
    }
    return position
}

private fun SeekableByteChannel.readAt(position: Long, buffer: ByteBuffer, count: Int, checkActive: () -> Unit) {
    buffer.clear()
    buffer.limit(count)
    this.position(position)
    while (buffer.hasRemaining()) {
        checkActive()
        val read = read(buffer)
        if (read < 0) break
        if (read == 0) throw IOException("The file stopped returning bytes")
    }
    buffer.flip()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private inline fun hasMp3Frames(start: Int, end: Int, headerAt: (Int) -> Int): Boolean {
    var position = start
    var format = 0
    repeat(FRAME_COUNT) { frame ->
        if (position > end - Int.SIZE_BYTES) return false
        val header = headerAt(position)
        if (header ushr 17 and 3 != 1) return false
        val currentFormat = header and MPEG_FORMAT_MASK
        if (frame == 0) format = currentFormat else if (format != currentFormat) return false
        val frameSize = MpegAudioUtil.getFrameSize(header)
        if (frameSize < Int.SIZE_BYTES || frameSize > end - position) return false
        position += frameSize
    }
    return true
}

internal class Mp3Recovery(private val tagsEnd: Long, private val framesStart: Long) {
    fun open(channel: SeekableByteChannel): SeekableByteChannel = Mp3RecoveredChannel(channel, tagsEnd, framesStart - tagsEnd)
}

private class Mp3RecoveredChannel(
    private val channel: SeekableByteChannel,
    private val tagsEnd: Long,
    private val skipped: Long,
) : SeekableByteChannel {
    private var position = 0L

    override fun isOpen(): Boolean = channel.isOpen
    override fun close() = channel.close()

    override fun size(): Long {
        val physicalSize = channel.size()
        return physicalSize - (physicalSize - tagsEnd).coerceIn(0, skipped)
    }

    override fun position(): Long {
        checkOpen()
        return position
    }

    override fun position(newPosition: Long): SeekableByteChannel = apply {
        checkOpen()
        require(newPosition >= 0)
        position = newPosition
    }

    override fun read(dst: ByteBuffer): Int {
        checkOpen()
        if (!dst.hasRemaining()) return 0
        if (position >= tagsEnd) return readPart(dst, skipped)
        val limit = dst.limit()
        val count = minOf(tagsEnd - position, dst.remaining().toLong()).toInt()
        dst.limit(dst.position() + count)
        val prefix = try { readPart(dst, 0) } finally { dst.limit(limit) }
        if (prefix != count || !dst.hasRemaining()) return prefix
        return prefix + readPart(dst, skipped).coerceAtLeast(0)
    }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    private fun readPart(dst: ByteBuffer, skip: Long): Int {
        if (position > Long.MAX_VALUE - skip) return -1
        channel.position(position + skip)
        return channel.read(dst).also { if (it > 0) position += it }
    }

    private fun checkOpen() {
        if (!isOpen) throw ClosedChannelException()
    }
}

private const val ID3_HEADER_BYTES = 10
private const val MAX_ID3_TAGS = 8
private const val MAX_SKIP_BYTES = 1024 * 1024
private const val SCAN_CHUNK_BYTES = 32 * 1024
private const val FRAME_COUNT = 4
// Match sync, MPEG version, layer and sample rate while allowing bitrate and padding to vary.
private const val MPEG_FORMAT_MASK = 0xfffe0c00.toInt()
