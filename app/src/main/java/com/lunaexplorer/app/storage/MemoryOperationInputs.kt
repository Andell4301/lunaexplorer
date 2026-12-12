package com.lunaexplorer.app.storage

import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.RetainedObjects
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageProvider
import com.lunaexplorer.core.VAULT_PROVIDER_PREFIX
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal open class MemoryOperationInputs(
    override val id: String,
    private val label: String,
    private val isUnlocked: (String) -> Boolean = { true },
) : StorageProvider {
    data class Input(val name: String, val mimeType: String, val bytes: ByteArray, val vault: String?)
    private val inputs = mutableMapOf<NodeRef, Input>()
    private val preparing = mutableSetOf<NodeRef>()

    suspend fun <T> withQueuedInput(name: String, mimeType: String, bytes: ByteArray, pending: suspend () -> Set<NodeRef>,
        vault: String? = null, enqueue: suspend (NodeRef) -> T): T =
        withQueuedInputs(listOf(Input(name, mimeType, bytes, vault)), pending) { enqueue(it.single()) }

    // The provider owns and wipes the bytes after the request settles.
    suspend fun <T> withQueuedInputs(batch: List<Input>, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (List<NodeRef>) -> T): T {
        val refs = batch.map { NodeRef(id, UUID.randomUUID().toString()) }
        synchronized(this) {
            if (batch.any { it.vault != null && !isUnlocked(it.vault) }) {
                batch.forEach { it.bytes.fill(0) }
                locked()
            }
            refs.forEachIndexed { index, ref -> inputs[ref] = batch[index] }
            preparing.addAll(refs)
        }
        return try {
            enqueue(refs)
        } finally {
            withContext(NonCancellable) {
                synchronized(this@MemoryOperationInputs) { preparing.removeAll(refs) }
                discardFinished(pending)
            }
        }
    }

    @Synchronized fun revoke(vault: String) {
        val revoked = inputs.filterValues { it.vault == vault }.keys
        for (ref in revoked) inputs.remove(ref)?.bytes?.fill(0)
    }

    suspend fun discardFinished(pending: suspend () -> Set<NodeRef>) {
        val candidates = synchronized(this) { inputs.keys - preparing }
        if (candidates.isEmpty()) return
        val retained = pending()
        synchronized(this) {
            for (ref in candidates - retained) inputs.remove(ref)?.bytes?.fill(0)
        }
    }

    private fun input(ref: NodeRef): Input {
        val input = inputs[ref] ?: throw StorageException(StorageError.NOT_FOUND, "$label export input is unavailable")
        if (input.vault != null && !isUnlocked(input.vault)) locked()
        return input
    }

    override suspend fun stat(ref: NodeRef): Entry = synchronized(this) {
        val input = input(ref)
        Entry(ref, input.name, false, size = input.bytes.size.toLong(), mimeType = input.mimeType,
            capabilities = setOf(Capability.READ))
    }

    override suspend fun openRead(ref: NodeRef): InputStream {
        synchronized(this) { input(ref) }
        return object : InputStream() {
            private var position = 0
            private var closed = false

            private fun bytes(): ByteArray {
                if (closed) throw StorageException(StorageError.IO, "$label input is closed")
                return input(ref).bytes
            }

            override fun read(): Int = synchronized(this@MemoryOperationInputs) {
                val bytes = bytes()
                if (position == bytes.size) -1 else bytes[position++].toInt() and 0xff
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(this@MemoryOperationInputs) {
                if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
                val bytes = bytes()
                if (length == 0) return@synchronized 0
                if (position == bytes.size) return@synchronized -1
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(buffer, offset, position, position + count)
                position += count
                count
            }

            override fun close() {
                synchronized(this@MemoryOperationInputs) { closed = true }
            }
        }
    }

    override suspend fun isDescendant(candidate: NodeRef, ancestor: NodeRef): Boolean = synchronized(this) {
        input(candidate)
        input(ancestor)
        candidate == ancestor
    }

    override fun list(parent: NodeRef, complete: Boolean): Flow<List<Entry>> = unsupported()
    override suspend fun create(parent: NodeRef, name: String, directory: Boolean, mimeType: String): Entry = unsupported()
    override suspend fun delete(ref: NodeRef): Unit = unsupported()
    override suspend fun rename(ref: NodeRef, name: String): Entry = unsupported()
    override suspend fun openWrite(ref: NodeRef): OutputStream = unsupported()
    override suspend fun commit(staged: NodeRef, parent: NodeRef, name: String, replace: Entry?, onRetained: RetainedObjects?): Entry = unsupported()

    private fun unsupported(): Nothing = throw StorageException(StorageError.UNSUPPORTED, "$label export inputs are read-only files")
    private fun locked(): Nothing = throw StorageException(StorageError.DISCONNECTED, "Vault locked")
}

internal class VaultSubtitleInputs(isUnlocked: (String) -> Boolean) :
    MemoryOperationInputs("${VAULT_PROVIDER_PREFIX}subtitle-inputs", "Subtitle", isUnlocked) {
    suspend fun withQueuedSubtitle(vault: String, text: String, pending: suspend () -> Set<NodeRef>,
        enqueue: suspend (NodeRef) -> Unit) =
        withQueuedInput("Subtitles", "text/plain", text.encodeToByteArray(), pending, vault, enqueue)
}
