package com.lunaexplorer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun VaultConfigDialog(id: String, viewModel: BrowserViewModel, dismiss: () -> Unit) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val filename = remember(id, unlocked) { if (id in unlocked) viewModel.fileVaultConfigName(id) else null }
    if (filename == null) {
        LaunchedEffect(id) { dismiss() }
        return
    }
    val scope = rememberCoroutineScope()
    val session = remember(id, viewModel) {
        TextEditorSession.forText(id, filename, scope, "Cannot read vault configuration", CodeLanguage.PLAIN_TEXT) {
            withContext(Dispatchers.Default) {
                val config = viewModel.fileVaultConfig(id)
                try { config.decodeToString() } finally { config.fill(0) }
            }
        }
    }
    DisposableEffect(session) { onDispose { session.close() } }
    TextEditorScreen(session, code = false, onDismiss = dismiss, onScheme = {}, vaultId = id)
}
