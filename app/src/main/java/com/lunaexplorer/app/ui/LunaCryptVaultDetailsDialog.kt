package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptVaultDetails
import kotlinx.coroutines.ensureActive

@Composable
internal fun LunaCryptVaultDetailsDialog(id: String, viewModel: BrowserViewModel, dismiss: () -> Unit) {
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    if (id !in unlocked) {
        LaunchedEffect(id) { dismiss() }
        return
    }
    ProtectDialogOverview(true)
    val loaded by produceState<Result<LunaCryptVaultDetails>?>(null, id) {
        value = try { Result.success(viewModel.lunaCryptDetails(id)) }
        catch (error: Exception) { ensureActive(); Result.failure(error) }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        properties = vaultDialogProperties(),
        title = { Text("Vault details") },
        text = vaultDialogContent(true) {
            val details = loaded?.getOrNull()
            if (details != null) {
                Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState()).padding(end = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    VaultDetail("Name", details.title)
                    VaultDetail("Container", details.path)
                    VaultDetail("Format", "LunaCrypt")
                    VaultDetail("Access", if (details.readOnly) "Read-only" else "Read and write")
                    VaultDetail("Data capacity", formatBytes(details.capacity))
                    VaultDetail("Data used", formatBytes(details.used))
                    VaultDetail("Free space", formatBytes(details.free))
                    VaultDetail("Catalog usage", "${formatBytes(details.catalogUsed)} of ${formatBytes(details.catalogCapacity)}")
                    VaultDetail("Entries", details.entries.toString())
                    VaultDetail("Chunk size", formatBytes(details.chunkSize))
                    VaultDetail("Cipher", details.cipher.title)
                    VaultDetail("Argon2id memory", formatBytes(details.argon2id.memoryKiB * 1024L))
                    VaultDetail("Argon2id passes", details.argon2id.passes.toString())
                    VaultDetail("Argon2id lanes", details.argon2id.lanes.toString())
                    if (details.needsRepair) Text("A header or catalog copy needs repair", color = MaterialTheme.colorScheme.error)
                }
            } else if (loaded == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Text(loaded?.exceptionOrNull()?.message ?: "Could not read vault details", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
    )
}

@Composable
private fun VaultDetail(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
