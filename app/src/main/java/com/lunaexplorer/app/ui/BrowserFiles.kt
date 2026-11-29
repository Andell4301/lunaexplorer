package com.lunaexplorer.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import androidx.core.content.FileProvider
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.ContentAddressable
import com.lunaexplorer.app.storage.FileFacts
import com.lunaexplorer.app.storage.SqlInput
import com.lunaexplorer.app.storage.SqlPage
import com.lunaexplorer.app.storage.SqliteBrowser
import com.lunaexplorer.app.storage.ViewerFiles
import com.lunaexplorer.app.playback.PlaybackSource
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.channels.SeekableByteChannel
import java.text.DateFormat
import java.util.Date
import java.util.UUID

class BrowserFiles internal constructor(
    private val application: Application,
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<BrowserState>,
    private val resolver: PathResolver,
    private val onChanged: (preserveSelection: Boolean) -> Unit,
    private val showMessage: (String) -> Unit,
) {
    fun measure(refs: List<NodeRef>): Flow<FolderTotals> = graph.sizer.measure(refs)

    // Clipboard reads can arrive long after the handoff, when Luna can no longer start its streaming service.
    fun copyToClipboard(entries: List<Entry>) {
        if (entries.isEmpty()) return
        scope.launch {
            val uris = withContext(Dispatchers.IO) {
                entries.map { entry -> runCatching { clipboardUri(entry.ref) }.getOrNull() }
            }
            if (uris.any { it == null }) {
                showMessage("Only files Android can open by itself go on the clipboard. Share these instead.")
                return@launch
            }
            val types = entries.map { it.mimeType }.distinct().toTypedArray()
            val clip = ClipData(ClipDescription(entries.first().name, types), ClipData.Item(uris.first()))
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            try {
                application.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                showMessage(if (entries.size == 1) "Copied ${entries.first().name} to the clipboard" else "Copied ${entries.size} files to the clipboard")
            } catch (error: Exception) {
                showMessage("The clipboard would not take them: ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    suspend fun commonFolders(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        buildList {
            for (root in _state.value.roots) {
                val path = resolver.pathOf(root.ref) ?: continue
                add(root.title to path)
                if (root.kind != RootKind.INTERNAL) continue
                USUAL_FOLDERS.forEach { name -> if (File(path, name).isDirectory) add(name to "${path.trimEnd('/')}/$name") }
            }
        }
    }

    suspend fun pathRoots(): List<StorageRoot> = withContext(Dispatchers.IO) {
        _state.value.roots.filter { resolver.shownPathOf(it.ref) != null }
    }

    fun destinationRoots(): List<StorageRoot> = _state.value.roots.filter { !it.hidden && !it.readOnly }

    suspend fun folderForSaving(ref: NodeRef): Entry? = withContext(Dispatchers.IO) {
        graph.providers.provider(ref).stat(ref).takeIf { it.directory && Capability.CREATE in it.capabilities }
    }

    internal suspend fun createPickerFolder(parent: NodeRef, name: String): Entry = withContext(Dispatchers.IO) {
        validateName(name)
        val provider = graph.providers.provider(parent)
        val collision = "An item named $name already exists here"
        require(provider.child(parent, name) == null) { collision }
        val request = OperationRequest(type = OperationType.CREATE_FOLDER, destination = parent, name = name,
            conflictPolicy = ConflictPolicy.SKIP)
        graph.queue.enqueue(request, "Create folder $name")
        val rows = graph.database.queue.first { items ->
            items.none { it.id == request.id && (it.status == "QUEUED" || it.status == "RUNNING") }
        }
        val result = checkNotNull(rows.find { it.id == request.id }) { "Folder creation result is unavailable" }
        check(result.status == "SUCCEEDED") {
            if (result.status == "FAILED") result.results.lastOrNull() ?: result.detail else result.detail
        }
        // CREATE_FOLDER journals the new directory as its only artifact. A skipped collision has none.
        val created = checkNotNull(result.artifacts.singleOrNull()) { collision }
        provider.stat(created)
    }

    suspend fun createClipFile(): File {
        var created: File? = null
        try {
            return withContext(Dispatchers.IO) { graph.clipFiles.create().also { created = it } }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { created?.delete() }
            throw error
        }
    }

    suspend fun saveClip(file: File, destination: NodeRef, name: String, vaultConfirmed: Boolean = false): String = withContext(Dispatchers.IO) {
        validateName(name)
        require(!destination.isVaultEntry || vaultConfirmed) { "Confirm the transfer into the vault" }
        requireNotNull(folderForSaving(destination)) { "This folder is read-only" }
        ensureActive()
        val (queuedFile, source) = graph.clipFiles.take(file)
        val request = OperationRequest(type = OperationType.MOVE, sources = listOf(source), destination = destination, name = name,
            vaultConfirmed = vaultConfirmed)
        withContext(NonCancellable) {
            try {
                graph.queue.enqueue(request, "Save clip $name")
            } catch (cancelled: CancellationException) {
                if (graph.database.request(request.id) == null) queuedFile.delete()
                throw cancelled
            } catch (error: Exception) {
                if (graph.database.request(request.id) == null) {
                    queuedFile.delete()
                    throw error
                }
            }
        }
        request.id
    }

    internal suspend fun saveSubtitle(text: String, destination: NodeRef, name: String, sourceVault: String?,
        vaultConfirmed: Boolean): String = withContext(Dispatchers.IO) {
        checkSubtitleDestination(destination, name, sourceVault, vaultConfirmed)
        val id = UUID.randomUUID().toString()
        val enqueue: suspend (NodeRef) -> Unit = { source ->
            // The queued input has its own provider, but closing the original vault must stop the copy.
            queueSubtitle(OperationRequest(id = id, type = OperationType.COPY, sources = listOf(source), destination = destination,
                name = name, vaultConfirmed = vaultConfirmed || sourceVault != null, retryVaults = setOfNotNull(sourceVault)))
        }
        if (sourceVault == null) graph.incoming.withQueuedSubtitle(text, graph.database::pendingSources, enqueue)
        else graph.vaultSubtitleInputs.withQueuedSubtitle(sourceVault, text, graph.database::pendingSources, enqueue)
        id
    }

    internal suspend fun saveSubtitleFile(entry: Entry, destination: NodeRef, name: String,
        vaultConfirmed: Boolean): String = withContext(Dispatchers.IO) {
        require(entry.ref.provider != graph.incoming.id && !entry.directory && Capability.READ in entry.capabilities)
        val sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
        checkSubtitleDestination(destination, name, sourceVault, vaultConfirmed)
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(entry.ref), destination = destination,
            name = name, vaultConfirmed = vaultConfirmed)
        queueSubtitle(request)
        request.id
    }

    private suspend fun checkSubtitleDestination(destination: NodeRef, name: String, sourceVault: String?, vaultConfirmed: Boolean) {
        validateName(name)
        val destinationVault = destination.provider.takeIf { destination.isVaultEntry }
        require(sourceVault == destinationVault || vaultConfirmed) { "Confirm the vault transfer" }
        check(sourceVault == null || sourceVault in graph.fileVaults.unlocked.value) { "Vault locked" }
        requireNotNull(folderForSaving(destination)) { "This folder is read-only" }
        val path = (graph.providers.provider(destination) as? PathAddressable)?.pathOf(destination)
        require(path == null || !graph.incoming.ownsDirectory(path)) { "Choose a folder outside Luna’s temporary files" }
    }

    private suspend fun queueSubtitle(request: OperationRequest) {
        try {
            graph.queue.enqueue(request, "Save ${request.name}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (graph.database.request(request.id) == null) throw error
        }
    }

    internal suspend fun chooserEntries(ref: NodeRef, hidden: Boolean, includeFiles: Boolean): List<Entry> = withContext(Dispatchers.IO) {
        val found = ArrayList<Entry>()
        graph.providers.provider(ref).list(ref).collect { batch ->
            batch.filterTo(found) { (includeFiles || it.directory) && (hidden || !it.hidden) }
        }
        found.sortedWith(NaturalOrder)
    }

    suspend fun shownPathOf(ref: NodeRef): String? = withContext(Dispatchers.IO) { resolver.shownPathOf(ref) }

    private fun clipboardUri(ref: NodeRef): Uri? {
        if (ref.isVaultEntry) return null
        val provider = graph.providers.provider(ref)
        (provider as? PathAddressable)?.pathOf(ref)?.let { path ->
            return FileProvider.getUriForFile(application, "${application.packageName}.files", File(path))
        }
        return (provider as? ContentAddressable)?.contentUri(ref)
    }

    /** The viewer owns this temporary file and deletes it when it closes. */
    suspend fun stageForViewer(entry: Entry, limit: Long, tooLarge: String = ViewerFiles.TOO_LARGE): Result<File> =
        ViewerFiles.stage(application.cacheDir, graph.providers.provider(entry.ref), entry, limit, tooLarge)

    /** Null where this storage only streams [entry]. The caller closes the channel. */
    suspend fun openChannel(entry: Entry): SeekableByteChannel? = graph.providers.provider(entry.ref).openChannel(entry.ref)

    internal suspend fun vaultPdf(entry: Entry) = ViewerFiles.vaultPdf(graph.providers.provider(entry.ref), entry)

    fun overNetwork(entry: Entry): Boolean = Feature.NETWORK in graph.providers.provider(entry.ref).features

    suspend fun readBytes(entry: Entry, limit: Long): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val size = entry.size
            if (size != null && size > limit) {
                throw StorageException(StorageError.UNSUPPORTED,
                    "This file is ${formatSize(size)}, too large to open here. Open it with another app instead.")
            }
            val bytes = graph.providers.provider(entry.ref).openRead(entry.ref).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limit) {
                        throw StorageException(StorageError.UNSUPPORTED, "This file is too large to open here")
                    }
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            }
            Result.success(bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            Result.failure(error)
        }
    }

    /** Stages text in a sibling file before replacing the original to avoid truncation on write failure. */
    fun writeText(entry: Entry, content: String, onResult: (Result<Entry>) -> Unit) {
        scope.launch {
            val result = try {
                val saved = withContext(Dispatchers.IO) {
                    graph.providers.protectVaultBacking(entry.ref)
                    val provider = graph.providers.provider(entry.ref)
                    val parent = provider.parentOf(entry.ref)
                        ?: throw StorageException(StorageError.UNSUPPORTED, "This storage does not expose the containing folder")
                    // Same staging-name pattern as file operations. SAF providers may append a MIME
                    // extension, which only a staging name can tolerate.
                    val staging = ".luna-${UUID.randomUUID().toString().take(12)}-${UUID.randomUUID()}.partial"
                    val staged = provider.create(parent, staging, directory = false, mimeType = entry.mimeType)
                    try {
                        provider.openWrite(staged.ref).use { it.write(content.toByteArray(Charsets.UTF_8)) }
                        provider.commit(staged.ref, parent, entry.name, entry)
                    } catch (error: Throwable) {
                        withContext(NonCancellable) { runCatching { provider.delete(staged.ref) } }
                        throw error
                    }
                }
                Result.success(saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            // The commit can change the file's ref and version, so the caller must keep the returned entry.
            // onResult runs outside the try: a throwing callback is not a write failure.
            onResult(result)
            if (result.isSuccess) onChanged(true)
        }
    }

    fun createTextFile(name: String, content: String = "") {
        val destination = _state.value.location?.ref ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    graph.providers.protectVaultBacking(destination)
                    val provider = graph.providers.provider(destination)
                    val created = provider.create(destination, name, directory = false,
                        mimeType = "text/plain")
                    if (content.isNotEmpty()) {
                        provider.openWrite(created.ref).use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    }
                }
                onChanged(false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                showMessage(error.message ?: "The file could not be created")
            }
        }
    }

    internal fun playbackSource(entry: Entry): PlaybackSource = PlaybackSource.create(application, graph.providers, entry)

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB")
        var value = bytes.toDouble() / 1024
        var index = 0
        while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
        return "%.1f %s".format(value, units[index])
    }

    suspend fun facts(entry: Entry): FileFacts = graph.inspector.inspect(entry)

    fun digestsFor(entry: Entry): Flow<DigestProgress> = graph.digests.compute(entry.ref, totalBytes = entry.size)

    fun setModified(entry: Entry, epochMillis: Long, onResult: (String) -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { graph.providers.protectVaultBacking(entry.ref) }
                val stored = graph.inspector.setModified(entry.ref, epochMillis)
                onResult(if (stored == epochMillis) "Modification time updated"
                    else "Stored as ${DateFormat.getDateTimeInstance().format(Date(stored))}; " +
                        "this filesystem rounds timestamps")
                onChanged(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                onResult(error.message ?: "The modification time could not be changed")
            }
        }
    }

    suspend fun currentCapabilities(entry: Entry): Set<Capability> = withContext(Dispatchers.IO) {
        try {
            graph.providers.provider(entry.ref).stat(entry.ref).capabilities
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            entry.capabilities
        }
    }

    fun absolutePathOf(entry: Entry): String? = resolver.pathOf(entry.ref)

    suspend fun openSqliteForEditing(browser: SqliteBrowser, entry: Entry, path: String): SqliteBrowser.Handle {
        var opened: SqliteBrowser.Handle? = null
        try {
            withContext(Dispatchers.IO) { graph.providers.protectVaultBacking(entry.ref) }
            return sqliteMutation(mayWrite = true) {
                browser.open(path, forWriting = true).also { opened = it }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { opened?.close() }
            throw error
        }
    }

    suspend fun updateSqliteCell(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        column: String,
        identity: String,
        value: String?,
        type: Int,
    ): Result<Unit> = sqliteMutation(handle.writable) {
        browser.updateCell(handle, table, column, identity, value, type)
    }

    suspend fun insertSqliteRow(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        values: Map<String, SqlInput>,
    ): Result<Unit> = sqliteMutation(handle.writable) {
        browser.insertRow(handle, table, values)
    }

    suspend fun deleteSqliteRow(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        identity: String,
    ): Result<Unit> = sqliteMutation(handle.writable) {
        browser.deleteRow(handle, table, identity)
    }

    suspend fun executeSqlite(browser: SqliteBrowser, handle: SqliteBrowser.Handle, sql: String): Result<SqlPage> =
        sqliteMutation(handle.writable) { browser.execute(handle, sql) }

    private suspend fun <T> sqliteMutation(mayWrite: Boolean, block: suspend () -> T): T {
        try {
            return block()
        } finally {
            // SQLite may commit changes before an error or cancellation reaches the caller.
            if (mayWrite) withContext(NonCancellable + Dispatchers.Main.immediate) { onChanged(true) }
        }
    }

    fun canEditTags(entry: Entry) = graph.inspector.canEditTags(entry)
    suspend fun readTags(entry: Entry): List<EditableTag> = graph.inspector.readTags(entry)

    fun writeTags(entry: Entry, values: Map<String, String>, onDone: () -> Unit) {
        scope.launch {
            val result = graph.inspector.writeTags(entry, values)
            when {
                result == null -> showMessage("Tags can only be written to a real file")
                result.isSuccess -> { showMessage("Tags saved"); onChanged(false) }
                else -> showMessage("Could not save tags: ${result.exceptionOrNull()?.message}")
            }
            onDone()
        }
    }

    private companion object {
        val USUAL_FOLDERS = listOf("Download", "Documents", "DCIM", "Pictures", "Music", "Movies")
    }
}
