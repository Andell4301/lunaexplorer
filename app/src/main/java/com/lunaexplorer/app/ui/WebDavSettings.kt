package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.folder
import com.lunaexplorer.app.storage.webdav.validationError
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun WebDavSettings(state: BrowserState, viewModel: BrowserViewModel, onCredentials: () -> Unit,
    edit: (WebDavAccount, Boolean) -> Unit) {
    SettingsSectionHeading("Servers", divider = false)
    state.webDavAccounts.forEach { server ->
        SettingsLink(server.name.ifEmpty { server.folder()?.host ?: "WebDAV" }, server.url) { edit(server, false) }
    }
    OutlinedButton(onClick = { edit(WebDavAccount(), true) }) { Text("Add a WebDAV server") }
    SettingsLink("Credential vault", "WebDAV passwords", onOpen = onCredentials)
    WebDavApprovalSettings(viewModel)
}

@Composable
internal fun WebDavAccountEditor(
    account: WebDavAccount, isNew: Boolean, viewModel: BrowserViewModel, actions: LunaActions, onClose: () -> Unit,
) {
    var name by remember(account) { mutableStateOf(account.name) }
    var url by remember(account) { mutableStateOf(account.url) }
    var username by remember(account) { mutableStateOf(account.username) }
    var password by remember(account) { mutableStateOf("") }
    var editingPassword by remember(account) { mutableStateOf(false) }
    var confirming by remember(account) { mutableStateOf(false) }
    var busy by remember(account) { mutableStateOf(false) }
    var failure by remember(account) { mutableStateOf<String?>(null) }
    var tested by remember(account) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val reviewCertificate = rememberWebDavTrustReview(viewModel)
    val saved = !isNew && viewModel.vault.mayHaveCredential(NetworkCredentialType.WEBDAV, account.id)
    val candidate = account.copy(name = name, url = url, username = username)
    val proposedPassword = password.takeIf { editingPassword && username.isNotEmpty() }

    fun run(unlock: Boolean, action: suspend () -> Unit) {
        failure = null
        val start = {
            busy = true
            scope.launch {
                try { action() }
                catch (error: Exception) {
                    ensureActive()
                    failure = error.message ?: "WebDAV request failed"
                } finally { busy = false }
            }
            Unit
        }
        if (unlock) withVault(viewModel, actions, { failure = it }, start) else start()
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true,
            enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(url, { url = it; tested = false }, label = { Text("HTTPS folder URL") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(username, { username = it; tested = false }, label = { Text("Username") }, singleLine = true,
            enabled = !busy, modifier = Modifier.fillMaxWidth())
        if (username.isNotEmpty()) {
            OutlinedTextField(password, { password = it; editingPassword = true; tested = false }, label = { Text("Password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !busy,
                placeholder = { if (saved && !editingPassword) Text("Unchanged") }, modifier = Modifier.fillMaxWidth())
        }
        if (saved) ForgetNetworkCredentialButton(viewModel, actions, NetworkCredentialType.WEBDAV, account.id, !busy) {
            failure = it
            tested = false
        }
        failure?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (tested) Text("Connected")
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = !busy, onClick = {
                tested = false
                val error = candidate.validationError()
                if (error != null) failure = error else run(
                    username.isNotEmpty() && proposedPassword == null && saved,
                ) {
                    tested = viewModel.webDav.probe(candidate, proposedPassword, reviewCertificate)
                }
            }) { Text("Test connection") }
            Button(enabled = !busy, onClick = {
                val error = candidate.validationError()
                if (error != null) failure = error else run(viewModel.webDav.changesLogin(candidate, proposedPassword)) {
                    val result = viewModel.webDav.save(candidate, proposedPassword)
                    if (result != null) failure = result else onClose()
                }
            }) { Text("Save") }
        }
        if (!isNew) {
            if (!confirming) TextButton(enabled = !busy, onClick = { confirming = true }) { Text("Remove server") }
            else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = !busy, onClick = { confirming = false }) { Text("Cancel") }
                TextButton(enabled = !busy, onClick = {
                    run(account.username.isNotEmpty()) {
                        val result = viewModel.webDav.remove(account)
                        if (result != null) failure = result else onClose()
                    }
                }) { Text("Remove") }
            }
        }
    }
}
