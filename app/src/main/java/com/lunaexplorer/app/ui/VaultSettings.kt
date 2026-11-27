package com.lunaexplorer.app.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.lunaexplorer.app.model.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun VaultSettings(preferences: Preferences, viewModel: BrowserViewModel, onChange: (Preferences) -> Unit) {
    SwitchRow("Block screenshots in vaults", preferences.blockVaultScreenshots) {
        onChange(preferences.copy(blockVaultScreenshots = it))
    }
    val timeout = preferences.vaultLockTimeoutMinutes
    var minutes by rememberSaveable(timeout) { mutableStateOf(timeout.toString()) }
    OutlinedTextField(value = minutes, onValueChange = { value ->
        minutes = value
        value.toIntOrNull()?.takeIf { it >= 0 }?.let { onChange(preferences.copy(vaultLockTimeoutMinutes = it)) }
    }, modifier = Modifier.settingsSearchAnchor("Background vault lock timeout (minutes)"),
        label = { Text("Background vault lock timeout (minutes)") }, singleLine = true,
        isError = minutes.toIntOrNull()?.let { it < 0 } ?: true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    val vaultLimit = preferences.vaultThumbnailsMaxMb
    SwitchRow("Vault thumbnails", vaultLimit > 0) {
        onChange(preferences.copy(vaultThumbnailsMaxMb = if (it) 10 else 0))
    }
    if (vaultLimit > 0) {
        var typed by rememberSaveable(vaultLimit) { mutableStateOf(vaultLimit.toString()) }
        OutlinedTextField(value = typed, onValueChange = { value ->
            typed = value
            value.toIntOrNull()?.takeIf { it > 0 }?.let { onChange(preferences.copy(vaultThumbnailsMaxMb = it)) }
        }, label = { Text("Maximum vault file size (MB)") }, singleLine = true,
            isError = typed.toIntOrNull()?.let { it <= 0 } ?: true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    VaultThumbnailSettings(preferences, viewModel, onChange)
    SavedVaultPasswordsSetting(viewModel)
}

@Composable
private fun SavedVaultPasswordsSetting(viewModel: BrowserViewModel) {
    var hasPasswords by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(viewModel) {
        hasPasswords = withContext(Dispatchers.IO) { viewModel.fileVaultPasswords.hasAny() }
    }
    TextButton(onClick = { confirm = true }, enabled = hasPasswords,
        modifier = Modifier.settingsSearchAnchor("Forget saved vault passwords")) {
        Text("Forget saved vault passwords")
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Forget all saved vault passwords?") },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { viewModel.fileVaultPasswords.forgetAll() }
                        hasPasswords = false
                    } catch (error: Exception) {
                        ensureActive()
                        viewModel.showMessage("Could not forget saved vault passwords")
                    }
                }
            }) { Text("Forget") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}
