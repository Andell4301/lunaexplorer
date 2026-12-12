package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry

internal class FileConversionChoice(val label: String, val extension: String, val save: suspend (NodeRef, String, Boolean) -> String)

@Composable
internal fun FileConversionChoices(entry: Entry, options: List<FileConversionChoice>, note: String?,
    viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    var output by remember(entry, options) { mutableStateOf(options.first()) }
    var saving by remember(entry, options) { mutableStateOf(false) }
    val vault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val screenshots = LocalVaultScreenshots.current
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = vault != null && vault !in unlocked
    LaunchedEffect(locked) { if (locked) onDismiss() }
    if (locked) return
    ProtectDialogOverview(vault != null && screenshots.block)

    if (saving) {
        val state by viewModel.state.collectAsState()
        var queued by remember(output) { mutableStateOf(false) }
        val name = entry.name.substringBeforeLast('.') + "." + output.extension
        SaveToFolderDialog(viewModel, name, state.preferences.showHidden, state.session.skipVaultTransferWarning,
            onDismiss = { if (queued) onDismiss() else saving = false },
            failureMessage = "The file could not be converted", sourceVault = vault, sourceRefs = listOf(entry.ref)) { folder, name, confirmed ->
            output.save(folder, name, confirmed).also { queued = true }
        }
        return
    }

    AlertDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = screenshots.dialog(vault)),
        title = { Text("Convert file") },
        text = vaultDialogContent(vault != null) {
            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                Text(entry.name)
                note?.let { Text(it) }
                Column(Modifier.selectableGroup()) {
                    options.forEach { format ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected = output == format, role = Role.RadioButton, onClick = { output = format }),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = output == format, onClick = null)
                            Text(format.label)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { saving = true }) { Text("Save a copy") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
