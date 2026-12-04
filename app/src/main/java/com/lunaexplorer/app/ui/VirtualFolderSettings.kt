package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.storage.VirtualSourcePhase
import com.lunaexplorer.app.storage.VirtualSourceStatus
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun VirtualFolderSettings(
    state: BrowserState,
    viewModel: BrowserViewModel,
    onProtectVault: (Boolean) -> Unit,
    onBackChanged: ((() -> Unit)?) -> Unit,
) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val config = remember(state.virtualFolders, unlocked) {
        state.virtualFolders.withoutVaultDefinitions { it.isVaultEntry && it.provider !in unlocked }
    }
    var editing by remember(state.virtualFolderEditorId) {
        mutableStateOf(config.folders.firstOrNull { it.id == state.virtualFolderEditorId })
    }
    var choosingSource by remember { mutableStateOf(false) }
    var sourceOptions by remember { mutableStateOf<NodeRef?>(null) }
    var removingFolder by remember { mutableStateOf<String?>(null) }
    var removingSource by remember { mutableStateOf<NodeRef?>(null) }
    var viewingFailures by remember { mutableStateOf<NodeRef?>(null) }
    DisposableEffect(Unit) { onDispose { onBackChanged(null); onProtectVault(false) } }
    val edit = editing
    if (edit != null) {
        key(edit.id) {
            VirtualFolderEditor(edit, state, viewModel, unlocked, onProtectVault, onBackChanged) { editing = null }
        }
        return
    }

    val statuses by produceState(emptyList<VirtualSourceStatus>(), viewModel, config.sources) {
        value = viewModel.virtualSourceStatuses()
        viewModel.virtualIndexRevision.collectLatest { value = viewModel.virtualSourceStatuses() }
    }
    val statusesByRef = statuses.associateBy { it.ref }
    val failureSource = config.sources.firstOrNull { it.ref == viewingFailures }
    SideEffect {
        if (failureSource == null && viewingFailures != null) viewingFailures = null
        onBackChanged(failureSource?.let { { viewingFailures = null } })
        onProtectVault(config.sources.any { it.ref.isVaultEntry } || config.folders.any { it.vaultRefs.isNotEmpty() })
    }
    if (failureSource != null) {
        VirtualSettingsPageStart(failureSource.ref)
        Text("Index failures", style = MaterialTheme.typography.titleLarge)
        VirtualSourceFailures(failureSource.ref, failureSource.title, statusesByRef[failureSource.ref], viewModel)
        return
    }

    VirtualSettingsPageStart("overview")
    Button(onClick = { editing = VirtualFolder(title = "", roots = emptyList()) }) { Text("New virtual folder") }
    config.folders.forEach { folder ->
        key(folder.id) {
            OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(folder.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        ToolIcon(Icons.Outlined.DeleteOutline, "Remove ${folder.title}", onClick = { removingFolder = folder.id })
                    }
                    if (folder.vaultRefs.isNotEmpty()) Text("Until vault locks", style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        TextButton(onClick = { viewModel.openVirtualFolder(folder.id) },
                            modifier = Modifier.semantics { contentDescription = "Open ${folder.title}" }) { Text("Open") }
                        TextButton(onClick = { editing = folder },
                            modifier = Modifier.semantics { contentDescription = "Edit ${folder.title}" }) { Text("Edit") }
                    }
                }
            }
        }
    }
    SettingsSectionHeading("Indexed sources")
    OutlinedButton(onClick = { choosingSource = true }) { Text("Add source") }
    config.sources.forEach { source ->
        key(source.ref) {
            val status = statusesByRef[source.ref]
            val network = viewModel.isVirtualSourceNetwork(source.ref)
            OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(source.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (!network) {
                            ToolIcon(Icons.Outlined.Settings, "Options for ${source.title}", onClick = {
                                sourceOptions = if (sourceOptions == source.ref) null else source.ref
                            })
                        }
                        ToolIcon(Icons.Outlined.LinkOff, "Remove ${source.title} from the index",
                            onClick = { removingSource = source.ref })
                    }
                    if (source.ref.isVaultEntry) Text("Until vault locks", style = MaterialTheme.typography.bodySmall)
                    if (network) Text("Metadata only · Manual refresh", style = MaterialTheme.typography.bodySmall)
                    VirtualSourceSummary(status, network)
                    if (sourceOptions == source.ref) VirtualSourceOptions(source, viewModel) { changed ->
                        viewModel.setVirtualFolders(config.copy(sources = config.sources.map {
                            if (it.ref == changed.ref) changed else it
                        }))
                    }
                    FlowRow {
                        TextButton(enabled = status?.phase != VirtualSourcePhase.SCANNING,
                            onClick = { viewModel.refreshVirtualSource(source.ref) },
                            modifier = Modifier.semantics { contentDescription = "Refresh ${source.title}" }) { Text("Refresh") }
                        VirtualFailureCount(status) { viewingFailures = source.ref }
                    }
                }
            }
        }
    }
    if (choosingSource) ReadableFolderChooser(viewModel, showHidden = true, onDismiss = { choosingSource = false }) { ref, title ->
        choosingSource = false
        if (config.sources.none { it.ref == ref }) {
            val source = newVirtualSource(ref, title, viewModel)
            viewModel.setVirtualFolders(config.copy(sources = config.sources + source))
            sourceOptions = ref
        }
    }
    val pendingFolder = config.folders.firstOrNull { it.id == removingFolder }
    val pendingSource = config.sources.firstOrNull { it.ref == removingSource }
    SideEffect {
        if (pendingFolder == null) removingFolder = null
        if (pendingSource == null) removingSource = null
    }
    pendingFolder?.let { folder ->
        VirtualRemoveDialog("Remove ${folder.title}?", onDismiss = { removingFolder = null }) {
            viewModel.setVirtualFolders(config.copy(folders = config.folders.filterNot { it.id == folder.id }))
        }
    }
    pendingSource?.let { source ->
        val updated = config.withoutSources { it == source.ref }
        val dependent = config.folders.size - updated.folders.size
        val detail = "Luna clears its saved index for this source." + when (dependent) {
            0 -> ""
            1 -> "\n\nThis also removes 1 virtual folder."
            else -> "\n\nThis also removes $dependent virtual folders."
        }
        VirtualRemoveDialog("Remove ${source.title} from the index?", detail, confirmLabel = "Remove from index",
            onDismiss = { removingSource = null }) {
            viewModel.setVirtualFolders(updated)
        }
    }
    Spacer(Modifier.height(24.dp))
}

