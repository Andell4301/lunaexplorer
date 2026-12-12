package com.lunaexplorer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry

@Composable
internal fun JsonFormatSaveDialog(entry: Entry, pretty: Boolean, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val state by viewModel.state.collectAsState()
    val base = if (entry.name.endsWith(".json", ignoreCase = true)) entry.name.dropLast(5) else entry.name
    val suffix = if (pretty) "formatted" else "minified"
    val name = if (base.isEmpty()) "$suffix.json" else "$base-$suffix.json"
    SaveToFolderDialog(viewModel, name, state.preferences.showHidden, state.session.skipVaultTransferWarning,
        onDismiss = onDismiss, failureMessage = "Could not format JSON",
        sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }, sourceRefs = listOf(entry.ref)) { folder, filename, confirmed ->
        viewModel.files.saveJsonFormat(entry, pretty, folder, filename, confirmed)
    }
}
