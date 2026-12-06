package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import com.lunaexplorer.core.validateName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun IncomingSaveDialog(entries: List<Entry>, viewModel: BrowserViewModel, showHidden: Boolean,
    skipVaultTransferWarning: Boolean) {
    val names = remember(entries) {
        entries.map { entry ->
            if (entry.mimeType == "application/pdf" && entry.name.endsWith(".tmp", ignoreCase = true))
                entry.name.dropLast(4) + ".pdf" else entry.name
        }
    }
    val single = entries.singleOrNull()
    SaveFilesToFolderDialog(viewModel, names, showHidden, skipVaultTransferWarning, onDismiss = viewModel::dismissIncomingSave,
        failureMessage = if (single == null) "The shared files could not be saved" else "The shared file could not be saved",
        originalName = single?.name) { folder, chosenNames, confirmed ->
        val id = viewModel.saveIncoming(entries, folder, chosenNames, vaultConfirmed = confirmed)
        id.takeIf { single == null }
    }
}

@Composable
internal fun SaveToFolderDialog(
    viewModel: BrowserViewModel,
    suggestedName: String,
    showHidden: Boolean,
    skipVaultTransferWarning: Boolean,
    onDismiss: () -> Unit,
    failureMessage: String,
    originalName: String? = null,
    sourceVault: String? = null,
    initialDestination: Pair<Entry, String>? = null,
    onSave: suspend (NodeRef, String, Boolean) -> String?,
) {
    SaveFilesToFolderDialog(viewModel, listOf(suggestedName), showHidden, skipVaultTransferWarning, onDismiss, failureMessage,
        originalName, sourceVault, initialDestination) { folder, names, confirmed -> onSave(folder, names.single(), confirmed) }
}

@Composable
private fun SaveFilesToFolderDialog(
    viewModel: BrowserViewModel,
    suggestedNames: List<String>,
    showHidden: Boolean,
    skipVaultTransferWarning: Boolean,
    onDismiss: () -> Unit,
    failureMessage: String,
    originalName: String? = null,
    sourceVault: String? = null,
    initialDestination: Pair<Entry, String>? = null,
    onSave: suspend (NodeRef, List<String>, Boolean) -> String?,
) {
    var destination by remember { mutableStateOf(initialDestination) }
    var names by remember(suggestedNames) { mutableStateOf(suggestedNames) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<Job?>(null) }
    var operationId by remember { mutableStateOf<String?>(null) }
    val busy = saving != null
    var skip by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val chosen = destination
    val destinationVault = chosen?.first?.ref?.takeIf { it.isVaultEntry }?.provider
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = sourceVault != null && sourceVault !in unlocked || destinationVault != null && destinationVault !in unlocked
    LaunchedEffect(locked) {
        if (locked) {
            saving?.cancel()
            onDismiss()
            viewModel.showMessage("Vault closed. Save interrupted.")
        }
    }
    if (locked) return
    if (chosen == null) {
        FolderDestinationChooser(viewModel, showHidden, onDismiss = onDismiss) { folder, path ->
            error = null
            destination = folder to path
        }
        return
    }
    val folder = chosen.first.ref
    val privateContent = sourceVault != null || destinationVault != null
    val warn = sourceVault != destinationVault && !skipVaultTransferWarning
    val nameErrors = remember(names) { names.map { runCatching { validateName(it) }.exceptionOrNull()?.message } }
    val batch = names.size > 1
    val summary = if (batch) "${names.size} files" else names.single()
    val dismiss = { saving?.cancel(); onDismiss() }
    val screenshots = LocalVaultScreenshots.current
    ProtectDialogOverview(privateContent && screenshots.block)
    val secure = if (screenshots.dialog(sourceVault) == SecureFlagPolicy.SecureOn ||
        screenshots.dialog(destinationVault) == SecureFlagPolicy.SecureOn) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    val properties = DialogProperties(securePolicy = secure)
    val queued = operationId
    if (queued != null) {
        val state by viewModel.state.collectAsState()
        val status = state.operations.find { it.id == queued }?.status
        val title = when (status) {
            null, "QUEUED" -> "Save queued"
            "RUNNING" -> "Saving…"
            "SUCCEEDED" -> "Saved"
            "CONFLICT" -> "Name conflict"
            "PARTIAL" -> "Partially saved"
            "CANCELLED" -> "Save cancelled"
            "INTERRUPTED" -> "Save interrupted"
            else -> "Could not save"
        }
        AlertDialog(onDismissRequest = onDismiss, properties = properties,
            title = { Text(title) }, text = { Text(summary) },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
            dismissButton = {
                if (status != "SUCCEEDED") TextButton(onClick = {
                    onDismiss()
                    viewModel.showOverlay(Overlay.Queue)
                }) { Text("Operations") }
            })
        return
    }
    val title = when {
        !warn && batch -> "Save $summary"
        !warn -> "Save as"
        sourceVault == null -> "Transfer into vault?"
        destinationVault == null -> "Transfer out of vault?"
        else -> "Transfer between vaults?"
    }
    AlertDialog(onDismissRequest = dismiss,
        properties = properties,
        title = { Text(title) },
        text = vaultDialogContent(privateContent = privateContent) {
            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                originalName?.let { Text(it) }
                TextButton(onClick = { destination = null }, enabled = !busy) { Text(chosen.second) }
                val field: @Composable (Int) -> Unit = { index ->
                    val nameError = nameErrors[index]
                    OutlinedTextField(value = names[index], onValueChange = { value ->
                        names = names.toMutableList().apply { this[index] = value }
                    }, singleLine = true, label = { Text("File name") }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        isError = nameError != null, supportingText = nameError?.let { { Text(it) } })
                }
                if (batch) LazyColumn(Modifier.heightIn(max = 224.dp)) { items(names.size) { field(it) } }
                else field(0)
                if (warn && destinationVault == null) Text("The destination will receive decrypted files.")
                if (warn && !busy) SwitchRow("Skip transfer warnings this session", skip) { skip = it }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !busy && nameErrors.all { it == null }, onClick = {
            if (saving == null) {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        operationId = onSave(folder, names, privateContent)
                        if (warn && skip) viewModel.rememberForSession(skipVaultTransferWarning = true)
                        if (operationId == null) onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ensureActive()
                        error = failure.message ?: failureMessage
                    } finally { saving = null }
                }
                saving = job
                job.start()
            }
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