@Composable
private fun VirtualSourceSummary(status: VirtualSourceStatus?, network: Boolean) {
    val label = when (status?.phase) {
        VirtualSourcePhase.SCANNING -> "Indexing · ${status.indexed} indexed · ${status.pending} folders queued"
        VirtualSourcePhase.READY -> "${status.indexed} indexed"
        VirtualSourcePhase.PARTIAL -> "Partial · ${status.indexed} indexed"
        VirtualSourcePhase.UNAVAILABLE -> "Unavailable"
        VirtualSourcePhase.NEW, null -> if (network) "Awaiting refresh" else "Awaiting scan"
    }
    Text(label, style = MaterialTheme.typography.bodySmall)
    if (status?.stale == true) Text("Refresh needed", style = MaterialTheme.typography.bodySmall)
    status?.lastScanned?.let {
        val last = if (network) "Last refreshed" else "Last scanned"
        Text("$last · ${formatTimestamp(it)}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun VirtualSourceOptions(source: VirtualFolderSource, viewModel: BrowserViewModel, onChange: (VirtualFolderSource) -> Unit) {
    if (viewModel.isVirtualSourceNetwork(source.ref)) return
    SwitchRow("Index file contents", source.fullText) { onChange(source.copy(fullText = it, ocr = it && source.ocr)) }
    if (source.fullText) SwitchRow("OCR images and scanned PDFs", source.ocr) { onChange(source.copy(ocr = it)) }
    if (!source.ref.isVaultEntry) SwitchRow("Periodic refresh", source.periodic) { onChange(source.copy(periodic = it)) }
}

internal fun newVirtualSource(ref: NodeRef, title: String, viewModel: BrowserViewModel) =
    VirtualFolderSource(ref, title, periodic = !ref.isVaultEntry && !viewModel.isVirtualSourceNetwork(ref))

@Composable
private fun VirtualRemoveDialog(title: String, detail: String? = null, confirmLabel: String = "Remove",
    onDismiss: () -> Unit, onRemove: () -> Unit) {
    val body: (@Composable () -> Unit)? = if (detail == null) null else { { Text(detail) } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = body,
        confirmButton = { TextButton(onClick = { onRemove(); onDismiss() }) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        properties = vaultDialogProperties())
}

@Composable
internal fun VirtualSettingsPageStart(page: Any) {
    val requester = remember { BringIntoViewRequester() }
    Spacer(Modifier.fillMaxWidth().height(1.dp).bringIntoViewRequester(requester).testTag("virtual-settings-page-start"))
    LaunchedEffect(page) {
        withFrameNanos { }
        requester.bringIntoView()
    }
}
