package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.vaultSettingsLabel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class VaultThumbnailTarget(val id: String, val title: String)

@Composable
internal fun VaultThumbnailSettings(preferences: Preferences, viewModel: BrowserViewModel, onChange: (Preferences) -> Unit) {
    val state by viewModel.state.collectAsState()
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val mounted = remember(unlocked) { viewModel.mountedVaultSettings().values }
    val bookmarks = remember(state.bookmarks, state.homeBookmarks) {
        (state.bookmarks + state.homeBookmarks).filter { it.destination is Destination.Vault }
            .distinctBy { it.destination }
    }
    val bookmarked by produceState(emptyList<VaultThumbnailTarget>(), bookmarks) {
        value = bookmarks.mapNotNull { bookmark ->
            val vault = bookmark.destination as Destination.Vault
            try { viewModel.thumbnailVaultAt(vault.backingPath, vault.containerFile).copy(title = bookmark.title) }
            catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
        }
    }
    var chosenFolders by remember { mutableStateOf(emptyMap<String, VaultThumbnailTarget>()) }
    val targets = (bookmarked + mounted + chosenFolders.values + preferences.vaultThumbnailOverrides.keys.map {
        VaultThumbnailTarget(it, vaultSettingsLabel(it))
    }).distinctBy { it.id }.sortedBy { it.title }
    var editing by remember { mutableStateOf<VaultThumbnailTarget?>(null) }
    var choosing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    SectionHeading("Per-vault thumbnail limits")
    val target = editing
    if (target == null) {
        val titleCounts = targets.groupingBy { it.title }.eachCount()
        for (vault in targets) {
            val limit = preferences.vaultThumbnailOverrides[vault.id]
            val label = limitLabel(limit, preferences.vaultThumbnailsMaxMb)
            val detail = if (titleCounts.getValue(vault.title) > 1) "$label · ${vaultSettingsLabel(vault.id)}" else label
            SettingsLink(vault.title, detail) { editing = vault }
        }
        OutlinedButton(onClick = { choosing = true }) { Text("Choose vault folder") }
    } else {
        Text(target.title, style = MaterialTheme.typography.titleMedium)
        VaultThumbnailEditor(target.id, preferences, { limit ->
            onChange(preferences.withThumbnailOverride(target.id, limit))
            editing = null
        }, { editing = null })
    }
    if (choosing) FolderChooser(viewModel, preferences.showHidden, onDismiss = { choosing = false }) { path ->
        choosing = false
        scope.launch {
            try {
                val selected = viewModel.thumbnailVaultAt(path)
                chosenFolders = chosenFolders + (selected.id to selected)
                editing = selected
            }
            catch (_: Exception) { currentCoroutineContext().ensureActive(); viewModel.showMessage("Vault folder unavailable") }
        }
    }
}

@Composable
internal fun VaultThumbnailDialog(id: String, viewModel: BrowserViewModel, dismiss: () -> Unit) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val state by viewModel.state.collectAsState()
    val target = remember(id, unlocked) { viewModel.mountedVaultSettings()[id] }?.takeIf { id in unlocked }
    if (target == null) {
        LaunchedEffect(id) { dismiss() }
        return
    }
    Dialog(onDismissRequest = dismiss, properties = vaultDialogProperties(), content = vaultDialogContent(true) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
                Text("Vault thumbnails", style = MaterialTheme.typography.headlineSmall)
                Text(target.title, style = MaterialTheme.typography.titleMedium)
                VaultThumbnailEditor(target.id, state.preferences, { limit ->
                    if (id in viewModel.unlockedFileVaults.value) {
                        viewModel.setPreferences(viewModel.state.value.preferences.withThumbnailOverride(target.id, limit))
                    }
                    dismiss()
                }, dismiss)
            }
        }
    })
}

private fun Preferences.withThumbnailOverride(id: String, limit: Int?): Preferences = copy(
    vaultThumbnailOverrides = if (limit == null) vaultThumbnailOverrides - id else vaultThumbnailOverrides + (id to limit),
)

private fun limitLabel(limit: Int?, default: Int): String = when (limit) {
    null -> "Use global setting (${if (default > 0) "$default MB" else "Off"})"
    0 -> "Off"
    else -> "$limit MB"
}

private enum class ThumbnailMode { INHERIT, OFF, CUSTOM }

@Composable
private fun VaultThumbnailEditor(id: String, preferences: Preferences, save: (Int?) -> Unit, cancel: () -> Unit) {
    val saved = preferences.vaultThumbnailOverrides[id]
    var mode by remember(id, saved) { mutableStateOf(when (saved) {
        null -> ThumbnailMode.INHERIT
        0 -> ThumbnailMode.OFF
        else -> ThumbnailMode.CUSTOM
    }) }
    var typed by remember(id, saved) {
        mutableStateOf((saved?.takeIf { it > 0 } ?: preferences.vaultThumbnailsMaxMb.takeIf { it > 0 } ?: 10).toString())
    }
    ChoiceRow(limitLabel(null, preferences.vaultThumbnailsMaxMb), mode == ThumbnailMode.INHERIT) { mode = ThumbnailMode.INHERIT }
    ChoiceRow("Off", mode == ThumbnailMode.OFF) { mode = ThumbnailMode.OFF }
    ChoiceRow("Custom", mode == ThumbnailMode.CUSTOM) { mode = ThumbnailMode.CUSTOM }
    val number = typed.toIntOrNull()?.takeIf { it > 0 }
    if (mode == ThumbnailMode.CUSTOM) OutlinedTextField(value = typed, onValueChange = { typed = it },
        label = { Text("Limit (MB)") }, singleLine = true, isError = number == null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    Row {
        TextButton(onClick = cancel) { Text("Cancel") }
        TextButton(enabled = mode != ThumbnailMode.CUSTOM || number != null, onClick = {
            save(when (mode) {
                ThumbnailMode.INHERIT -> null
                ThumbnailMode.OFF -> 0
                ThumbnailMode.CUSTOM -> number
            })
        }) { Text("Save") }
    }
}
