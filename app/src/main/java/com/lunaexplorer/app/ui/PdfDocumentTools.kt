package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfBookmarkRow
import com.lunaexplorer.app.storage.PdfDocumentBookmark
import com.lunaexplorer.app.storage.PdfDocumentDetails
import com.lunaexplorer.app.storage.PdfDocumentEdits
import com.lunaexplorer.app.storage.PdfEditReader
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfInfoField
import com.lunaexplorer.app.storage.bookmarkRows
import com.lunaexplorer.app.storage.maxPdfBookmarkDepth
import com.lunaexplorer.app.storage.maxPdfBookmarks
import com.lunaexplorer.app.storage.moveBookmark
import com.lunaexplorer.app.storage.removeBookmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun PdfDocumentTools(source: PdfEditReader, plan: PdfEditPlan, activePage: Int, enabled: Boolean,
    modifier: Modifier, onOpenPage: (Int) -> Unit, onChange: (PdfDocumentEdits) -> Unit) {
    var details by remember(source) { mutableStateOf<PdfDocumentDetails?>(null) }
    var failure by remember(source) { mutableStateOf<String?>(null) }
    var showBookmarks by remember(source) { mutableStateOf(true) }
    LaunchedEffect(source) {
        try {
            details = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                source.documentDetails(context::ensureActive)
            }
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not read document details"
        }
    }
    val data = details
    if (data == null) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val message = failure
            if (message == null) CircularProgressIndicator() else Text(message, Modifier.padding(16.dp))
        }
        return
    }

    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(showBookmarks, { showBookmarks = true }, label = { Text("Bookmarks") })
            FilterChip(!showBookmarks, { showBookmarks = false }, label = { Text("Document info") })
        }
        if (showBookmarks) {
            PdfBookmarksPanel(data, plan, activePage, enabled, Modifier.weight(1f), onOpenPage, onChange)
        } else {
            PdfDocumentInfoPanel(data, plan.documentEdits, enabled && data.canEditInfo, Modifier.weight(1f), onChange)
        }
    }
}

@Composable
private fun PdfDocumentInfoPanel(data: PdfDocumentDetails, edits: PdfDocumentEdits, editable: Boolean, modifier: Modifier,
    onChange: (PdfDocumentEdits) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<PdfMetadataRemoval?>(null) }
    var menu by remember { mutableStateOf(false) }
    val initial = if (edits.clearInfo) emptyMap() else data.info
    val fields = (initial + edits.info).filterValues(String::isNotEmpty)
    val hasInfo = data.hasInfo && !edits.clearInfo || fields.isNotEmpty()
    val hasXmp = data.hasXmp && !edits.removeXmp
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { editing = true }, enabled = editable) {
                Icon(Icons.Outlined.Edit, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Edit document info")
            }
            Spacer(Modifier.weight(1f))
            Box {
                ToolIcon(Icons.Outlined.MoreVert, "Document info actions", enabled = editable && (hasInfo || hasXmp)) { menu = true }
                FastDropdownMenu(menu, onDismissRequest = { menu = false }) {
                    if (hasXmp) DropdownMenuItem(text = { Text("Remove embedded XMP") }, onClick = {
                        menu = false
                        removing = PdfMetadataRemoval.XMP
                    })
                    if (hasInfo || hasXmp) DropdownMenuItem(text = { Text("Clear document metadata") }, onClick = {
                        menu = false
                        removing = PdfMetadataRemoval.ALL
                    })
                }
            }
        }
        FastLazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 4.dp)) {
            if (fields.isEmpty()) item { Text("No standard document info", Modifier.padding(vertical = 12.dp)) }
            items(PdfInfoField.entries.filter { it in fields }, key = { it.name }) { field ->
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(field.label, style = MaterialTheme.typography.labelLarge)
                    Text(fields.getValue(field), style = MaterialTheme.typography.bodyMedium)
                }
                HorizontalDivider()
            }
            if (hasXmp) item {
                Text("Embedded XMP present", Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (editing) PdfEditDocumentInfoDialog(fields, onDismiss = { editing = false }, onApply = { updated ->
        val changes = PdfInfoField.entries.mapNotNull { field ->
            val value = updated[field].orEmpty()
            if (value == initial[field].orEmpty()) null else field to value
        }.toMap()
        onChange(edits.copy(info = changes))
        editing = false
    })
    removing?.let { action ->
        val all = action == PdfMetadataRemoval.ALL
        AlertDialog(onDismissRequest = { removing = null }, properties = vaultDialogProperties(),
            title = { Text(if (all) "Clear document metadata?" else "Remove embedded XMP?") },
            text = if (all) { { Text("Document info and embedded XMP will be removed on save.") } } else null,
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = {
                onChange(if (all) edits.copy(info = emptyMap(), clearInfo = data.hasInfo, removeXmp = data.hasXmp)
                    else edits.copy(removeXmp = data.hasXmp))
                removing = null
            }) { Text(if (all) "Clear" else "Remove") } })
    }
}

