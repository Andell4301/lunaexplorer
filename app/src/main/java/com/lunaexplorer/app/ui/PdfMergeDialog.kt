package com.lunaexplorer.app.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry

internal fun canMergePdfs(entries: List<Entry>): Boolean {
    if (entries.size < 2 || entries.any { it.directory || Capability.READ !in it.capabilities || documentExtension(it) != "pdf" }) {
        return false
    }
    val vaults = entries.filter { it.ref.isVaultEntry }.map { it.ref.provider }.distinct()
    return vaults.isEmpty() || vaults.size == 1 && Build.VERSION.SDK_INT >= 30
}

@Composable
internal fun PdfMergeDialog(entries: List<Entry>, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    var order by remember(entries) { mutableStateOf(entries) }
    var chooseDestination by remember(entries) { mutableStateOf(false) }
    val vault = entries.firstOrNull { it.ref.isVaultEntry }?.ref?.provider
    val screenshots = LocalVaultScreenshots.current
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = vault != null && vault !in unlocked
    LaunchedEffect(locked) { if (locked) onDismiss() }
    if (locked) return

    if (chooseDestination) {
        val browser by viewModel.state.collectAsState()
        SaveToFolderDialog(viewModel, "Merged.pdf", browser.preferences.showHidden, browser.session.skipVaultTransferWarning,
            onDismiss = onDismiss, failureMessage = "The PDFs could not be merged", sourceVault = vault,
            sourceRefs = entries.map { it.ref }) { folder, name, confirmed ->
            viewModel.files.saveMergedPdf(order, folder, name, confirmed)
        }
        return
    }

    fun move(index: Int, by: Int) {
        order = order.toMutableList().apply { add(index + by, removeAt(index)) }
    }

    ProtectDialogOverview(vault != null && screenshots.block)
    AlertDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = screenshots.dialog(vault)),
        title = { Text("Merge PDFs") }, text = vaultDialogContent(vault != null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Annotations and form fields are flattened. Links and bookmarks are omitted.")
                FastLazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    itemsIndexed(order) { index, entry ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("${index + 1}. ${entry.name}", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            ToolIcon(Icons.Outlined.ArrowUpward, "Move ${entry.name} up", enabled = index > 0) { move(index, -1) }
                            ToolIcon(Icons.Outlined.ArrowDownward, "Move ${entry.name} down", enabled = index < order.lastIndex) { move(index, 1) }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { chooseDestination = true }) { Text("Save as…") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
