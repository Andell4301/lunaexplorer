package com.lunaexplorer.app.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.storage.VaultKind

@Composable
internal fun VaultSettings(preferences: Preferences, viewModel: BrowserViewModel, onChange: (Preferences) -> Unit,
    location: SettingsLocation, navigate: (SettingsLocation) -> Unit) {
    var choosing by remember { mutableStateOf<VaultKind?>(null) }
    choosing?.let { kind ->
        LocalVaultFolderChooser(viewModel, kind, preferences.showHidden, { choosing = null }) { folder ->
            choosing = null
            viewModel.showOverlay(Overlay.OpenLocalVault(folder, kind == VaultKind.CRYPTOMATOR))
        }
    }
    if (location.vaultFormat != null) {
        SectionHeading("Storage")
        for (kind in VaultKind.entries.filter { it.format == location.vaultFormat }) {
            SettingsLink(kind.storageName, "") {
                if (kind == VaultKind.WEBDAV || kind == VaultKind.S3) navigate(location.copy(vaultKind = kind))
                else choosing = kind
            }
        }
        return
    }
    SettingsSectionHeading("Open or create a vault", divider = false)
    SettingsLink("Remembered vaults", "") { viewModel.showOverlay(Overlay.ManageVaults()) }
    SettingsLink(VaultFormat.GOCRYPTFS.title, "") { choosing = VaultKind.GOCRYPTFS }
    SettingsLink(VaultFormat.CRYPTOMATOR.title, "") { navigate(location.copy(vaultFormat = VaultFormat.CRYPTOMATOR)) }
    SettingsSectionHeading("Security")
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
    SettingsLink("Credential vault", "Local vault passwords, WebDAV logins and S3 credentials") {
        navigate(SettingsLocation(SettingsPage.CREDENTIALS))
    }
    SettingsSectionHeading("Previews")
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
}

internal enum class VaultFormat(val title: String) { GOCRYPTFS("gocryptfs"), CRYPTOMATOR("Cryptomator") }

internal val VaultKind.format: VaultFormat get() = when (this) {
    VaultKind.GOCRYPTFS -> VaultFormat.GOCRYPTFS
    VaultKind.CRYPTOMATOR, VaultKind.WEBDAV, VaultKind.S3 -> VaultFormat.CRYPTOMATOR
}

internal val VaultKind.formatName get() = format.title
internal val VaultKind.storageName: String get() = when (this) {
    VaultKind.GOCRYPTFS, VaultKind.CRYPTOMATOR -> "Local"
    VaultKind.WEBDAV -> "WebDAV"
    VaultKind.S3 -> "S3"
}
internal val VaultKind.displayName get() = "$formatName · $storageName"