private enum class PdfMetadataRemoval { XMP, ALL }

@Composable
private fun PdfEditDocumentInfoDialog(original: Map<PdfInfoField, String>, onDismiss: () -> Unit,
    onApply: (Map<PdfInfoField, String>) -> Unit) {
    var values by remember(original) { mutableStateOf(original) }
    var discard by remember(original) { mutableStateOf(false) }
    fun leave() { if (values == original) onDismiss() else discard = true }
    AlertDialog(onDismissRequest = ::leave, properties = vaultDialogProperties(),
        title = { Text("Edit document info") },
        text = {
            Column(Modifier.fastVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (field in PdfInfoField.entries) OutlinedTextField(values[field].orEmpty(), { value ->
                    if (value.length <= 8_192 && '\u0000' !in value) {
                        values = if (value.isEmpty()) values - field else values + (field to value)
                    }
                }, modifier = Modifier.fillMaxWidth(), label = { Text(field.label) }, minLines = 1, maxLines = 3)
            }
        }, dismissButton = { TextButton(::leave) { Text("Cancel") } },
        confirmButton = { TextButton(onClick = { onApply(values) }, enabled = values != original) { Text("Apply") } })
    if (discard) PdfDiscardDocumentDraft(onKeep = { discard = false }, onDiscard = onDismiss)
}

private data class PdfBookmarkDraft(val bookmark: PdfDocumentBookmark?, val parent: Int?, val suggestedPage: Int?)

@Composable
private fun PdfBookmarksPanel(data: PdfDocumentDetails, plan: PdfEditPlan, activePage: Int, enabled: Boolean,
    modifier: Modifier, onOpenPage: (Int) -> Unit, onChange: (PdfDocumentEdits) -> Unit) {
    val nodes = plan.documentEdits.bookmarks ?: data.bookmarks
    val rows = remember(nodes) { nodes.bookmarkRows() }
    val children = remember(nodes) { nodes.groupBy(PdfDocumentBookmark::parent) }
    val pagePositions = remember(plan.pages) { plan.pages.mapIndexed { index, page -> page.sourceIndex to index }.toMap() }
    val editable = enabled && data.canEditBookmarks
    var collapsed by remember { mutableStateOf(emptySet<Int>()) }
    var editing by remember { mutableStateOf<PdfBookmarkDraft?>(null) }
    var removing by remember { mutableStateOf<PdfDocumentBookmark?>(null) }
    fun update(next: List<PdfDocumentBookmark>) {
        val ordered = next.bookmarkRows().map(PdfBookmarkRow::bookmark)
        onChange(plan.documentEdits.copy(bookmarks = ordered.takeUnless { it == data.bookmarks }))
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        TextButton(onClick = { editing = PdfBookmarkDraft(null, null, activePage) }, enabled = editable && nodes.size < maxPdfBookmarks) {
            Icon(Icons.Outlined.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Add bookmark")
        }
        if (rows.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(if (data.invalidBookmarks) "Could not read bookmarks" else "No bookmarks")
        } else {
            val visible = remember(rows, collapsed) {
                buildList {
                    var collapsedDepth: Int? = null
                    for (row in rows) {
                        if (collapsedDepth?.let { row.depth > it } == true) continue
                        add(row)
                        collapsedDepth = row.depth.takeIf { row.bookmark.id in collapsed }
                    }
                }
            }
            FastLazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 8.dp)) {
                items(visible, key = { it.bookmark.id }) { row ->
                    val bookmark = row.bookmark
                    val siblings = children[bookmark.parent].orEmpty()
                    val current = siblings.indexOf(bookmark)
                    val hasChildren = children[bookmark.id].orEmpty().isNotEmpty()
                    val page = pagePositions[bookmark.sourcePage]
                    PdfBookmarkListRow(row, page, hasChildren, bookmark.id !in collapsed, editable,
                        onToggle = { collapsed = if (bookmark.id in collapsed) collapsed - bookmark.id else collapsed + bookmark.id },
                        onOpen = { page?.let(onOpenPage) }, onActions = { dismiss ->
                            DropdownMenuItem(text = { Text("Edit bookmark") }, onClick = {
                                dismiss()
                                editing = PdfBookmarkDraft(bookmark, bookmark.parent, page)
                            })
                            if (nodes.size < maxPdfBookmarks && row.depth + 1 < maxPdfBookmarkDepth) {
                                DropdownMenuItem(text = { Text("Add nested bookmark") }, onClick = {
                                    dismiss()
                                    editing = PdfBookmarkDraft(null, bookmark.id, activePage)
                                })
                            }
                            if (current > 0) DropdownMenuItem(text = { Text("Move up") }, onClick = {
                                dismiss()
                                update(nodes.moveBookmark(bookmark.id, -1))
                            })
                            if (current < siblings.lastIndex) DropdownMenuItem(text = { Text("Move down") }, onClick = {
                                dismiss()
                                update(nodes.moveBookmark(bookmark.id, 1))
                            })
                            DropdownMenuItem(text = { Text("Remove bookmark") }, onClick = { dismiss(); removing = bookmark })
                        })
                }
            }
        }
    }

    editing?.let { draft ->
        PdfBookmarkEditor(draft.bookmark?.title.orEmpty(), draft.suggestedPage, activePage, plan.pages.size,
            adding = draft.bookmark == null, onDismiss = { editing = null }) { title, page ->
            val sourcePage = page?.let { plan.pages[it].sourceIndex } ?: draft.bookmark?.sourcePage
            val bookmark = draft.bookmark
            if (bookmark == null) {
                val id = (nodes.minOfOrNull(PdfDocumentBookmark::id) ?: 0).coerceAtMost(0) - 1
                update(nodes + PdfDocumentBookmark(id, title, sourcePage, draft.parent))
                draft.parent?.let { collapsed = collapsed - it }
            } else update(nodes.map { if (it.id == bookmark.id) it.copy(title = title, sourcePage = sourcePage) else it })
            editing = null
        }
    }
    removing?.let { bookmark ->
        if (children[bookmark.id].orEmpty().isEmpty()) {
            LaunchedEffect(bookmark) { update(nodes.removeBookmark(bookmark.id)); removing = null }
        } else AlertDialog(onDismissRequest = { removing = null }, properties = vaultDialogProperties(),
            title = { Text("Remove bookmark and its nested bookmarks?") },
            text = { Text(bookmark.title) },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = { update(nodes.removeBookmark(bookmark.id)); removing = null }) { Text("Remove") } })
    }
}

