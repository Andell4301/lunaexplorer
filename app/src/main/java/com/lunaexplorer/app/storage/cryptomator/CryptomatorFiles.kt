package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import javax.security.auth.Destroyable
import org.cryptomator.cryptolib.api.AuthenticationFailedException
import org.cryptomator.cryptolib.api.Cryptor
import org.cryptomator.cryptolib.api.FileHeader

private fun InputStream.fill(bytes: ByteArray, length: Int): Int {
    var at = 0
    while (at < length) {
        val n = read(bytes, at, length - at)
        if (n < 0) break
        if (n == 0) throw IOException("Vault read made no progress")
        at += n
    }
    return at
}

internal class CryptomatorInput(
    private val store: CryptomatorStore,
    private val path: String,
    private val cryptor: Cryptor,
    private val cipherSize: Long?,
    private val version: String?,
    offset: Long,
    private val budget: ReadBudget?,
) : InputStream() {
    private val headers = cryptor.fileHeaderCryptor()
    private val contents = cryptor.fileContentCryptor()
    private var chunk = offset / contents.cleartextChunkSize()
    private var discard = (offset % contents.cleartextChunkSize()).toInt()
    private var clear = ByteBuffer.allocate(0)
    private var stream: InputStream? = null
    private var rangeStart = -1L
    private var range = ByteArray(0)
    private var header: FileHeader?
    private var eof = false

    init {
        require(offset >= 0)
        val bytes = ByteArray(headers.headerSize())
        try {
            val size = when {
                offset == 0L && budget?.wholeFile == true -> {
                    // Reserve the complete response before opening one GET for all encrypted chunks.
                    if (cipherSize == null || cipherSize !in 1L..Int.MAX_VALUE.toLong()) throw ReadBudgetExceeded(budget.max)
                    budget.read(cipherSize.toInt()) { allowed ->
                        if (allowed < cipherSize) throw ReadBudgetExceeded(budget.max)
                        allowed
                    }
                    store.readWhole(path, cipherSize, version).also { stream = it }.fill(bytes, bytes.size)
                }
                chunk == 0L && budget == null ->
                    store.read(path, expectedVersion = version).also { stream = it }.fill(bytes, bytes.size)
                else -> fetch(bytes, 0, bytes.size, headerOnly = true)
            }
            if (size != bytes.size) throw EOFException("Incomplete vault file header")
            header = try { headers.decryptHeader(ByteBuffer.wrap(bytes)) }
                catch (_: AuthenticationFailedException) { invalidVault() }
        } catch (error: Throwable) {
            stream?.close()
            throw error
        }
    }

    private fun fetch(bytes: ByteArray, from: Long, length: Int, headerOnly: Boolean = false): Int {
        if (budget != null && stream == null) {
            val inRange = from - rangeStart
            if (rangeStart >= 0 && inRange >= 0 && inRange <= range.size - length) {
                range.copyInto(bytes, 0, inRange.toInt(), inRange.toInt() + length)
                return length
            }
            val chunkSize = contents.ciphertextChunkSize()
            val available = cipherSize?.let { (it - from).coerceAtLeast(0) } ?: length.toLong()
            val wanted = when {
                headerOnly && chunk == 0L -> length + minOf(chunkSize.toLong(), (available - length).coerceAtLeast(0)).toInt()
                !headerOnly && rangeStart >= 0 && from == rangeStart + range.size -> minOf(4L * chunkSize, available).toInt()
                else -> length
            }
            var window = ByteArray(0)
            val received = budget.read(maxOf(length, wanted)) { allowed ->
                if (allowed < length) throw ReadBudgetExceeded(budget.max)
                val count = if (allowed == wanted) wanted else length + (allowed - length) / chunkSize * chunkSize
                window = ByteArray(count)
                store.read(path, from, count.toLong(), version).use { it.fill(window, count) }
            }
            range = if (received == window.size) window else window.copyOf(received)
            rangeStart = from
            val n = minOf(received, length)
            range.copyInto(bytes, endIndex = n)
            return n
        }
        if (headerOnly) return store.read(path, from, length.toLong(), version).use { it.fill(bytes, length) }
        val input = stream ?: store.read(path, from, expectedVersion = version).also { stream = it }
        return input.fill(bytes, length)
    }

    fun seek(offset: Long) {
        require(offset >= 0)
        val target = offset / contents.cleartextChunkSize()
        val within = (offset % contents.cleartextChunkSize()).toInt()
        if (target == chunk - 1 && clear.limit() > 0 && within <= clear.limit()) {
            clear.position(within)
            return
        }
        stream?.close()
        stream = null
        clear.array().fill(0)
        clear = ByteBuffer.allocate(0)
        chunk = target
        discard = within
        eof = false
    }

    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) == -1) -1 else (byte[0].toInt() and 255).also { byte.fill(0) }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val key = header ?: throw ClosedChannelException()
        require(off >= 0 && len >= 0 && off <= b.size - len)
        if (len == 0) return 0
        budget?.checkCancelled()
        if (!clear.hasRemaining()) {
            if (eof) return -1
            clear.array().fill(0)
            clear = ByteBuffer.allocate(0)
            if (!next(key)) return -1
        }
        val count = minOf(len, clear.remaining())
        clear.get(b, off, count)
        return count
    }

    private fun next(header: FileHeader): Boolean {
        val blockSize = contents.ciphertextChunkSize()
        if (chunk > (Long.MAX_VALUE - headers.headerSize()) / blockSize) return false
        val from = headers.headerSize() + chunk * blockSize
        val wanted = cipherSize?.let { (it - from).coerceIn(0, blockSize.toLong()).toInt() } ?: blockSize
        if (wanted == 0) return false
        val bytes = ByteArray(wanted)
        val n = fetch(bytes, from, wanted)
        if (cipherSize != null && n != wanted) throw EOFException("Vault file changed while reading")
        if (n == 0) return false
        eof = n < blockSize
        clear = try { contents.decryptChunk(ByteBuffer.wrap(bytes, 0, n), chunk++, header, true) }
            catch (_: AuthenticationFailedException) { invalidVault() }
            catch (_: IllegalArgumentException) { invalidVault() }
        clear.position(minOf(discard, clear.limit()))
        discard = 0
        return clear.hasRemaining()
    }

    override fun close() {
        (header as? Destroyable)?.destroy()
        header = null
        clear.array().fill(0)
        range = ByteArray(0)
        stream?.close()
        stream = null
    }
}

