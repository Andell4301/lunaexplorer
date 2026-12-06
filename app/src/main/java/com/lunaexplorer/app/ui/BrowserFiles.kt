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
import com.lunaexplorer.app.storage.EDIT_PDF_MIME
import com.lunaexplorer.app.storage.FileFacts
import com.lunaexplorer.app.storage.MediaMetadataFormat
import com.lunaexplorer.app.storage.MetadataMemoryChannel
import com.lunaexplorer.app.storage.PDF_EDIT_FILE_LIMIT
import com.lunaexplorer.app.storage.PDF_EDIT_MEMORY_LIMIT
import com.lunaexplorer.app.storage.PdfEditOutput
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfEditSource
import com.lunaexplorer.app.storage.PdfMergeWriter
import com.lunaexplorer.app.storage.PreparedMetadataShare
import com.lunaexplorer.app.storage.ShareStream
import com.lunaexplorer.app.storage.SqlInput
import com.lunaexplorer.app.storage.SqlPage
import com.lunaexplorer.app.storage.SqliteBrowser
import com.lunaexplorer.app.storage.ViewerFiles
import com.lunaexplorer.app.storage.anonymousPdfEditFile
import com.lunaexplorer.app.storage.fileShareChooser
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.app.storage.readAnonymousPdf
import com.lunaexplorer.app.storage.writeEditedPdf
import com.lunaexplorer.app.playback.PlaybackSource
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.text.DateFormat
import java.util.Date
import java.util.UUID

