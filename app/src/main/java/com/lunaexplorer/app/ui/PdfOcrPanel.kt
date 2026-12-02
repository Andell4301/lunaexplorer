package com.lunaexplorer.app.ui

import android.content.ClipData
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditFile
import com.lunaexplorer.app.storage.PdfOcr
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PdfOcrPanel(entry: Entry, file: PdfEditFile, page: Int?, position: Int, count: Int, viewModel: BrowserViewModel,
    canSaveSearchable: Boolean, modifier: Modifier = Modifier, onNavigate: (Int) -> Unit,
    onSave: suspend (NodeRef, String, Boolean, (Int, Int) -> Unit) -> String) {
    val context = LocalContext.current.applicationContext
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val browser by viewModel.state.collectAsState()
    var result by remember(file, page) { mutableStateOf<String?>(null) }
    var message by remember(file, page) { mutableStateOf<String?>(null) }
    var recognizing by remember(file, page) { mutableStateOf(false) }
    var choosing by remember(file) { mutableStateOf(false) }
    var saving by remember(file) { mutableStateOf(false) }
    var progress by remember(file) { mutableStateOf<Pair<Int, Int>?>(null) }
    var pending by remember(file) { mutableStateOf<String?>(null) }
    val status = pending?.let { id -> browser.operations.firstOrNull { it.id == id }?.status }
    LaunchedEffect(status) {
        if (status == null || status == "QUEUED" || status == "RUNNING") return@LaunchedEffect
        message = if (status == "SUCCEEDED") "Searchable PDF saved" else "Could not save the searchable PDF"
        pending = null
    }
    val busy = recognizing || saving || pending != null
    val text = result
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ToolIcon(Icons.AutoMirrored.Outlined.NavigateBefore, "Previous page", enabled = !busy && position > 0) {
                onNavigate(position - 1)
            }
            Text("Page ${position + 1} of $count", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            ToolIcon(Icons.AutoMirrored.Outlined.NavigateNext, "Next page", enabled = !busy && position + 1 < count) {
                onNavigate(position + 1)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(enabled = page != null && file.canCopyText && !busy, onClick = {
                val sourcePage = page ?: return@FilledTonalButton
                message = null
                recognizing = true
                scope.launch {
                    try {
                        result = withContext(Dispatchers.IO) {
                            val cancel = currentCoroutineContext()::ensureActive
                            PdfOcr(context).use { it.recognize(file, sourcePage, cancel).text }
                        }
                    } catch (error: Exception) {
                        ensureActive()
                        message = error.message ?: "Could not recognize text"
                    } catch (_: LinkageError) {
                        message = "The OCR engine could not start"
                    } catch (_: OutOfMemoryError) {
                        message = "This page is too large to recognize"
                    } finally { recognizing = false }
                }
            }) { Text("Recognize page") }
            OutlinedButton(enabled = !busy && canSaveSearchable && file.canCopyText, onClick = { choosing = true }) {
                Text("Save searchable copy")
            }
            if (!text.isNullOrBlank()) TextButton(enabled = !busy, onClick = { scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("PDF OCR", text)))
                message = "Copied"
            } }) { Text("Copy text") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
        val processing = progress
        when {
            processing != null -> Text("Page ${processing.first} of ${processing.second}", style = MaterialTheme.typography.bodySmall)
            page == null -> Text("Blank page", style = MaterialTheme.typography.bodySmall)
            !file.canCopyText -> Text("This PDF restricts copying text", style = MaterialTheme.typography.bodySmall)
            message != null -> Text(message.orEmpty(), Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
            text != null && text.isBlank() -> Text("No text recognized", style = MaterialTheme.typography.bodySmall)
            text == null && !busy -> Text("English · On-device", style = MaterialTheme.typography.labelMedium)
        }
        if (!text.isNullOrBlank()) SelectionContainer {
            FastLazyColumn(Modifier.fillMaxWidth().weight(1f).padding(vertical = 12.dp)) {
                items(text.lineSequence().toList()) { line -> Text(line, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
    if (choosing) {
        val baseName = if (entry.name.endsWith(".pdf", ignoreCase = true)) entry.name.dropLast(4) else entry.name
        SaveToFolderDialog(viewModel, "$baseName-searchable.pdf", browser.preferences.showHidden,
            browser.session.skipVaultTransferWarning, onDismiss = { choosing = false },
            failureMessage = "This PDF could not be made searchable", sourceVault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }) {
                destination, name, confirmed ->
            saving = true
            message = null
            try {
                onSave(destination, name, confirmed) { done, total -> progress = done to total }.also { pending = it }
            } finally {
                progress = null
                saving = false
            }
        }
    }
}
