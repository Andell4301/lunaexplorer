package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.Launch
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.ui.SettingsSection.*

internal enum class SettingsSection(val title: String) {
    NAVIGATION("Appearance and navigation"),
    STORAGE("Files and storage"),
    VIEWERS("Viewers"),
    TOOLS("Tools"),
    APP("App settings"),
}

internal enum class SettingsPage(val title: String, val section: SettingsSection, val icon: ImageVector) {
    APPEARANCE("Appearance", NAVIGATION, Icons.Outlined.Palette),
    START("Where Luna opens", NAVIGATION, Icons.AutoMirrored.Outlined.Launch),
    HOME("Home screen", NAVIGATION, Icons.Outlined.Home),
    SIDEBAR("Sidebar", NAVIGATION, Icons.AutoMirrored.Outlined.ViewSidebar),
    EXPLORER("Explorer actions", NAVIGATION, Icons.Outlined.MoreVert),
    FILES("Files and folders", STORAGE, Icons.Outlined.FolderOpen),
    VIRTUAL_FOLDERS("Virtual folders", STORAGE, Icons.Outlined.FolderSpecial),
    ACCESS("Storage access", STORAGE, Icons.Outlined.Storage),
    NETWORK("Network", STORAGE, Icons.Outlined.Lan),
    VAULTS("Vaults", STORAGE, Icons.Outlined.Lock),
    CREDENTIALS("Credential vault", STORAGE, Icons.Outlined.Key),
    DOCUMENTS("Document provider", STORAGE, Icons.Outlined.SnippetFolder),
    DELETING("Deleting", STORAGE, Icons.Outlined.DeleteOutline),
    OPEN_WITH("Open with Luna", VIEWERS, Icons.AutoMirrored.Outlined.OpenInNew),
    PLAYER("Video player", VIEWERS, Icons.Outlined.SmartDisplay),
    AUDIO("Audio player", VIEWERS, Icons.Outlined.Headphones),
    PDF("PDF viewer", VIEWERS, Icons.Outlined.PictureAsPdf),
    TERMINAL("Terminal", TOOLS, Icons.Outlined.Terminal),
    PROCEDURES("Stored procedures", TOOLS, Icons.Outlined.AccountTree),
    TRANSFER("Export and import", APP, Icons.AutoMirrored.Outlined.CompareArrows),
    ADVANCED("Advanced", APP, Icons.Outlined.Tune),
    LOGS("Debug log", APP, Icons.Outlined.BugReport),
    ABOUT("Reset and about", APP, Icons.Outlined.Info),
}

private val settingsPagesBySection = SettingsPage.entries.groupBy(SettingsPage::section)

@Composable
internal fun SettingsHome(preferences: Preferences, recordingLog: Boolean, onOpen: (SettingsPage) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        for (section in SettingsSection.entries) {
            Column {
                Text(section.title, Modifier.padding(start = 12.dp, bottom = 6.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(horizontal = 12.dp)) {
                        for (page in settingsPagesBySection[section].orEmpty()) {
                            val status = when (page) {
                                SettingsPage.OPEN_WITH -> when (val count = preferences.openWithLuna.size) {
                                    0 -> if (preferences.offerSaveFiles || preferences.offerSoundPicker) "No viewers" else "Off"
                                    1 -> "1 kind"
                                    else -> "$count kinds"
                                }
                                SettingsPage.LOGS -> if (recordingLog) "Recording" else ""
                                else -> ""
                            }
                            SettingsLink(page.title, status, icon = page.icon) { onOpen(page) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsSearchButton(onClick: () -> Unit) {
    Surface(onClick = onClick, shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)
            .semantics { contentDescription = "Search settings" }) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Search settings", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