class BrowserFiles internal constructor(
    private val application: Application,
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<BrowserState>,
    private val resolver: PathResolver,
    private val onChanged: (ref: NodeRef?, preserveSelection: Boolean) -> Unit,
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

    internal suspend fun canCopyToClipboard(entries: List<Entry>): Boolean = withContext(Dispatchers.IO) {
        entries.isNotEmpty() && entries.all { entry ->
            ensureActive()
            try {
                !entry.directory && Capability.READ in entry.capabilities && clipboardUri(entry.ref) != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                false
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
        checkSaveDestination(destination, name, sourceVault, vaultConfirmed)
        val id = UUID.randomUUID().toString()
        val enqueue: suspend (NodeRef) -> Unit = { source ->
            // The queued input has its own provider, but closing the original vault must stop the copy.
            enqueueCopy(OperationRequest(id = id, type = OperationType.COPY, sources = listOf(source), destination = destination,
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
        checkSaveDestination(destination, name, sourceVault, vaultConfirmed)
        val request = OperationRequest(type = OperationType.COPY, sources = listOf(entry.ref), destination = destination,
            name = name, vaultConfirmed = vaultConfirmed)
        enqueueCopy(request)
        request.id
    }

    internal suspend fun checksumManifestBase(entries: List<Entry>): NodeRef = withContext(Dispatchers.IO) {
        val first = entries.first()
        if (entries.size == 1 && first.directory) return@withContext first.ref
        require(entries.all { it.ref.provider == first.ref.provider }) { "Select items from one folder" }
        val provider = graph.providers.provider(first.ref)
        val parent = requireNotNull(provider.parentOf(first.ref)) { "Choose items in a folder" }
        require(entries.drop(1).all { provider.parentOf(it.ref) == parent }) { "Select items from one folder" }
        parent
    }

    internal suspend fun saveChecksumManifest(entries: List<Entry>, base: NodeRef, destination: NodeRef, name: String,
        confirmed: Boolean): String {
        require(isChecksumManifest(name)) { "Use a .sha256 file name" }
        return queueEditedCopy(entries.first(), destination, name, confirmed, askOnExisting = true) { privateVault, enqueue ->
            val selected = entries.takeUnless { it.singleOrNull()?.directory == true }
            val manifests = Sha256Manifest(graph.providers)
            if (privateVault == null) {
                graph.incoming.withGeneratedChecksumManifest(graph.database::pendingSources, enqueue) {
                    manifests.write(base, selected, it, destination to name)
                }
            } else {
                val buffer = VaultImageBuffer(Sha256Manifest.MAX_BYTES, "Checksum manifest is too large")
                val bytes = try {
                    manifests.write(base, selected, buffer, destination to name)
                    currentCoroutineContext().ensureActive()
                    buffer.toByteArray()
                } finally {
                    buffer.clear()
                }
                graph.vaultChecksumInputs.withQueuedInput(name, "text/plain", bytes, graph.database::pendingSources,
                    privateVault, enqueue)
            }
        }
    }

    internal suspend fun checksumManifestParent(entry: Entry): NodeRef? = withContext(Dispatchers.IO) {
        graph.providers.provider(entry.ref).parentOf(entry.ref)
    }

    internal suspend fun verifyChecksumManifest(entry: Entry, base: NodeRef): List<ChecksumResult> = withContext(Dispatchers.IO) {
        Sha256Manifest(graph.providers).verify(entry.ref, base)
    }

    internal suspend fun manifestFileChecksums(entry: Entry): List<ManifestChecksum> = withContext(Dispatchers.IO) {
        Sha256Manifest(graph.providers).fileChecksums(entry.ref)
    }

    internal suspend fun verifyManifestFile(file: NodeRef, expected: ManifestChecksum): ChecksumResult = withContext(Dispatchers.IO) {
        Sha256Manifest(graph.providers).verifyFile(file, expected)
    }

    internal suspend fun saveEditedPhoto(source: Entry, destination: NodeRef, name: String, mimeType: String,
        confirmed: Boolean, encode: suspend (OutputStream, checkCancelled: () -> Unit) -> Unit): String =
        queueEditedCopy(source, destination, name, confirmed) { privateVault, enqueue ->
            val context = currentCoroutineContext()
            if (privateVault == null) {
                graph.incoming.withGeneratedImage(mimeType, graph.database::pendingSources, enqueue) {
                    encode(it, context::ensureActive)
                }
            } else {
                val buffer = VaultImageBuffer()
                val bytes = try {
                    encode(buffer, context::ensureActive)
                    context.ensureActive()
                    buffer.toByteArray()
                } finally {
                    buffer.clear()
                }
                graph.vaultImageInputs.withQueuedInput(name, mimeType, bytes, graph.database::pendingSources, privateVault, enqueue)
            }
        }

    internal suspend fun saveEditedPdf(source: PdfEditSource, destination: NodeRef, name: String, plan: PdfEditPlan,
        password: String? = null, confirmed: Boolean = false, replaceOriginal: Boolean = false): String {
        val expected = if (replaceOriginal) {
            require(destination == source.replacementFolder && name == source.entry.name) { "Choose Save a copy" }
            source.revision
        } else null
        return queueGeneratedPdf(source.entry, destination, name, confirmed, expected) { output, cancel ->
            writeEditedPdf(source.openDescriptor(), output, plan, password, cancel)
        }
    }

    internal suspend fun saveMergedPdf(entries: List<Entry>, destination: NodeRef, name: String, confirmed: Boolean): String {
        require(canMergePdfs(entries)) { "Select two or more readable PDFs from at most one vault." }
        val source = entries.firstOrNull { it.ref.isVaultEntry } ?: entries.first()
        return queueGeneratedPdf(source, destination, name, confirmed) { output, cancel ->
            val limit = if (source.ref.isVaultEntry || destination.isVaultEntry) PDF_EDIT_MEMORY_LIMIT else PDF_EDIT_FILE_LIMIT
            PdfMergeWriter(cancel).use { merger ->
                var totalSize = 0L
                for (entry in entries) {
                    cancel()
                    try {
                        withPdfEditingSource(entry) { prepared ->
                            totalSize += prepared.size
                            require(totalSize <= limit) { "The PDFs are too large to merge." }
                            merger.append(prepared.openDescriptor())
                        }
                    } catch (error: Exception) {
                        cancel()
                        throw IOException("${entry.name}: ${error.message ?: "Could not read this PDF"}", error)
                    }
                }
                merger.writeTo(output)
            }
        }
    }

    internal suspend fun queueGeneratedPdf(source: Entry, destination: NodeRef, name: String, confirmed: Boolean,
        expected: ExpectedReplacement? = null, write: suspend (PdfEditOutput, () -> Unit) -> Unit): String = try {
        queueEditedCopy(source, destination, name, confirmed, expected) { privateVault, enqueue ->
            val cancel = currentCoroutineContext()::ensureActive
            if (privateVault == null) {
                graph.incoming.withGeneratedPdf(graph.database::pendingSources, enqueue) { file ->
                    write(PdfEditOutput(file, PDF_EDIT_FILE_LIMIT), cancel)
                }
            } else {
                val bytes = anonymousPdfEditFile().use { file ->
                    write(PdfEditOutput(file, PDF_EDIT_MEMORY_LIMIT), cancel)
                    readAnonymousPdf(file, cancel)
                }
                graph.vaultImageInputs.withQueuedInput(name, EDIT_PDF_MIME, bytes, graph.database::pendingSources, privateVault, enqueue)
            }
        }
    } catch (error: LinkageError) {
        currentCoroutineContext().ensureActive()
        throw IOException("The PDF engine is unavailable.", error)
    } catch (error: OutOfMemoryError) {
        currentCoroutineContext().ensureActive()
        throw IOException("The PDF is too large to process.", error)
    }

    internal suspend fun withPhotoMetadata(entry: Entry,
        use: suspend (PhotoMetadataDocument, verifySource: suspend () -> Unit) -> Unit) {
        val format = requireNotNull(metadataFormat(entry)?.photo)
        withMetadataSource(entry) { channel, verify ->
            val cancel = currentCoroutineContext()::ensureActive
            val document = withContext(Dispatchers.IO) {
                PhotoMetadataDocument.read(format, channel, cancel).also { it.values }
            }
            withContext(Dispatchers.IO) { verify() }
            use(document, verify)
        }
    }

    internal suspend fun saveCleanMedia(entry: Entry, destination: NodeRef, name: String, confirmed: Boolean): String {
        val format = requireNotNull(metadataFormat(entry))
        return saveEditedPhoto(entry, destination, name, format.mimeType, confirmed) { output, cancel ->
            writeCleanMedia(entry, format, output, cancel)
        }
    }

    internal suspend fun prepareMetadataShare(entries: List<Entry>): PreparedMetadataShare {
        require(entries.isNotEmpty())
        var directory: File? = null
        val vaultUris = mutableListOf<Uri>()
        val discard = {
            vaultUris.forEach(graph.vaultShares::revoke)
            directory?.deleteRecursively()
            Unit
        }
        try {
            return withContext(Dispatchers.IO) {
                val cancel = currentCoroutineContext()::ensureActive
                if (entries.any { !it.ref.isVaultEntry }) directory = graph.metadataShares.create()
                var vaultBytesLeft = VAULT_MEDIA_BYTES
                val streams = entries.mapIndexed { index, entry ->
                    cancel()
                    val format = requireNotNull(metadataFormat(entry)) { "Choose media that Luna can clean" }
                    val exportedEntry = entry.copy(mimeType = format.mimeType)
                    if (entry.ref.isVaultEntry) {
                        val buffer = VaultImageBuffer(vaultBytesLeft, "The selected vault files are too large to share in memory")
                        val bytes = try {
                            writeCleanMedia(entry, format, buffer, cancel)
                            cancel()
                            buffer.toByteArray()
                        } finally { buffer.clear() }
                        vaultBytesLeft -= bytes.size
                        val uri = graph.vaultShares.createPrepared(exportedEntry, MetadataMemoryChannel(bytes))
                        vaultUris += uri
                        ShareStream(exportedEntry, uri)
                    } else {
                        val file = File(requireNotNull(directory), "$index.${format.extension}")
                        file.outputStream().buffered().use { writeCleanMedia(entry, format, it, cancel) }
                        graph.metadataShares.stream(exportedEntry, file)
                    }
                }
                cancel()
                check(entries.none { it.ref.isVaultEntry && it.ref.provider !in graph.fileVaults.unlocked.value }) { "Vault locked" }
                directory?.let(graph.metadataShares::expire)
                PreparedMetadataShare(fileShareChooser(streams), discard)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { discard() }
            throw error
        }
    }

    private suspend fun writeCleanMedia(entry: Entry, format: MediaMetadataFormat, output: OutputStream, cancel: () -> Unit) {
        withMetadataSource(entry) { source, verify ->
            verify()
            val photo = format.photo
            if (photo != null) {
                PhotoMetadataDocument.read(photo, source, cancel).write(output,
                    PhotoMetadataChanges(clearAll = true, clearColorProfile = true), cancel)
            } else {
                IsoVideoMetadata.strip(source, output, cancel)
            }
            verify()
        }
    }

    private suspend fun <T> withMetadataSource(entry: Entry,
        use: suspend (SeekableByteChannel, verify: suspend () -> Unit) -> T): T {
        val provider = graph.providers.provider(entry.ref)
        val context = currentCoroutineContext()
        var staged: File? = null
        var channel: SeekableByteChannel? = null
        try {
            val before = withContext(Dispatchers.IO) {
                val current = provider.stat(entry.ref)
                require(!current.directory && Capability.READ in current.capabilities) { "Choose a readable file" }
                val remote = graph.thumbnails.networkOf(entry.ref) != null
                val budget = if (remote) ReadBudget(MEDIA_STAGE_BYTES + 1, context::ensureActive) else null
                channel = when {
                    budget == null -> provider.openChannel(entry.ref)
                    entry.ref.isVaultEntry -> (provider as? BudgetedReads)?.openChannel(entry.ref, budget)
                    else -> null
                }
                if (channel == null && entry.ref.isVaultEntry) {
                    channel = MetadataMemoryChannel(readBytes(current, VAULT_MEDIA_BYTES.toLong(), budgetNetwork = true).getOrThrow())
                } else if (channel == null) {
                    val copy = ViewerFiles.stage(application.cacheDir, provider, current, MEDIA_STAGE_BYTES,
                        "This file is too large to prepare", budget).getOrThrow()
                    staged = copy
                    channel = Files.newByteChannel(copy.toPath())
                }
                current
            }
            val source = requireNotNull(channel)
            val length = withContext(Dispatchers.IO) { source.size() }
            suspend fun verify() {
                val after = provider.stat(entry.ref)
                if (before.size != after.size || before.modified != after.modified || before.version != after.version ||
                    source.size() != length || before.size?.let { it != length } == true) {
                    throw StorageException(StorageError.CONFLICT, "This file changed while it was open")
                }
            }
            return use(source, ::verify)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { channel?.close() } finally { staged?.delete() }
            }
        }
    }

    private suspend fun queueEditedCopy(source: Entry, destination: NodeRef, name: String, confirmed: Boolean,
        expectedReplacement: ExpectedReplacement? = null, askOnExisting: Boolean = false,
        prepare: suspend (String?, suspend (NodeRef) -> Unit) -> Unit): String = withContext(Dispatchers.IO) {
        val sourceVault = source.ref.provider.takeIf { source.ref.isVaultEntry }
        val destinationVault = destination.provider.takeIf { destination.isVaultEntry }
        val privateVault = sourceVault ?: destinationVault
        checkSaveDestination(destination, name, sourceVault, confirmed)
        require(privateVault == null || destination.provider != graph.insideArchives.id) {
            "Choose a folder outside the archive"
        }
        if (!askOnExisting || expectedReplacement != null) {
            val existing = graph.providers.provider(destination).child(destination, name)
            if (expectedReplacement == null) {
                require(existing == null) { "An item named $name already exists here" }
            } else if (existing == null || !expectedReplacement.matches(existing)) {
                throw StorageException(StorageError.CONFLICT, "The original file changed while it was open. Save a copy or reopen it.")
            }
        }
        val id = UUID.randomUUID().toString()
        prepare(privateVault) { input ->
            enqueueCopy(OperationRequest(id = id, type = OperationType.COPY, sources = listOf(input),
                destination = destination, name = name, vaultConfirmed = privateVault != null,
                retryVaults = setOfNotNull(privateVault), expectedReplacement = expectedReplacement,
                conflictPolicy = if (expectedReplacement == null) ConflictPolicy.ASK else ConflictPolicy.REPLACE))
        }
        id
    }

    private suspend fun checkSaveDestination(destination: NodeRef, name: String, sourceVault: String?, vaultConfirmed: Boolean) {
        validateName(name)
        val destinationVault = destination.provider.takeIf { destination.isVaultEntry }
        require(sourceVault == destinationVault || vaultConfirmed) { "Confirm the vault transfer" }
        check(sourceVault == null || sourceVault in graph.fileVaults.unlocked.value) { "Vault locked" }
        requireNotNull(folderForSaving(destination)) { "This folder is read-only" }
        val path = (graph.providers.provider(destination) as? PathAddressable)?.pathOf(destination)
        require(path == null || !graph.incoming.ownsDirectory(path)) { "Choose a folder outside Luna’s temporary files" }
    }

    private suspend fun enqueueCopy(request: OperationRequest) {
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

    internal suspend fun stagePhotoForEditor(entry: Entry): Result<File> {
        val limit = 1024L * 1024 * 1024
        val context = currentCoroutineContext()
        val budget = if (graph.thumbnails.networkOf(entry.ref) != null) ReadBudget(limit + 1) { context.ensureActive() } else null
        return ViewerFiles.stage(application.cacheDir, graph.providers.provider(entry.ref), entry, limit,
            "This photo is too large to open", budget)
    }

    internal suspend fun withPsdDocument(entry: Entry,
        use: suspend (PsdDocument, prepareComposite: suspend () -> Unit, verifyUnchanged: suspend () -> Unit) -> Unit) = coroutineScope {
        val limit = Int.MAX_VALUE.toLong()
        val memoryLimit = 64L * 1024 * 1024
        val tooLarge = "This PSD is too large to open"
        val session = currentCoroutineContext()
        val provider = graph.providers.provider(entry.ref)
        val changed = "This PSD changed while it was open"
        var staged: File? = null
        var channel: SeekableByteChannel? = null
        var memory: ByteArray? = null
        var openedEntry: Entry? = null
        var openedLength: Long? = null
        var composite: SeekableByteChannel? = null
        var preparation: Deferred<Unit>? = null
        fun checkSize(size: Long) {
            if (size > limit) throw StorageException(StorageError.UNSUPPORTED, tooLarge)
        }
        suspend fun verifyUnchanged() {
            val before = openedEntry ?: return
            val after = provider.stat(entry.ref)
            if (before.version != after.version || before.size != after.size || before.modified != after.modified ||
                openedLength != channel?.size()) {
                throw StorageException(StorageError.CONFLICT, changed)
            }
        }
        try {
            val document = withContext(Dispatchers.IO) {
                entry.size?.let(::checkSize)
                val vault = entry.ref.isVaultEntry
                val remote = graph.thumbnails.networkOf(entry.ref) != null
                val budget = if (remote) ReadBudget(limit + 1, session::ensureActive) else null
                openedEntry = provider.stat(entry.ref)
                // Non-vault network sources are copied once to avoid a request for each decoded row.
                channel = when {
                    budget == null -> provider.openChannel(entry.ref)
                    vault -> (provider as? BudgetedReads)?.openChannel(entry.ref, budget)
                    else -> null
                }
                val opened = channel
                if (opened != null) {
                    val size = opened.size()
                    if (size == 0L) {
                        opened.close()
                        channel = null
                    } else {
                        checkSize(size)
                        openedLength = size
                    }
                }
                if (channel == null && !vault) {
                    val copy = ViewerFiles.stage(application.cacheDir, provider, entry, limit, tooLarge, budget).getOrThrow()
                    staged = copy
                    verifyUnchanged()
                    openedEntry = null
                    channel = Files.newByteChannel(copy.toPath())
                }
                val checkCancelled = currentCoroutineContext()::ensureActive
                val source = channel
                if (source == null) {
                    val bytes = readBytes(entry, memoryLimit, budgetNetwork = true).getOrThrow()
                    memory = bytes
                    verifyUnchanged()
                    openedEntry = null
                    PsdDocument.read(bytes, checkCancelled)
                } else {
                    val parsed = PsdDocument.read(source, checkCancelled)
                    verifyUnchanged()
                    if (!parsed.editable || staged != null) return@withContext parsed
                    val length = source.size()
                    if (length > memoryLimit) return@withContext parsed
                    val bytes = ByteArray(length.toInt())
                    memory = bytes
                    source.position(0)
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.position() < bytes.size) {
                        checkCancelled()
                        buffer.limit(minOf(buffer.position() + 128 * 1024, bytes.size))
                        if (source.read(buffer) <= 0) throw StorageException(StorageError.CONFLICT, changed)
                    }
                    verifyUnchanged()
                    source.close()
                    channel = null
                    openedEntry = null
                    PsdDocument.read(bytes, checkCancelled)
                }
            }
            if (!entry.ref.isVaultEntry) {
                preparation = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    var scratch: File? = null
                    var candidate: SeekableByteChannel? = null
                    try {
                        if (!document.benefitsFromCompositeCache) return@async
                        val file = File.createTempFile("psd-composite-", ".tmp", application.cacheDir)
                        scratch = file
                        val output = Files.newByteChannel(file.toPath(), StandardOpenOption.READ,
                            StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE)
                        candidate = output
                        if (document.prepareCompositeCache(output, currentCoroutineContext()::ensureActive)) {
                            composite = output
                            candidate = null
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ensureActive()
                    } finally {
                        try {
                            candidate?.close()
                        } catch (_: IOException) {
                        } finally {
                            scratch?.delete()
                        }
                    }
                }
            }
            use(document, { preparation?.await() }, ::verifyUnchanged)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                preparation?.cancelAndJoin()
                try {
                    composite?.close()
                } finally {
                    try {
                        channel?.close()
                    } finally {
                        staged?.delete()
                        memory?.fill(0)
                    }
                }
            }
        }
    }

    /** Null where this storage only streams [entry]. The caller closes the channel. */
    suspend fun openChannel(entry: Entry): SeekableByteChannel? = graph.providers.provider(entry.ref).openChannel(entry.ref)

    internal suspend fun vaultPdf(entry: Entry) = ViewerFiles.vaultPdf(graph.providers.provider(entry.ref), entry)

    internal suspend fun <T> withPdfEditingSource(entry: Entry, use: suspend (PdfEditSource) -> T): T {
        var staged: PdfEditSource? = null
        try {
            val ready = withContext(Dispatchers.IO) {
                val limit = if (entry.ref.isVaultEntry) PDF_EDIT_MEMORY_LIMIT else PDF_EDIT_FILE_LIMIT
                val cancel = currentCoroutineContext()::ensureActive
                val budget = if (graph.thumbnails.networkOf(entry.ref) != null) ReadBudget(limit + 1, cancel) else null
                PdfEditSource.stage(application.cacheDir, graph.providers.provider(entry.ref), entry.ref, budget).also { staged = it }
            }
            return use(ready)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { staged?.close() }
        }
    }

    fun overNetwork(entry: Entry): Boolean = Feature.NETWORK in graph.providers.provider(entry.ref).features

    internal fun overNetwork(ref: NodeRef): Boolean = graph.providers.all.any { it.id == ref.provider && Feature.NETWORK in it.features }

    suspend fun readBytes(entry: Entry, limit: Long, budgetNetwork: Boolean = false): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val size = entry.size
            if (size != null && size > limit) {
                throw StorageException(StorageError.UNSUPPORTED,
                    "This file is ${formatSize(size)}, too large to open here. Open it with another app instead.")
            }
            val provider = graph.providers.provider(entry.ref)
            val context = currentCoroutineContext()
            val stream = if (budgetNetwork && graph.thumbnails.networkOf(entry.ref) != null) {
                val reader = provider as? BudgetedReads
                    ?: throw StorageException(StorageError.UNSUPPORTED, "This storage cannot limit preview downloads")
                val readLimit = limit + if (limit < Long.MAX_VALUE) 1 else 0
                reader.openRead(entry.ref, ReadBudget(readLimit) { context.ensureActive() })
            } else provider.openRead(entry.ref)
            val bytes = stream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) throw StorageException(StorageError.IO, "The file stopped returning bytes")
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
            if (result.isSuccess) onChanged(result.getOrThrow().ref, true)
        }
    }

    fun createTextFile(name: String, content: String = "") {
        if (_state.value.view is com.lunaexplorer.app.model.View.VirtualFolder) return
        val destination = _state.value.location?.ref ?: return
        scope.launch {
            try {
                val ref = withContext(Dispatchers.IO) {
                    graph.providers.protectVaultBacking(destination)
                    val provider = graph.providers.provider(destination)
                    val created = provider.create(destination, name, directory = false,
                        mimeType = "text/plain")
                    if (content.isNotEmpty()) {
                        provider.openWrite(created.ref).use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    }
                    created.ref
                }
                onChanged(ref, false)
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
                onChanged(entry.ref, true)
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
            return sqliteMutation(mayWrite = true, ref = entry.ref) {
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
    ): Result<Unit> = sqliteMutation(handle.writable, resolver.refFor(handle.path)) {
        browser.updateCell(handle, table, column, identity, value, type)
    }

    suspend fun insertSqliteRow(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        values: Map<String, SqlInput>,
    ): Result<Unit> = sqliteMutation(handle.writable, resolver.refFor(handle.path)) {
        browser.insertRow(handle, table, values)
    }

    suspend fun deleteSqliteRow(
        browser: SqliteBrowser,
        handle: SqliteBrowser.Handle,
        table: String,
        identity: String,
    ): Result<Unit> = sqliteMutation(handle.writable, resolver.refFor(handle.path)) {
        browser.deleteRow(handle, table, identity)
    }

    suspend fun executeSqlite(browser: SqliteBrowser, handle: SqliteBrowser.Handle, sql: String): Result<SqlPage> =
        sqliteMutation(handle.writable, resolver.refFor(handle.path)) { browser.execute(handle, sql) }

    private suspend fun <T> sqliteMutation(mayWrite: Boolean, ref: NodeRef?, block: suspend () -> T): T {
        try {
            return block()
        } finally {
            // SQLite may commit changes before an error or cancellation reaches the caller.
            if (mayWrite) withContext(NonCancellable + Dispatchers.Main.immediate) { onChanged(ref, true) }
        }
    }

    fun canEditTags(entry: Entry) = graph.inspector.canEditTags(entry)
    suspend fun readTags(entry: Entry): List<EditableTag> = graph.inspector.readTags(entry)

    fun writeTags(entry: Entry, values: Map<String, String>, onDone: () -> Unit) {
        scope.launch {
            val result = graph.inspector.writeTags(entry, values)
            when {
                result == null -> showMessage("Tags can only be written to a real file")
                result.isSuccess -> { showMessage("Tags saved"); onChanged(entry.ref, false) }
                else -> showMessage("Could not save tags: ${result.exceptionOrNull()?.message}")
            }
            onDone()
        }
    }

    private companion object {
        val USUAL_FOLDERS = listOf("Download", "Documents", "DCIM", "Pictures", "Music", "Movies")
    }
}

private const val VAULT_MEDIA_BYTES = 64 * 1024 * 1024
private const val MEDIA_STAGE_BYTES = 16L * 1024 * 1024 * 1024

private class VaultImageBuffer(private val limit: Int = VAULT_MEDIA_BYTES,
    private val tooLarge: String = "This image is too large to save in memory") : ByteArrayOutputStream() {
    override fun write(value: Int) {
        checkRoom(1)
        super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        checkRoom(length)
        super.write(bytes, offset, length)
    }

    fun clear() = buf.fill(0)

    private fun checkRoom(length: Int) {
        if (length > limit - size()) throw IOException(tooLarge)
    }
}
