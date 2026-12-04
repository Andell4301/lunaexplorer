package com.lunaexplorer.app.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.lunaexplorer.app.storage.mp3Recovery
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageProvider
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import kotlinx.coroutines.runBlocking

internal const val MAX_SUBTITLE_BYTES = 24L * 1024 * 1024

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class StorageDataSource(
    private val provider: StorageProvider,
    private val ref: NodeRef,
    private val sidecars: Map<Uri, NodeRef> = emptyMap(),
    private val mediaUri: Uri? = null,
    private val recoverMp3: Boolean = false,
) : BaseDataSource(Feature.NETWORK in provider.features) {
    private var channel: SeekableByteChannel? = null
    private var stream: InputStream? = null
    private var sourceUri: Uri? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        check(!opened)
        transferInitializing(dataSpec)
        try {
            checkInterrupted()
            val subtitle = dataSpec.uri.scheme == "luna-subtitle"
            val requested = if (subtitle) {
                sidecars[dataSpec.uri]?.takeIf { it.provider == ref.provider } ?: throw IOException("Unknown subtitle")
            } else {
                if (mediaUri != null && dataSpec.uri != mediaUri) throw IOException("Unknown media source")
                ref
            }
            runBlocking {
                channel = provider.openChannel(requested)
                if (channel == null) stream = provider.openRead(requested)
            }
            checkInterrupted()
            if (recoverMp3 && !subtitle) channel?.let { original ->
                mp3Recovery(original, ::checkInterrupted)?.let { channel = it.open(original) }
            }
            val seekable = channel
            val size = seekable?.size() ?: if (requested != ref) runBlocking { provider.stat(requested).size } else null
            if (requested != ref && (size == null || size !in 1..MAX_SUBTITLE_BYTES)) {
                throw IOException("This subtitle file is too large to open here")
            }
            if (size != null && dataSpec.position > size) throw outOfRange()
            if (seekable != null) seekable.position(dataSpec.position) else skipTo(dataSpec.position)
            remaining = size?.minus(dataSpec.position) ?: C.LENGTH_UNSET.toLong()
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                remaining = if (remaining == C.LENGTH_UNSET.toLong()) dataSpec.length else minOf(remaining, dataSpec.length)
            }
            sourceUri = dataSpec.uri
            opened = true
            transferStarted(dataSpec)
            if (remaining == 0L) releaseReader()
            return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else remaining
        } catch (error: Exception) {
            val failure = if (error is InterruptedException) {
                Thread.currentThread().interrupt()
                InterruptedIOException().apply { initCause(error) }
            } else error
            try {
                close()
            } catch (closing: Exception) {
                failure.addSuppressed(closing)
            }
            throw failure
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        try {
            checkInterrupted()
            val count = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
            val read = channel?.read(ByteBuffer.wrap(buffer, offset, count)) ?: checkNotNull(stream).read(buffer, offset, count)
            if (read == C.RESULT_END_OF_INPUT) {
                if (channel != null) throw EOFException("The file ended before its reported size")
                remaining = 0
                releaseReader()
                return C.RESULT_END_OF_INPUT
            }
            if (read == 0) throw IOException("The file stopped returning bytes")
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
            bytesTransferred(read)
            if (remaining == 0L) releaseReader()
            return read
        } catch (error: Exception) {
            try {
                releaseReader()
            } catch (closing: Exception) {
                error.addSuppressed(closing)
            }
            throw error
        }
    }

    override fun getUri(): Uri? = sourceUri

    override fun close() {
        sourceUri = null
        remaining = 0
        try {
            releaseReader()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun skipTo(position: Long) {
        if (position == 0L) return
        val input = checkNotNull(stream)
        val buffer = ByteArray(minOf(position, 8192).toInt())
        var left = position
        // InputStream.skip can advance past EOF, so consume bytes to validate the position.
        while (left > 0) {
            checkInterrupted()
            val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read == -1) throw outOfRange()
            if (read == 0) throw IOException("The file stopped returning bytes")
            left -= read
        }
    }

    private fun releaseReader() {
        val reader: Closeable? = channel ?: stream
        channel = null
        stream = null
        reader?.close()
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    private fun outOfRange() = DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
}
