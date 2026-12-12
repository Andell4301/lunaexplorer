@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.app.model.*

@Composable
internal fun HomeScreen(
    state: BrowserState,
    viewModel: BrowserViewModel,
    onRenameBookmark: (Bookmark, BookmarkList) -> Unit,
    onAddBookmark: () -> Unit,
    pickingFiles: Boolean = false,
) {
    val screenshots = LocalVaultScreenshots.current
    val categories = state.preferences.homeCategories
    val tools = state.preferences.homeTools.takeUnless { pickingFiles }.orEmpty()
    FastLazyColumn(Modifier.fillMaxSize().testTag("home-screen"), contentPadding = PaddingValues(vertical = 12.dp)) {
        item { HomeHeading("STORAGE") }
        items(state.roots.filter { !it.hidden }, key = { "root:${it.ref.provider}:${it.ref.key}" }) { root ->
            LocationRow(root.title, rootIcon(root), rootHue(root), onClick = { viewModel.navigateRoot(root) },
                detail = rootDetail(root))
        }

        if (categories.isNotEmpty()) {
            item { HomeHeading("ON THIS DEVICE") }
            item {
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    categories.forEach { category ->
                        SuggestionChip(onClick = { viewModel.showCategory(category) },
                            label = { Text(category.label) },
                            icon = { ChipIcon(categoryIcon(category), categoryHue(category)) })
                    }
                }
            }
        }

        item {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("BOOKMARKS", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary)
                if (!pickingFiles) TextButton(onClick = onAddBookmark, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Add") }
            }
        }
        if (pickingFiles) {
            items(state.homeBookmarks.filter(Bookmark::isFilePickerLocation), key = { "home:${it.id}" }) { bookmark ->
                FilePickerBookmarkRow(bookmark, state, viewModel)
            }
        } else {
            itemsIndexed(state.homeBookmarks, key = { _, it -> "home:${it.id}" }) { index, bookmark ->
                BookmarkRow(
                    bookmark = bookmark,
                    title = screenshots.concealedTitle((bookmark.destination as? Destination.Place)?.location, state.roots) ?: bookmark.title,
                    index = index,
                    count = state.homeBookmarks.size,
                    list = BookmarkList.HOME,
                    selected = false,
                    viewModel = viewModel,
                    onOpen = {},
                    onRename = { onRenameBookmark(bookmark, BookmarkList.HOME) },
                )
            }
        }

        val pinned = state.virtualFolders.folders.filter { it.pinHome }
        item { VirtualFoldersHeading(showDescription = true) }
        items(pinned, key = { "virtual:${it.id}" }) { folder ->
            VirtualFolderRow(folder, viewModel)
        }
        if (!pickingFiles) {
            item { ManageVirtualFoldersRow { viewModel.openVirtualFolderSettings() } }
            item { HomeHeading("STORAGE USED") }
            item { HomeStorageSnapshot(state, viewModel) }
        }

        if (tools.isNotEmpty()) {
            item { HomeHeading("TOOLS") }
            item {
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    tools.forEach { tool ->
                        val shortcut = tool.shortcut
                        SuggestionChip(onClick = { shortcut.open(viewModel) },
                            label = { Text(tool.label) },
                            icon = { ChipIcon(shortcut.icon, shortcut.hue) })
                    }
                }
            }
        }
    }
}

internal data class HomeToolShortcut(val icon: ImageVector, val hue: Hue, val open: (BrowserViewModel) -> Unit)

internal val HomeTool.shortcut: HomeToolShortcut
    get() = when (this) {
        HomeTool.TERMINAL -> HomeToolShortcut(Icons.Outlined.Terminal, Hue.ACCENT) { it.showOverlay(Overlay.Terminal()) }
        HomeTool.STORAGE -> HomeToolShortcut(Icons.Outlined.PieChart, Hue.ANALYSIS) { it.showScreen(Screen.STORAGE) }
        HomeTool.VAULT_HUB -> HomeToolShortcut(Icons.Outlined.Lock, Hue.VAULT) { it.showOverlay(Overlay.VaultHub) }
        HomeTool.APPLICATIONS -> HomeToolShortcut(Icons.Outlined.Android, Hue.PACKAGE) { it.showScreen(Screen.APPS) }
        HomeTool.RECYCLE_BIN -> HomeToolShortcut(Icons.Outlined.DeleteOutline, Hue.PLAIN) { it.showScreen(Screen.RECYCLE_BIN) }
        HomeTool.PROCEDURES -> HomeToolShortcut(Icons.Outlined.AccountTree, Hue.ACCENT) { it.showScreen(Screen.PROCEDURES) }
    }

private fun rootDetail(root: StorageRoot): (@Composable () -> Unit)? {
    val free = root.freeBytes
    val total = root.totalBytes
    return when {
        free != null -> ({
            Text(if (total != null) "${formatBytes(free)} free of ${formatBytes(total)}"
            else "${formatBytes(free)} free",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        })
        root.description.isNotBlank() -> ({
            Text(root.description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        })
        else -> null
    }
}

@Composable
private fun HomeHeading(text: String) {
    Text(text, Modifier.padding(start = 20.dp, top = 16.dp, bottom = 6.dp),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun HomeStorageSnapshot(state: BrowserState, viewModel: BrowserViewModel) {
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val measured = state.roots.filter { !it.hidden && it.totalBytes != null && it.freeBytes != null }
        if (measured.isEmpty()) {
            Text("No storage Luna can measure yet.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        measured.forEach { root ->
            val total = root.totalBytes ?: return@forEach
            val free = root.freeBytes ?: return@forEach
            val used = (total - free).coerceAtLeast(0L)
            Column {
                Row {
                    Text(root.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text("${formatBytes(free)} free of ${formatBytes(total)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { if (total > 0) used.toFloat() / total else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        TextButton(onClick = { viewModel.showScreen(Screen.STORAGE) }) { Text("Analyze storage") }
    }
}
