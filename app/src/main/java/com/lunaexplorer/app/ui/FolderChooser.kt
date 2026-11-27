package com.lunaexplorer.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.HideImage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@Composable
internal fun FolderChooser(viewModel: BrowserViewModel, showHidden: Boolean, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = true, onChoose = { _, path -> path?.let(onChoose) })
}

@Composable
internal fun FolderDestinationChooser(viewModel: BrowserViewModel, showHidden: Boolean, onDismiss: () -> Unit,
    sourceVault: String? = null,
    onChoose: (Entry, String) -> Unit) {
    FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, sourceVault = sourceVault, onChoose = { entry, path ->
        if (entry != null && path != null) onChoose(entry, path)
    })
}

@Composable
internal fun VaultImportChooser(viewModel: BrowserViewModel, showHidden: Boolean, destination: NodeRef,
    onDismiss: () -> Unit, onImport: (List<Entry>) -> Unit) {
    var showThumbnails by remember(destination) { mutableStateOf(viewModel.state.value.preferences.thumbnails) }
    CompositionLocalProvider(LocalThumbnails provides viewModel.thumbnails.takeIf { showThumbnails }) {
        FolderChooserContent(viewModel, showHidden, onDismiss, pathsOnly = false, importDestination = destination,
            onToggleThumbnails = { showThumbnails = !showThumbnails }, onImport = onImport)
    }
}

private data class PickedImport(val entry: Entry, val ancestors: List<NodeRef>)

