package com.lunaexplorer.core

import com.github.junrar.Archive as RarArchive
import com.github.junrar.ArchiveOptions as RarOptions
import com.github.junrar.exception.CorruptHeaderException
import com.github.junrar.exception.CrcErrorException
import com.github.junrar.exception.InitDeciphererFailedException
import com.github.junrar.exception.MissingNextVolumeException
import com.github.junrar.exception.MissingPreviousVolumeException
import com.github.junrar.exception.RarException
import com.github.junrar.exception.UnsupportedDictionarySizeException
import com.github.junrar.exception.UnsupportedRarMethodException
import com.github.junrar.exception.UnsupportedRarVersionException
import com.github.junrar.exception.WrongPasswordException
import com.github.junrar.io.SeekableReadOnlyByteChannel
import com.github.junrar.rarfile.FileHeader as RarHeader
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Job

private class ChannelVolume(
    private val archive: RarArchive,
    private val channel: SeekableByteChannel,
    private val length: Long,
) : Volume {
    override fun getChannel(): SeekableReadOnlyByteChannel = object : SeekableReadOnlyByteChannel {
        override fun getPosition(): Long = channel.position()
        override fun setPosition(pos: Long) { channel.position(pos) }
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
        }
        override fun read(buffer: ByteArray, off: Int, count: Int): Int =
            if (count == 0) 0 else channel.read(ByteBuffer.wrap(buffer, off, count))
        override fun readFully(buffer: ByteArray, count: Int): Int {
            var filled = 0
            while (filled < count) {
                val got = read(buffer, filled, count - filled)
                if (got <= 0) break
                filled += got
            }
            return filled
        }
        override fun close() = channel.close()
    }

    override fun getLength(): Long = length
    override fun getArchive(): RarArchive = archive
}

/** Multi-volume sets are not followed: a continuation is reported as missing. */
private class SingleVolume(private val channel: SeekableByteChannel, private val length: Long) : VolumeManager {
    override fun nextVolume(archive: RarArchive, lastVolume: Volume?): Volume? =
        if (lastVolume == null) ChannelVolume(archive, channel, length) else null
}

/**
 * junrar refuses, before allocating, an archive whose declared dictionary exceeds this: a quarter
 * of the max heap, within 64..512 MiB. RAR5 defaults to 32 MB; large archives commonly use 64-128 MB.
 */
private fun rarDictionaryLimit(): Long =
    (Runtime.getRuntime().maxMemory() / 4).coerceIn(64L * 1024 * 1024, 512L * 1024 * 1024)

/**
 * Encrypted headers need [password] here: RAR5 refuses to open without it, while RAR3 opens and
 * lists nothing; both fail with [StorageError.AUTH]. [maxDictionary] bounds the window junrar
 * allocates for a member.
 */
internal fun openRar(
    channel: SeekableByteChannel,
    length: Long,
    password: String?,
    maxDictionary: Long = rarDictionaryLimit(),
): RarArchive {
    val options = RarOptions.builder().apply {
        maxDictionarySize(maxDictionary)
        if (password != null) password(password)
    }.build()
    val archive = try {
        RarArchive(SingleVolume(channel, length), options)
    } catch (failure: Throwable) {
        throw rarFailure(failure, encrypted = true, passwordGiven = password != null)
    }
    val lockedHeaders = runCatching { archive.isEncrypted }.getOrDefault(false)
    if (lockedHeaders && archive.fileHeaders.isEmpty()) {
        runCatching { archive.close() }
        throw StorageException(StorageError.AUTH, if (password == null) "This archive needs a password" else "Wrong password")
    }
    return archive
}

/**
 * Maps junrar failures. RAR3 data has no password check, so on an encrypted member a wrong
 * password shows up as a CRC failure, a corrupt header or an out-of-range dictionary size.
 */
