package com.lunaexplorer.app.storage

import android.app.Application
import android.content.Intent
import androidx.core.content.FileProvider
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.PhotoMetadataFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files

internal data class MediaMetadataFormat(val mimeType: String, val extension: String, val photo: PhotoMetadataFormat?)

internal class PreparedMetadataShare(val intent: Intent, val discard: () -> Unit)

internal fun metadataFormat(entry: Entry): MediaMetadataFormat? {
    if (entry.directory || Capability.READ !in entry.capabilities) return null
    PhotoMetadataFormat.forEntry(entry)?.let { return MediaMetadataFormat(it.mimeType, it.extension, it) }
    val extension = entry.name.substringAfterLast('.', "").lowercase()
    val type = entry.mimeType.substringBefore(';').lowercase()
    return when {
        extension == "mov" || type == "video/quicktime" -> MediaMetadataFormat("video/quicktime", "mov", null)
        extension == "mp4" || extension == "m4v" || type == "video/mp4" ->
            MediaMetadataFormat("video/mp4", if (extension == "m4v") "m4v" else "mp4", null)
        else -> null
    }
}

internal class MetadataShareFiles(private val application: Application) {
    private val root = File(application.cacheDir, "metadata-shares")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch {
            val cutoff = System.currentTimeMillis() - RETENTION_MS
            root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        }
    }

    fun create(): File {
        check(root.isDirectory || root.mkdirs() || root.isDirectory) { "Could not prepare a clean share" }
        return Files.createTempDirectory(root.toPath(), "share-").toFile()
    }

    fun stream(entry: Entry, file: File): ShareStream = ShareStream(entry, FileProvider.getUriForFile(
        application, "${application.packageName}.files", file, entry.name))

    fun expire(directory: File) {
        directory.setLastModified(System.currentTimeMillis())
        scope.launch {
            delay(RETENTION_MS)
            directory.deleteRecursively()
        }
    }

    private companion object { const val RETENTION_MS = 24L * 60 * 60 * 1000 }
}

internal class MetadataMemoryChannel(private val bytes: ByteArray) : SeekableByteChannel {
    @Volatile private var open = true
    private var offset = 0L

    override fun isOpen() = open
    override fun close() {
        open = false
        bytes.fill(0)
    }

    override fun read(dst: ByteBuffer): Int {
        checkOpen()
        if (!dst.hasRemaining()) return 0
        if (offset >= bytes.size) return -1
        val count = minOf(dst.remaining(), bytes.size - offset.toInt())
        dst.put(bytes, offset.toInt(), count)
        offset += count
        return count
    }

    override fun size(): Long { checkOpen(); return bytes.size.toLong() }
    override fun position(): Long { checkOpen(); return offset }
    override fun position(newPosition: Long): SeekableByteChannel {
        checkOpen()
        require(newPosition >= 0)
        offset = newPosition
        return this
    }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    private fun checkOpen() { if (!open) throw ClosedChannelException() }
}