@Composable
private fun FolderChooserContent(
    viewModel: BrowserViewModel,
    showHidden: Boolean,
    onDismiss: () -> Unit,
    pathsOnly: Boolean,
    onChoose: (Entry?, String?) -> Unit = { _, _ -> },
    sourceVault: String? = null,
    importDestination: NodeRef? = null,
    onToggleThumbnails: () -> Unit = {},
    onImport: (List<Entry>) -> Unit = {},
) {
    // The way down from a storage; empty at the list of storages.
    var trail by remember { mutableStateOf(emptyList<Pair<NodeRef, String>>()) }
    val here = trail.lastOrNull()?.first
    var rows by remember(here) { mutableStateOf<List<Entry>?>(null) }
    var failure by remember(here) { mutableStateOf<String?>(null) }
    var path by remember(here) { mutableStateOf<String?>(null) }
    var destination by remember(here) { mutableStateOf<Entry?>(null) }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val importing = importDestination != null
    var selected by remember(importDestination) { mutableStateOf(emptyMap<NodeRef, PickedImport>()) }
    val ancestors = remember(trail) { trail.map { it.first } }
    val insideSelection = ancestors.any { it in selected }
    fun select(entry: Entry, checked: Boolean) {
        selected = if (!checked) selected - entry.ref else {
            val kept = if (entry.directory) selected.filterValues { entry.ref !in it.ancestors } else selected
            kept + (entry.ref to PickedImport(entry, ancestors))
        }
    }
    val vault = here?.isVaultEntry == true
    ProtectDialogOverview(vault && LocalVaultScreenshots.current.block)

    LaunchedEffect(here, unlocked, showHidden) {
        rows = null; failure = null; path = null; destination = null
        if (sourceVault != null && sourceVault !in unlocked) {
            onDismiss()
            return@LaunchedEffect
        }
        if (importing) selected = selected.filterKeys { !it.isVaultEntry || it.provider in unlocked }
        if (here != null && vault && here.provider !in unlocked) {
            trail = emptyList()
            return@LaunchedEffect
        }
        try {
            if (here == null) {
                val roots = when {
                    pathsOnly -> viewModel.files.pathRoots()
                    importDestination != null -> viewModel.state.value.roots.filter {
                        !it.hidden && it.ref.provider != importDestination.provider && (!it.ref.isVaultEntry || it.ref.provider in unlocked)
                    }
                    sourceVault != null -> viewModel.files.destinationRoots().filter {
                        it.ref.provider in unlocked && it.ref.provider != sourceVault
                    }
                    else -> viewModel.files.destinationRoots()
                }
                rows = roots.map { Entry(it.ref, it.title, directory = true) }
            } else {
                path = viewModel.files.shownPathOf(here)
                    ?: if (pathsOnly) null else trail.joinToString(" / ") { it.second }
                if (!pathsOnly && !importing) destination = viewModel.files.folderForSaving(here)
                rows = viewModel.files.chooserEntries(here, showHidden, includeFiles = importing)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            rows = emptyList(); failure = error.message ?: "This folder could not be read"
        }
    }

    val up = { if (trail.isEmpty()) onDismiss() else trail = trail.dropLast(1) }
    Dialog(onDismissRequest = up, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = LocalVaultScreenshots.current.dialog(here?.takeIf { it.isVaultEntry }?.provider))) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                if (here?.isVaultEntry == true) VaultViewerLabel(here.provider)
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ToolIcon(Icons.AutoMirrored.Outlined.ArrowBack, if (trail.isEmpty()) "Back" else "Up", onClick = up)
                    Column(Modifier.padding(start = 8.dp).weight(1f)) {
                        Text(trail.lastOrNull()?.second ?: when {
                            importing -> "Import files and folders"
                            sourceVault != null -> "Move to vault"
                            else -> "Choose a folder"
                        }, style = MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        path?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.StartEllipsis)
                        }
                    }
                    if (importing && here != null) {
                        val enabled = LocalThumbnails.current != null
                        ToolIcon(if (enabled) Icons.Outlined.HideImage else Icons.Outlined.Image,
                            if (enabled) "Hide thumbnails" else "Show thumbnails", onClick = onToggleThumbnails)
                    }
                }
                val previewSize = 40.dp
                val thumbPx = with(LocalDensity.current) { previewSize.roundToPx() }
                val showSelections = importing && here != null
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(rows.orEmpty(), key = { it.ref.provider + it.ref.key }) { entry ->
                        val ref = entry.ref
                        val picked = insideSelection || ref in selected
                        val canSelect = !insideSelection && (if (entry.directory) Capability.LIST else Capability.READ) in entry.capabilities
                        val action = if (entry.directory) Modifier.clickable(role = Role.Button) { trail = trail + (ref to entry.name) }
                        else Modifier.toggleable(picked, enabled = canSelect, role = Role.Checkbox) { select(entry, it) }
                        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).then(action)
                            .padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(if (showSelections) Modifier.size(previewSize) else Modifier, contentAlignment = Alignment.Center) {
                                if (entry.directory) {
                                    val icon = when {
                                        here != null -> Icons.Outlined.Folder
                                        ref.isVaultEntry -> Icons.Outlined.Lock
                                        else -> Icons.Outlined.Storage
                                    }
                                    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                                } else {
                                    val thumbnail = rememberThumbnail(entry, thumbPx)
                                    if (thumbnail == null) Icon(fileKind(entry).icon, null, tint = fileColor(entry))
                                    else Image(thumbnail, null, Modifier.fillMaxSize().clip(RoundedCornerShape(5.dp)).testTag("pickerThumbnail"),
                                        contentScale = ContentScale.Crop)
                                }
                            }
                            Spacer(Modifier.width(16.dp))
                            Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            if (showSelections) {
                                Spacer(Modifier.width(8.dp))
                                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                    val checkbox = Modifier.testTag("pickerCheckbox")
                                    if (entry.directory) Checkbox(picked, onCheckedChange = { select(entry, it) }, enabled = canSelect,
                                        modifier = checkbox.semantics { contentDescription = "Select ${entry.name}" })
                                    else Checkbox(picked, onCheckedChange = null, enabled = canSelect, modifier = checkbox)
                                }
                            }
                        }
                    }
                    item {
                        val note = failure ?: when {
                            rows == null -> "Reading"
                            here == null && sourceVault != null && rows.orEmpty().isEmpty() -> "Unlock another vault first."
                            rows.orEmpty().isEmpty() -> if (importing) "Empty" else "No folders in here"
                            else -> null
                        }
                        note?.let {
                            Text(it, Modifier.padding(horizontal = 20.dp, vertical = 16.dp), style = MaterialTheme.typography.bodyMedium,
                                color = if (failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    if (importing) {
                        TextButton(onClick = onDismiss) { Text("Cancel") }
                        Spacer(Modifier.weight(1f))
                        FilledTonalButton(enabled = selected.isNotEmpty(), onClick = { onImport(selected.values.map { it.entry }) }) {
                            Text(if (selected.isEmpty()) "Import" else "Import (${selected.size})")
                        }
                    } else FilledTonalButton(enabled = if (pathsOnly) path != null else destination != null,
                        onClick = { onChoose(destination, path) }) { Text("Choose this folder") }
                }
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
        }
    }
}
