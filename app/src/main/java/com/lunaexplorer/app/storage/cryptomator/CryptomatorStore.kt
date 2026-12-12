package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.InputStream
import java.io.OutputStream

internal data class CipherEntry(
    val name: String, val directory: Boolean, val size: Long?, val modified: Long?, val version: String? = null,
)

internal abstract class VaultOutputStream : OutputStream() {
    abstract fun abort()
}

internal interface CryptomatorStore : AutoCloseable {
    val writable: Boolean
    val atomicReplace: Boolean get() = true
    val movable: Boolean
    val movableDirectories: Boolean get() = movable
    val stageWrappers: Boolean get() = movableDirectories
    fun list(path: String): List<CipherEntry>
    fun listFolder(path: String): List<CipherEntry> {
        if (stat(path)?.directory != true) throw StorageException(StorageError.NOT_FOUND, "Vault folder unavailable")
        return list(path)
    }
    fun stat(path: String): CipherEntry?
    fun read(path: String, offset: Long = 0, length: Long? = null, expectedVersion: String? = null): InputStream
    fun readWhole(path: String, size: Long, expectedVersion: String?): InputStream = read(path, 0L, size, expectedVersion)
    fun mkdir(path: String)
    fun write(path: String, replace: Boolean, expectedVersion: String? = null): VaultOutputStream
    fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
        if (expectedVersion == null) throw StorageException(StorageError.CONFLICT, "Vault file version unavailable")
        return write(path, true, expectedVersion)
    }
    fun delete(path: String, directory: Boolean, expectedVersion: String? = null)
    fun move(from: String, to: String, directory: Boolean = false)
}
