package com.lunaexplorer.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.isVaultEntry
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VaultShares(private val context: Context, private val providers: ProviderRegistry,
    private val now: () -> Long = SystemClock::elapsedRealtime) {
    private class Grant(val entry: Entry, val channel: SeekableByteChannel, val size: Long) {
        @Volatile var valid = true
        var readers = 0
        var expires = Long.MAX_VALUE
        var timer: Job? = null

        fun checkOpen() {
            if (!valid || !channel.isOpen) throw FileNotFoundException("Vault share expired")
        }

        @Synchronized fun read(offset: Long, count: Int, bytes: ByteArray): Int {
            checkOpen()
            if (offset >= size) return 0
            channel.position(offset)
            val target = ByteBuffer.wrap(bytes, 0, minOf(count.toLong(), size - offset).toInt())
            while (target.hasRemaining()) {
                checkOpen()
                if (channel.read(target) <= 0) throw FileNotFoundException("Vault file changed")
            }
            checkOpen()
            return target.position()
        }
    }

    private val grants = mutableMapOf<Uri, Grant>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun create(entry: Entry): Uri = create(listOf(entry)).single()

    fun createPrepared(entry: Entry, channel: SeekableByteChannel): Uri {
        val uri = Uri.Builder().scheme("content").authority("${context.packageName}.stream")
            .appendPath(UUID.randomUUID().toString()).build()
        try {
            require(entry.ref.isVaultEntry && !entry.directory && Capability.READ in entry.capabilities)
            val provider = providers.provider(entry.ref)
            val size = channel.size()
            synchronized(grants) {
                if (providers.provider(entry.ref) !== provider) throw FileNotFoundException("Vault locked")
                val grant = Grant(entry.copy(size = size), channel, size)
                grants[uri] = grant
                expireWhenIdle(uri, grant)
            }
            return uri
        } catch (error: Throwable) {
            revoke(uri)
            channel.close()
            throw error
        }
    }

    suspend fun create(entries: List<Entry>): List<Uri> {
        val uris = ArrayList<Uri>(entries.size)
        try {
            withContext(Dispatchers.IO) {
                for (entry in entries) {
                    ensureActive()
                    require(entry.ref.isVaultEntry && !entry.directory && Capability.READ in entry.capabilities)
                    val uri = Uri.Builder().scheme("content").authority("${context.packageName}.stream")
                        .appendPath(UUID.randomUUID().toString()).build()
                    uris.add(uri)
                    pin(uri, entry)
                }
                synchronized(grants) {
                    for (uri in uris) expireWhenIdle(uri, lookup(uri))
                }
            }
            return uris
        } catch (error: Throwable) {
            uris.forEach(::revoke)
            throw error
        }
    }

    private suspend fun pin(uri: Uri, entry: Entry) {
        val provider = providers.provider(entry.ref)
        suspend fun checkVersion() {
            if (entry.version == null || provider.stat(entry.ref).version != entry.version) {
                throw FileNotFoundException("Vault file changed. Select it again.")
            }
        }
        checkVersion()
        // Pin the handle before handing out a URI. The original path may later name a different file.
        val channel = provider.openChannel(entry.ref) ?: throw FileNotFoundException("Cannot share this vault file")
        try {
            checkVersion()
            val grant = Grant(entry, channel, channel.size())
            synchronized(grants) {
                if (providers.provider(entry.ref) !== provider) throw FileNotFoundException("Vault locked")
                grants[uri] = grant
            }
        } catch (error: Throwable) {
            channel.close()
            throw error
        }
    }

    private fun expireWhenIdle(uri: Uri, grant: Grant) {
        val timeout = ExternalStreamLeases.HANDOFF_TIMEOUT_MS
        grant.expires = now() + timeout
        grant.timer = scope.launch {
            delay(timeout)
            synchronized(grants) {
                if (grants[uri] === grant && now() >= grant.expires) revoke(uri)
            }
        }
    }

    private fun lookup(uri: Uri): Grant = synchronized(grants) {
        val grant = grants[uri] ?: throw FileNotFoundException("Vault share expired")
        if (now() >= grant.expires) {
            revoke(uri)
            throw FileNotFoundException("Vault share expired")
        }
        grant.checkOpen()
        grant
    }

    fun entry(uri: Uri): Entry = lookup(uri).entry

    fun revoke(uri: Uri) {
        val grant = synchronized(grants) {
            grants.remove(uri)?.also { it.valid = false; it.timer?.cancel() }
        } ?: return
        scope.launch {
            try { grant.channel.close() } catch (_: IOException) { }
            try { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: SecurityException) { }
        }
    }

    fun revokeMount(id: String) = synchronized(grants) {
        grants.filterValues { it.entry.ref.provider == id }.keys.forEach(::revoke)
    }

    fun open(uri: Uri, handler: Handler): ParcelFileDescriptor {
        val grant = synchronized(grants) {
            lookup(uri).also {
                it.readers++
                it.expires = Long.MAX_VALUE
                it.timer?.cancel()
            }
        }
        val released = AtomicBoolean()
        fun finished() {
            if (!released.compareAndSet(false, true)) return
            synchronized(grants) {
                if (--grant.readers == 0 && grants[uri] === grant) expireWhenIdle(uri, grant)
            }
        }
        try {
            val callback = object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long {
                    if (released.get()) throw ErrnoException("size", OsConstants.EBADF)
                    return try { grant.checkOpen(); grant.size }
                        catch (_: IOException) { throw ErrnoException("size", OsConstants.EBADF) }
                }

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    if (released.get()) throw ErrnoException("read", OsConstants.EBADF)
                    return try { grant.read(offset, size, data) }
                        catch (_: IOException) { throw ErrnoException("read", OsConstants.EIO) }
                }

                override fun onRelease() = finished()
            }
            val storage = context.getSystemService(StorageManager::class.java)
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
        } catch (error: Throwable) {
            finished()
            throw error
        }
    }
}