@Composable
private fun PdfBookmarkListRow(row: PdfBookmarkRow, page: Int?, hasChildren: Boolean, expanded: Boolean, editable: Boolean,
    onToggle: () -> Unit, onOpen: () -> Unit, onActions: @Composable (dismiss: () -> Unit) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = (row.depth.coerceAtMost(5) * 14).dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (hasChildren) ToolIcon(if (expanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            if (expanded) "Collapse bookmark" else "Expand bookmark", onClick = onToggle)
        else Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f).clickable(enabled = page != null, onClick = onOpen).padding(vertical = 7.dp)) {
            Text(row.bookmark.title.ifBlank { "Untitled bookmark" }, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall)
            if (page != null) Text("Page ${page + 1}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else if (row.bookmark.sourcePage != null) Text("Page removed", style = MaterialTheme.typography.bodySmall)
        }
        if (editable) Box {
            ToolIcon(Icons.Outlined.MoreVert, "Bookmark actions") { menu = true }
            FastDropdownMenu(menu, onDismissRequest = { menu = false }) { onActions { menu = false } }
        }
    }
    HorizontalDivider()
}

@Composable
private fun PdfBookmarkEditor(originalTitle: String, originalPage: Int?, activePage: Int, count: Int, adding: Boolean,
    onDismiss: () -> Unit, onApply: (String, Int?) -> Unit) {
    val initialPage = originalPage?.let { (it + 1).toString() }.orEmpty()
    var title by remember { mutableStateOf(originalTitle) }
    var page by remember { mutableStateOf(initialPage) }
    var discard by remember { mutableStateOf(false) }
    val target = page.toIntOrNull()?.minus(1)?.takeIf { it in 0 until count }
    val validPage = target != null || !adding && initialPage.isEmpty() && page.isEmpty()
    val changed = title != originalTitle || page != initialPage
    fun leave() { if (changed) discard = true else onDismiss() }
    AlertDialog(onDismissRequest = ::leave, properties = vaultDialogProperties(),
        title = { Text(if (adding) "Add bookmark" else "Edit bookmark") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { if (it.length <= 8_192 && '\u0000' !in it) title = it }, Modifier.fillMaxWidth(),
                    label = { Text("Title") }, singleLine = true)
                OutlinedTextField(page, { if (it.length <= 9 && it.all(Char::isDigit)) page = it }, Modifier.fillMaxWidth(),
                    label = { Text("Page (1–$count)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true, isError = !validPage && page.isNotEmpty())
                TextButton(onClick = { page = (activePage + 1).toString() }) { Text("Use current page") }
            }
        }, dismissButton = { TextButton(::leave) { Text("Cancel") } },
        confirmButton = { TextButton(onClick = { onApply(title, target) }, enabled = changed && title.isNotBlank() && validPage) {
            Text(if (adding) "Add" else "Apply")
        } })
    if (discard) PdfDiscardDocumentDraft(onKeep = { discard = false }, onDiscard = onDismiss)
}

@Composable
private fun PdfDiscardDocumentDraft(onKeep: () -> Unit, onDiscard: () -> Unit) {
    AlertDialog(onDismissRequest = onKeep, properties = vaultDialogProperties(), title = { Text("Discard changes?") },
        dismissButton = { TextButton(onKeep) { Text("Keep editing") } },
        confirmButton = { TextButton(onDiscard) { Text("Discard") } })
}
