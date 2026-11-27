package com.lunaexplorer.app.storage

import android.os.SystemClock
import com.lunaexplorer.app.storage.gocryptfs.GocryptfsStorageProvider
import com.lunaexplorer.app.work.VaultTimeoutAlarm
import com.lunaexplorer.app.work.VaultTimeoutAlarm.Registration
import com.lunaexplorer.core.LocalVaultBacking
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageRoot
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class FileVaults internal constructor(
    private val providers: ProviderRegistry,
    private val interrupt: suspend (String) -> Boolean,
    private val notifyTimeout: (String) -> Unit,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
    private val alarm: VaultTimeoutAlarm? = null,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutex = Mutex()
    private val volumes = mutableMapOf<File, GocryptfsStorageProvider>()
    private val _unlocked = MutableStateFlow(emptySet<String>())
    val unlocked = _unlocked.asStateFlow()
    private val _screenshotExceptions = MutableStateFlow(emptySet<String>())
    val screenshotExceptions = _screenshotExceptions.asStateFlow()
    val timeoutMessage = MutableStateFlow<String?>(null)
    private var generation = 0L
    private var timer: Job? = null
    private val reports = mutableMapOf<Registration, Job>()
    @Volatile private var deadline = Long.MAX_VALUE

    fun background(minutes: Int): Unit = synchronized(volumes) {
        _screenshotExceptions.value = emptySet()
        if (deadline != Long.MAX_VALUE) return
        val at = elapsedMillis() + minutes.coerceAtLeast(0) * 60_000L
        deadline = at
        if (_unlocked.value.isNotEmpty()) alarm?.schedule(at, _unlocked.value)
        if (minutes <= 0) expire() else {
            timer = scope.launch(Dispatchers.Main.immediate) {
                delay((at - elapsedMillis()).coerceAtLeast(0))
                synchronized(volumes) { if (deadline == at && elapsedMillis() >= at) expire() }
            }
        }
        Unit
    }

    fun foreground(): Unit = synchronized(volumes) {
        timer?.cancel()
        val now = elapsedMillis()
        val pending = alarm?.pending()
        if (now >= deadline) expire()
        // A fresh process can reach the foreground before Android delivers its overdue alarm.
        if (pending != null && now >= pending.deadline && deadline == Long.MAX_VALUE) reportTimeout(pending)
        if (pending == null || pending !in reports) alarm?.cancel()
        deadline = Long.MAX_VALUE
    }

    private fun expire() = close(null, timedOut = true)

    internal fun onTimeoutAlarm(at: Long, mounts: Set<String>): Job? = synchronized(volumes) {
        val registration = Registration(at, mounts)
        if (alarm?.pending() != registration || elapsedMillis() < at) return null
        reports[registration]?.let { return it }
        if (deadline == at) return expire()
        // A killed process has already lost the keys, but queued work can still belong to its mounts.
        if (deadline != Long.MAX_VALUE || _unlocked.value.isNotEmpty()) return null
        reportTimeout(registration)
    }

    private fun beforeDeadline(): Boolean {
        if (elapsedMillis() < deadline) return true
        // A background reader can wake from device sleep before the main-thread timer.
        synchronized(volumes) {
            if (elapsedMillis() < deadline) return true
            expire()
            return false
        }
    }

    internal suspend fun openedRoot(directory: File): StorageRoot? = withContext(Dispatchers.IO) {
        providers.all.firstNotNullOfOrNull { provider ->
            val backing = (provider as? LocalVaultBacking)?.backingDirectory ?: return@firstNotNullOfOrNull null
            val matches = backing == directory || try { Files.isSameFile(backing.toPath(), directory.toPath()) }
                catch (_: IOException) { false }
            if (matches) provider.roots().singleOrNull() else null
        }
    }

    internal data class Opened(val root: StorageRoot, val newlyOpened: Boolean)

    internal suspend fun open(directory: File, password: ByteArray, create: Boolean,
        acceptConfig: ((ByteArray) -> Boolean)? = null): Opened {
        val requested = synchronized(volumes) { generation }
        val provider = GocryptfsStorageProvider()
        provider.accessAllowed = ::beforeDeadline
        var registered = false
        var reserved: File? = null
        try {
            return withContext(Dispatchers.IO) {
                mutex.withLock {
                    val backing = directory.canonicalFile
                    openedRoot(backing)?.let { return@withLock Opened(it, newlyOpened = false) }
                    check(synchronized(volumes) { backing !in volumes }) { "Vault is locking" }
                    providers.reserveVaultBacking(backing)
                    reserved = backing
                    provider.unlock(backing, password, create)
                    if (acceptConfig != null) {
                        val config = provider.configContents()
                        try { check(acceptConfig(config)) { "Vault configuration changed. Enter the vault password." } }
                        finally { config.fill(0) }
                    }
                    val root = provider.roots().single()
                    currentCoroutineContext().ensureActive()
                    synchronized(volumes) {
                        check(requested == generation && provider.accessAllowed()) { "Vault locked" }
                        providers.register(provider)
                        volumes[backing] = provider
                        _unlocked.value += provider.id
                        registered = true
                        if (deadline != Long.MAX_VALUE) alarm?.schedule(deadline, _unlocked.value)
                    }
                    Opened(root, newlyOpened = true)
                }
            }
        } catch (error: Throwable) {
            if (registered) lock(provider.id)
            else withContext(NonCancellable + Dispatchers.IO) {
                provider.lockAll()
                reserved?.let(providers::releaseVaultBacking)
            }
            throw error
        } finally {
            password.fill(0)
        }
    }

    fun lock(id: String? = null) { close(id, timedOut = false) }

    fun allowScreenshots(id: String, allow: Boolean) {
        synchronized(volumes) {
            if (!allow) _screenshotExceptions.value -= id
            else if (id in _unlocked.value && deadline == Long.MAX_VALUE) _screenshotExceptions.value = setOf(id)
        }
    }

    suspend fun configContents(id: String): ByteArray {
        val provider = synchronized(volumes) { volumes.values.firstOrNull { it.id == id && id in _unlocked.value } }
        return checkNotNull(provider) { "Vault locked" }.configContents()
    }

    private fun close(id: String?, timedOut: Boolean): Job? {
        val closing = synchronized(volumes) {
            if (id == null) generation++
            volumes.filterValues { it.id in _unlocked.value && (id == null || it.id == id) }.also { selected ->
                selected.values.forEach { provider ->
                    provider.accessAllowed = { false }
                    providers.unregister(provider)
                }
                val ids = selected.values.map { it.id }.toSet()
                _screenshotExceptions.value -= ids
                _unlocked.value -= ids
                if (!timedOut && ids.isNotEmpty() && deadline != Long.MAX_VALUE) {
                    if (_unlocked.value.isEmpty()) alarm?.cancel() else alarm?.schedule(deadline, _unlocked.value)
                }
            }
        }
        if (closing.isEmpty()) return null
        for ((backing, provider) in closing) {
            scope.launch {
                provider.lockAll()
                synchronized(volumes) {
                    providers.releaseVaultBacking(backing)
                    volumes.remove(backing, provider)
                }
            }
        }
        val ids = closing.values.map { it.id }.toSet()
        return if (timedOut) reportTimeout(Registration(deadline, ids)) else scope.launch { reportClosed(ids, timedOut = false) }
    }

    private fun reportTimeout(registration: Registration): Job {
        reports[registration]?.let { return it }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                reportClosed(registration.mounts, timedOut = true)
                synchronized(volumes) { if (alarm?.pending() == registration) alarm.cancel() }
            } finally {
                synchronized(volumes) { reports.remove(registration) }
            }
        }
        reports[registration] = job
        job.start()
        return job
    }

    private suspend fun reportClosed(ids: Set<String>, timedOut: Boolean) = coroutineScope {
        val results = ids.map { id ->
            async {
                try { interrupt(id) }
                catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
            }
        }.awaitAll()
        if (timedOut) {
            val message = when {
                true in results -> "Vault timeout expired. File operation interrupted."
                null in results -> "Vault locked. Check the operation queue."
                else -> "Vault locked after timeout."
            }
            timeoutMessage.value = message
            notifyTimeout(message)
        }
    }
}