internal fun rarFailure(failure: Throwable, encrypted: Boolean, passwordGiven: Boolean): Throwable {
    interruption(failure)?.let { return it }
    return when (failure) {
        is WrongPasswordException -> StorageException(StorageError.AUTH,
            if (!passwordGiven || failure.message?.contains("Missing password") == true) "This archive needs a password"
            else "Wrong password", failure)
        is InitDeciphererFailedException -> StorageException(StorageError.AUTH,
            if (passwordGiven) "Wrong password" else "This archive needs a password", failure)
        is CrcErrorException ->
            if (encrypted && passwordGiven) StorageException(StorageError.AUTH, "Wrong password", failure)
            else StorageException(StorageError.IO, "The archive's data failed its checksum", failure)
        is CorruptHeaderException ->
            if (encrypted && passwordGiven) StorageException(StorageError.AUTH, "Wrong password", failure)
            else StorageException(StorageError.IO, failure.message ?: "The RAR archive is damaged", failure)
        is UnsupportedRarVersionException ->
            StorageException(StorageError.UNSUPPORTED, "This RAR version is not supported", failure)
        is UnsupportedRarMethodException ->
            StorageException(StorageError.UNSUPPORTED, failure.message ?: "This RAR compression method is not supported", failure)
        is UnsupportedDictionarySizeException ->
            if (encrypted && passwordGiven) StorageException(StorageError.AUTH, "Wrong password", failure)
            else StorageException(StorageError.UNSUPPORTED,
                failure.message ?: "This RAR archive needs more memory than is available", failure)
        is MissingNextVolumeException, is MissingPreviousVolumeException ->
            StorageException(StorageError.UNSUPPORTED, "Multi-volume RAR archives are not supported", failure)
        is RarException -> (failure.cause as? IOException)
            ?: StorageException(StorageError.IO, failure.message ?: "The RAR archive could not be read", failure)
        else -> failure
    }
}

internal fun rarMembers(archive: RarArchive): Pair<List<ArchiveMember>, Map<String, RarHeader>> {
    val index = MemberIndex()
    val headers = HashMap<String, RarHeader>()
    for (header in archive.fileHeaders) {
        val path = normalizedMemberPath(header.fileName ?: continue)
        val member = ArchiveMember(path, header.isDirectory, if (header.isDirectory) null else header.fullUnpackSize,
            modified = header.lastModifiedTime?.toMillis()?.takeIf { it > 0 },
            encrypted = header.isEncrypted)
        if (index.add(member)) headers[path] = header
    }
    return index.toList() to headers
}

/**
 * Streams one member through a [Pipe] that junrar fills on a worker thread; in a solid archive the
 * worker first decodes the members before it. [done] runs when the worker has finished, with the
 * failure that stopped it, if any; only then is [archive] free for another member.
 */
internal fun rarMemberStream(
    archive: RarArchive,
    header: RarHeader,
    encrypted: Boolean,
    passwordGiven: Boolean,
    done: (Throwable?) -> Unit,
): InputStream {
    val pipe = Pipe()
    val worker = Thread({
        var failure: Throwable? = null
        try {
            archive.extractFile(header, pipe.output)
        } catch (thrown: Throwable) {
            failure = rarFailure(thrown, encrypted, passwordGiven)
        } finally {
            // Release the reader before the consumer can see the end of the stream, or its next open
            // finds the reader still busy and opens a second source handle.
            try { done(failure) } finally { pipe.finish(failure) }
        }
    }, "luna-rar-member")
    worker.isDaemon = true
    worker.start()
    return pipe.input
}

/**
 * junrar extracts one member at a time per archive. In a solid archive it carries the decoder
 * window over from the last member served: it resets the window only when the requested member
 * sits strictly before the last one it finished, and it does not record a member whose extraction
 * threw. Serving the same member again, or any member after a failed or abandoned read, would
 * decode against the wrong window and fail the CRC (reported as a wrong password for an encrypted
 * member), so those cases reopen the archive over the same channel first.
 */
