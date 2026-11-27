package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.lunaexplorer.app.storage.SavedFileVaultPassword
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class FileVaultAction { CREATE, UNLOCK }

@Composable
internal fun FileVaultDialog(folder: Entry, viewModel: BrowserViewModel, existingOnly: Boolean = false, dismiss: () -> Unit) {
    ProtectDialogOverview(true)
    var action by remember(folder.ref) { mutableStateOf<FileVaultAction?>(null) }
    var saved by remember(folder.ref) { mutableStateOf(false) }
    var save by remember(folder.ref) { mutableStateOf(false) }
    var password by remember(folder.ref) { mutableStateOf("") }
    var confirmation by remember(folder.ref) { mutableStateOf("") }
    var failure by remember(folder.ref) { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var authenticating by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val authenticate = LocalAuthenticateFileVault.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val close by rememberUpdatedState(dismiss)

    LaunchedEffect(folder.ref, existingOnly) {
        try {
            if (viewModel.enterOpenFileVault(folder.ref)) { close(); return@LaunchedEffect }
            val available = requireNotNull(viewModel.fileVaultAction(folder.ref)) { "Choose a gocryptfs vault or an empty folder" }
            require(!existingOnly || available == FileVaultAction.UNLOCK) { "Vault configuration missing" }
            val backing = viewModel.fileVaultBacking(folder.ref)
            saved = withContext(Dispatchers.IO) { viewModel.fileVaultPasswords.hasSaved(backing) }
            action = available
        } catch (error: Exception) { ensureActive(); failure = error.message ?: "Could not read folder" }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            // The system device-credential screen can stop the activity during authentication.
            if (event == Lifecycle.Event.ON_STOP && !authenticating) close()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun open(useSaved: Boolean) {
        if (working) return
        val create = action == FileVaultAction.CREATE
        val enroll = save && !useSaved
        val typed = if (useSaved) null else password.toByteArray(Charsets.UTF_8)
        password = ""; confirmation = ""; failure = null; working = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (enroll || useSaved) {
                    authenticating = true
                    try {
                        if (!authenticate()) return@launch
                        lifecycle.withResumed { }
                    } finally { authenticating = false }
                }
                if (useSaved) viewModel.openSavedFileVault(folder.ref)
                else {
                    val message = viewModel.openTypedFileVault(folder.ref, requireNotNull(typed), create, enroll)
                    message?.let(viewModel::showMessage)
                }
                close()
            } catch (error: Exception) {
                ensureActive()
                failure = error.message ?: "Could not open vault"
            } finally { typed?.fill(0); working = false }
        }
    }

    val creating = action == FileVaultAction.CREATE
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (creating) "Create gocryptfs vault" else "Open gocryptfs vault") },
        text = vaultDialogContent(true) {
            Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(folder.name)
                if (action != null) {
                    OutlinedTextField(password, { password = it }, label = { Text("Password") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !working,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    if (creating) OutlinedTextField(confirmation, { confirmation = it }, label = { Text("Confirm password") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !working,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    if (saved && !creating) {
                        TextButton(enabled = !working, onClick = { open(useSaved = true) }) { Text("Use saved password") }
                    }
                    if (viewModel.vault.canLock()) {
                        SwitchRow(if (saved) "Replace saved password" else "Save password", save) {
                            if (!working) save = it
                        }
                    }
                    if (saved) {
                        TextButton(enabled = !working, onClick = {
                            working = true
                            scope.launch {
                                try {
                                    val dir = viewModel.fileVaultBacking(folder.ref)
                                    withContext(Dispatchers.IO) { viewModel.fileVaultPasswords.forget(dir) }
                                    saved = false; save = false; failure = null
                                } catch (error: Exception) {
                                    ensureActive(); failure = error.message ?: "Could not forget password"
                                } finally { working = false }
                            }
                        }) { Text("Forget saved password") }
                    }
                }
                if (working && !authenticating) LinearProgressIndicator(Modifier.fillMaxWidth())
                failure?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(enabled = !working && action != null && password.isNotEmpty() && (!creating || password == confirmation),
                onClick = { open(useSaved = false) }) { Text(if (creating) "Create" else "Unlock") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

private suspend fun BrowserViewModel.openSavedFileVault(folder: NodeRef) {
    val backing = fileVaultBacking(folder)
    var saved: SavedFileVaultPassword? = null
    try {
        val credential = withContext(Dispatchers.IO) { fileVaultPasswords.read(backing).also { saved = it } }
        openFileVault(folder, credential.password, create = false, acceptConfig = credential::matchesConfig)
    } finally { saved?.password?.fill(0) }
}

private suspend fun BrowserViewModel.openTypedFileVault(folder: NodeRef, password: ByteArray, create: Boolean, save: Boolean): String? {
    if (!save) {
        openFileVault(folder, password, create)
        return null
    }
    var failure: String? = null
    try {
        openFileVault(folder, password.copyOf(), create) { backing, id ->
            val config = fileVaultConfig(id)
            try {
                withContext(Dispatchers.IO) {
                    check(id in unlockedFileVaults.value) { "Vault locked" }
                    fileVaultPasswords.save(backing, config, password)
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                failure = "Vault opened. Could not save password."
            } finally { config.fill(0) }
        }
    } finally { password.fill(0) }
    return failure
}
