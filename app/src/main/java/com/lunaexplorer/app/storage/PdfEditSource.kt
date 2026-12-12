package com.lunaexplorer.app.storage

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedReplacement
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

internal const val PDF_EDIT_FILE_LIMIT = 1024L * 1024 * 1024
internal const val PDF_EDIT_MEMORY_LIMIT = 64L * 1024 * 1024

internal class PdfEditSource private constructor(
    val entry: Entry,
    val size: Long,
    val replacementFolder: NodeRef?,
    val revision: ExpectedReplacement,
    private val staged: File?,
    private val memory: ParcelFileDescriptor?,
) : Closeable {
    fun openDescriptor(): ParcelFileDescriptor = staged?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
        ?: ParcelFileDescriptor.dup(checkNotNull(memory).fileDescriptor)

    override fun close() {
        try { memory?.close() } finally { staged?.delete() }
    }

    companion object {
        suspend fun stage(cacheDir: File, provider: StorageProvider, ref: NodeRef, budget: ReadBudget?): PdfEditSource {
            val entry = provider.stat(ref)
            require(!entry.directory && Capability.READ in entry.capabilities) { "Choose a readable PDF" }
            val vault = ref.isVaultEntry
            val limit = if (vault) PDF_EDIT_MEMORY_LIMIT else PDF_EDIT_FILE_LIMIT
            if ((entry.size ?: 0) > limit) pdfTooLarge(vault)
            var file: File? = null
            var memory: ParcelFileDescriptor? = null
            try {
                val output = if (vault) {
                    val descriptor = anonymousPdfEditFile()
                    memory = descriptor
                    ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(descriptor.fileDescriptor))
                } else {
                    val dir = File(cacheDir, "pdf-editor")
                    check(dir.isDirectory || dir.mkdirs() || dir.isDirectory) { "The PDF cache could not be created" }
                    val stale = System.currentTimeMillis() - 24L * 60 * 60 * 1000
                    dir.listFiles()?.filter { it.lastModified() < stale }?.forEach { it.delete() }
                    File.createTempFile("document-", ".pdf", dir).also { file = it }.outputStream()
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                output.use { sink ->
                    val input = if (budget == null) provider.openRead(ref) else
                        (provider as? BudgetedReads)?.openRead(ref, budget)
                            ?: throw StorageException(StorageError.UNSUPPORTED, "This storage cannot limit preview downloads")
                    input.use { source ->
                        val buffer = ByteArray(128 * 1024)
                        try {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = source.read(buffer)
                                if (count < 0) break
                                if (count == 0) throw StorageException(StorageError.IO, "The PDF stopped returning bytes")
                                if (count > limit - size) pdfTooLarge(vault)
                                sink.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                size += count
                            }
                        } finally {
                            if (vault) buffer.fill(0)
                        }
                    }
                }
                memory?.let { Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET) }
                val after = provider.stat(ref)
                if (entry.size != after.size || entry.modified != after.modified || entry.version != after.version ||
                    entry.size?.let { it != size } == true || entry.link != after.link) {
                    throw StorageException(StorageError.CONFLICT, "The PDF changed while it was opening")
                }
                val parent = provider.replacementFolder(entry)
                return PdfEditSource(entry, size, parent?.ref,
                    ExpectedReplacement(ref, entry.modified, entry.version, size, digest.digest().toHexString()), file, memory)
            } catch (failure: Throwable) {
                try { memory?.close() } finally { file?.delete() }
                throw failure
            }
        }

    }
}

internal suspend fun StorageProvider.replacementFolder(entry: Entry, parent: NodeRef? = null): Entry? {
    if (entry.directory || entry.link || Capability.READ !in entry.capabilities) return null
    return try {
        val parentRef = parent ?: parentOf(entry.ref) ?: return null
        val folder = stat(parentRef)
        folder.takeIf {
            it.directory && Capability.CREATE in it.capabilities &&
                (Capability.ATOMIC_REPLACE in it.capabilities || Capability.REPLACE in it.capabilities &&
                    Capability.RENAME in entry.capabilities && Capability.DELETE in entry.capabilities)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
}

internal fun anonymousPdfEditFile(): ParcelFileDescriptor {
    if (Build.VERSION.SDK_INT < 30) throw StorageException(StorageError.UNSUPPORTED, "Vault PDFs need Android 11 or later")
    val fd = Os.memfd_create("luna-pdf-editor", OsConstants.MFD_CLOEXEC)
    try { return ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
}

internal fun readAnonymousPdf(file: ParcelFileDescriptor, checkCancelled: () -> Unit): ByteArray {
    val size = Os.fstat(file.fileDescriptor).st_size
    if (size > PDF_EDIT_MEMORY_LIMIT) pdfTooLarge(vault = true)
    check(size > 0) { "The PDF could not be written" }
    val bytes = ByteArray(size.toInt())
    try {
        var position = 0
        while (position < bytes.size) {
            checkCancelled()
            val read = Os.pread(file.fileDescriptor, bytes, position, minOf(128 * 1024, bytes.size - position), position.toLong())
            check(read > 0) { "The edited PDF could not be read" }
            position += read
        }
        return bytes
    } catch (failure: Throwable) {
        bytes.fill(0)
        throw failure
    }
}

private fun pdfTooLarge(vault: Boolean): Nothing = throw StorageException(StorageError.UNSUPPORTED,
    if (vault) "This PDF is too large to edit in memory" else "This PDF is too large to edit")