internal class KeptRar(
    private var archive: RarArchive,
    headers: Map<String, RarHeader>,
    private val passwordGiven: Boolean,
    /** Opens another view of the same source; the shared channel outlives each archive. */
    private val reopen: () -> RarArchive,
    private val closeChannel: () -> Unit,
) : KeptReader() {
    override val exclusive: Boolean get() = true

    /** Member positions in the header list; a reopened archive repeats the same order. */
    private val positions: Map<String, Int> =
        headers.mapValues { archive.fileHeaders.indexOf(it.value) }.filterValues { it >= 0 }

    /** Only a solid archive carries decoder state between members; junrar tests both flags. */
    private val solid: Boolean = runCatching {
        archive.mainHeader?.isSolid == true || archive.fileHeaders.any { it.isSolid }
    }.getOrDefault(true)

    /** Position of the member junrar decoded last; [stale] when that decode failed or is unfinished. */
    private var served = -1
    private var stale = false

    override fun stream(path: String, password: String?, caller: Job?, release: () -> Unit): InputStream? {
        val position = positions[path] ?: return null
        if (solid && (stale || position <= served)) restart()
        val header = archive.fileHeaders.getOrNull(position) ?: return null
        served = position
        stale = true
        return rarMemberStream(archive, header, header.isEncrypted, passwordGiven) { failure ->
            finished(failure)
            release()
        }
    }

    @Synchronized private fun finished(failure: Throwable?) { stale = failure != null }

    private fun restart() {
        val fresh = reopen()
        runCatching { archive.close() }
        archive = fresh
        served = -1
        stale = false
    }

    override fun closeSource() {
        runCatching { archive.close() }
        closeChannel()
    }
}

/**
 * Bounded in-memory pipe between a producing thread and one reader. Data written before a
 * failure is delivered before the failure is raised; closing the reader makes the next write fail.
 */
private class Pipe(capacity: Int = 64 * 1024) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val buffer = ByteArray(capacity)
    private var head = 0
    private var count = 0
    private var finished = false
    private var failure: Throwable? = null
    private var readerClosed = false

    private fun await() {
        try {
            changed.await()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted while piping archive data")
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                lock.withLock {
                    while (count == buffer.size && !readerClosed) await()
                    if (readerClosed) throw IOException("The member stream was closed")
                    val tail = (head + count) % buffer.size
                    val chunk = minOf(remaining, buffer.size - count, buffer.size - tail)
                    System.arraycopy(b, offset, buffer, tail, chunk)
                    count += chunk
                    offset += chunk
                    remaining -= chunk
                    changed.signalAll()
                }
            }
        }
    }

    fun finish(error: Throwable?) = lock.withLock {
        finished = true
        failure = error
        changed.signalAll()
    }

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            lock.withLock {
                if (readerClosed) throw IOException("Stream closed")
                while (count == 0 && !finished) await()
                if (count == 0) {
                    failure?.let { throw it as? IOException ?: IOException(it.message ?: "The member could not be read", it) }
                    return -1
                }
                val chunk = minOf(len, count, buffer.size - head)
                System.arraycopy(buffer, head, b, off, chunk)
                head = (head + chunk) % buffer.size
                count -= chunk
                changed.signalAll()
                return chunk
            }
        }

        override fun available(): Int = lock.withLock { count }

        override fun close() = lock.withLock {
            if (readerClosed) return@withLock
            readerClosed = true
            changed.signalAll()
            // The writer releases its archive before it finishes the pipe. Returning sooner lets the
            // consumer's next open find that archive still busy. A writer that is not at a write, such
            // as one still decoding the members before this one, does not answer: hence the bound.
            var left = CLOSE_WAIT_NANOS
            try {
                while (!finished && left > 0) left = changed.awaitNanos(left)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private companion object {
        const val CLOSE_WAIT_NANOS = 500_000_000L
    }
}
