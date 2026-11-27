package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.validateName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun IncomingSaveDialog(entry: Entry, viewModel: BrowserViewModel, showHidden: Boolean, skipVaultTransferWarning: Boolean) {
    var destination by remember { mutableStateOf<Pair<Entry, String>?>(null) }
    var name by remember { mutableStateOf(if (entry.mimeType == "application/pdf" && entry.name.endsWith(".tmp", ignoreCase = true))
        entry.name.dropLast(4) + ".pdf" else entry.name) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<Job?>(null) }
    val busy = saving != null
    var skip by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val chosen = destination
    if (chosen == null) {
        FolderDestinationChooser(viewModel, showHidden, onDismiss = viewModel::dismissIncomingSave) { folder, path ->
            error = null
            destination = folder to path
        }
        return
    }
    val folder = chosen.first.ref
    val vault = folder.isVaultEntry
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    LaunchedEffect(folder, unlocked) {
        if (vault && folder.provider !in unlocked) {
            saving?.cancel()
            viewModel.dismissIncomingSave()
            viewModel.showMessage("Vault closed. Save interrupted.")
        }
    }
    if (vault && folder.provider !in unlocked) return
    val warn = vault && !skipVaultTransferWarning
    val nameError = remember(name) { runCatching { validateName(name) }.exceptionOrNull()?.message }
    val dismiss = { saving?.cancel(); viewModel.dismissIncomingSave() }
    ProtectDialogOverview(vault && LocalVaultScreenshots.current.block)
    AlertDialog(onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = LocalVaultScreenshots.current.dialog(folder.provider.takeIf { vault })),
        title = { Text(if (warn) "Transfer into vault?" else "Save as") },
        text = vaultDialogContent(privateContent = vault) {
            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                Text(entry.name)
                TextButton(onClick = { destination = null }, enabled = !busy) { Text(chosen.second) }
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text("File name") }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    isError = nameError != null, supportingText = nameError?.let { { Text(it) } })
                if (warn && !busy) SwitchRow("Skip transfer warnings this session", skip) { skip = it }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !busy && nameError == null, onClick = {
            if (!busy) {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        viewModel.saveIncoming(entry, folder, name, vaultConfirmed = vault)
                        if (warn && skip) viewModel.rememberForSession(skipVaultTransferWarning = true)
                        viewModel.dismissIncomingSave()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ensureActive()
                        error = failure.message ?: "The shared file could not be saved"
                    } finally { saving = null }
                }
                saving = job
                job.start()
            }
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