internal class CryptomatorOutput(
    private val sink: VaultOutputStream,
    private val cryptor: Cryptor,
) : VaultOutputStream() {
    private val contents = cryptor.fileContentCryptor()
    private var header: FileHeader? = cryptor.fileHeaderCryptor().create()
    private val clear = ByteBuffer.allocate(contents.cleartextChunkSize())
    private var chunk = 0L
    val encryptedHeader: ByteArray

    init {
        try {
            val encrypted = cryptor.fileHeaderCryptor().encryptHeader(header)
            encryptedHeader = ByteArray(encrypted.remaining()).also { encrypted.get(it) }
            sink.write(encryptedHeader)
        }
        catch (error: Throwable) { abort(); throw error }
    }

    private fun send(bytes: ByteBuffer) {
        sink.write(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining())
    }

    private fun flushChunk() {
        clear.flip()
        if (clear.hasRemaining()) send(contents.encryptChunk(clear, chunk++, header))
        clear.clear()
    }

    override fun write(b: Int) {
        val byte = byteArrayOf(b.toByte())
        try { write(byte) } finally { byte.fill(0) }
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (header == null) throw ClosedChannelException()
        require(off >= 0 && len >= 0 && off <= b.size - len)
        var at = off
        try {
            while (at < off + len) {
                val n = minOf(clear.remaining(), off + len - at)
                clear.put(b, at, n)
                at += n
                if (!clear.hasRemaining()) flushChunk()
            }
        } catch (error: Throwable) {
            abort()
            throw error
        }
    }

    override fun close() {
        if (header == null) return
        try { flushChunk(); sink.close() }
        catch (error: Throwable) { sink.abort(); throw error }
        finally { destroy() }
    }

    override fun abort() {
        if (header == null) return
        try { sink.abort() } finally { destroy() }
    }

    private fun destroy() {
        (header as? Destroyable)?.destroy()
        header = null
        clear.array().fill(0)
    }
}
