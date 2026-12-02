package com.lunaexplorer.app.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.core.Entry

@Composable
internal fun SelectionPopup(
    state: BrowserState,
    viewModel: BrowserViewModel,
    dismiss: () -> Unit,
    onOpenAs: (Entry) -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onProperties: () -> Unit,
    onExtract: () -> Unit,
    onMore: () -> Unit,
    onArchive: () -> Unit,
    dialogs: SelectionActionDialogs,
) {
    val selection = selectionCapabilities(state, viewModel)
    if (!selection.resolved) {
        SelectionMenuItem(Icons.Outlined.Close, "Clear selection", dismiss, viewModel::clearSelection)
        return
    }

    val surface = ExplorerSurface.SELECTION_MENU
    val items = selectionActionItems(state, viewModel, selection, surface, dialogs,
        onOpenAs, onRename, onDelete, onProperties, onArchive, onExtract)
    val customized = state.preferences.explorerMenus.isCustomized(surface)
    val trailingDelete = !customized && items.lastOrNull()?.id == ExplorerAction.DELETE
    var group: SelectionActionGroup? = null
    for (item in items) {
        val next = if (!customized && item.group in setOf(SelectionActionGroup.LOCATION, SelectionActionGroup.ARCHIVES)) {
            SelectionActionGroup.TRANSFER
        } else item.group
        if (trailingDelete && item.id == ExplorerAction.DELETE) {
            SelectionMenuItem(Icons.Outlined.MoreHoriz, "More actions", dismiss, onMore)
        }
        if (group != null && group != next) HorizontalDivider()
        SelectionMenuItem(item.icon, item.label, dismiss, item.activate)
        group = next
    }
    if (!trailingDelete) SelectionMenuItem(Icons.Outlined.MoreHoriz, "More actions", dismiss, onMore)
}

@Composable
private fun SelectionMenuItem(icon: ImageVector, label: String, dismiss: () -> Unit, action: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(icon, null) }, onClick = {
        dismiss()
        action()
    })
}
