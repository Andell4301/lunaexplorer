package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.automirrored.outlined.Comment
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Draw
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class PdfWorkspaceTab(val label: String, val icon: ImageVector, val onPage: Boolean = false) {
    ANNOTATE("Annotate", Icons.Outlined.Draw, onPage = true),
    TEXT("Edit text", Icons.Outlined.Edit, onPage = true),
    PAGES("Pages", Icons.Outlined.GridView),
    FORMS("Forms", Icons.AutoMirrored.Outlined.Assignment, onPage = true),
    COMMENTS("Comments", Icons.AutoMirrored.Outlined.Comment),
    DOCUMENT("Document", Icons.Outlined.Description),
    OCR("OCR", Icons.Outlined.DocumentScanner),
}

@Composable
internal fun PdfWorkspaceDock(tab: PdfWorkspaceTab, canEditText: Boolean, hasForms: Boolean,
    onTab: (PdfWorkspaceTab) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val direct = buildList {
        add(PdfWorkspaceTab.ANNOTATE)
        if (canEditText) add(PdfWorkspaceTab.TEXT)
        add(PdfWorkspaceTab.PAGES)
        if (hasForms) add(PdfWorkspaceTab.FORMS)
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            for (option in direct) PdfWorkspaceButton(option.label, option.icon, tab == option, Modifier.weight(1f)
                .selectable(tab == option, role = Role.Tab) { onTab(option) })
            Box(Modifier.weight(1f)) {
                PdfWorkspaceButton(if (tab in direct) "More" else tab.label, Icons.Outlined.MoreHoriz, tab !in direct,
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = true })
                FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    for (option in listOf(PdfWorkspaceTab.COMMENTS, PdfWorkspaceTab.DOCUMENT, PdfWorkspaceTab.OCR)) {
                        DropdownMenuItem(text = { Text(option.label) }, leadingIcon = { Icon(option.icon, null) }, onClick = {
                            expanded = false
                            onTab(option)
                        })
                    }
                }
            }
        }
    }
}

@Composable
internal fun PdfWorkspaceButton(label: String, icon: ImageVector, selected: Boolean, modifier: Modifier) {
    val color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.clip(MaterialTheme.shapes.medium).heightIn(min = 56.dp).padding(horizontal = 2.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(color = if (selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
            shape = MaterialTheme.shapes.medium) {
            Icon(icon, null, Modifier.padding(horizontal = 10.dp, vertical = 2.dp).size(19.dp), tint = color)
        }
        Text(label, color = color, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun PdfEditorPageBar(index: Int, count: Int, viewport: PdfViewportState, onJump: () -> Unit, onMove: (Int) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolIcon(Icons.AutoMirrored.Outlined.NavigateBefore, "Previous page", enabled = index > 0) { onMove(index - 1) }
            TextButton(onJump, Modifier.weight(1f)) { Text("Page ${index + 1} of $count", maxLines = 1) }
            ToolIcon(Icons.AutoMirrored.Outlined.NavigateNext, "Next page", enabled = index + 1 < count) { onMove(index + 1) }
            ToolIcon(Icons.Outlined.ZoomOut, "Zoom out", enabled = viewport.zoom > 1f) { viewport.zoomBy(1f / 1.35f) }
            ToolIcon(Icons.Outlined.ZoomIn, "Zoom in", enabled = viewport.zoom < 6f) { viewport.zoomBy(1.35f) }
        }
    }
}

@Composable
internal fun PdfEditorJumpDialog(index: Int, count: Int, onDismiss: () -> Unit, onJump: (Int) -> Unit) {
    var value by remember { mutableStateOf("") }
    val number = value.toIntOrNull()?.takeIf { it in 1..count }
    val focus = remember { FocusRequester() }
    fun go() { number?.let { onJump(it - 1) } }
    AlertDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(), title = { Text("Go to page") },
        text = {
            OutlinedTextField(value, { if (it.length <= count.toString().length && it.all(Char::isDigit)) value = it },
                Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Page ${index + 1} of $count") },
                singleLine = true, isError = value.isNotEmpty() && number == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { go() }))
            LaunchedEffect(Unit) { focus.requestFocus() }
        }, confirmButton = { TextButton(::go, enabled = number != null) { Text("Go") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}
