package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.Entry
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun FileTagsDialog(entries: List<Entry>, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val store = viewModel.fileAnnotations
    val refs = remember(entries) { entries.map { it.ref }.distinct() }
    var knownTags by remember(refs) { mutableStateOf<Set<String>?>(null) }
    var counts by remember(refs) { mutableStateOf(emptyMap<String, Int>()) }
    var changes by remember(refs) { mutableStateOf(emptyMap<String, ToggleableState>()) }
    var name by remember(refs) { mutableStateOf("") }
    var saving by remember(refs) { mutableStateOf(false) }
    var error by remember(refs) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(refs) {
        try {
            val assigned = store.get(refs).values.flatMap { it.tags }
            counts = assigned.groupingBy { it }.eachCount()
            knownTags = store.listTags() + counts.keys
        } catch (_: Exception) {
            ensureActive()
            error = "Could not read file tags"
        }
    }

    fun original(tag: String): ToggleableState = when (counts[tag] ?: 0) {
        0 -> ToggleableState.Off
        refs.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }

    fun select(tag: String, value: ToggleableState) {
        changes = if (value == original(tag)) changes - tag else changes + (tag to value)
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = vaultDialogProperties(),
        title = { Text("Edit file tags") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val available = knownTags
                if (available == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (available != null) {
                    OutlinedTextField(name, { name = it }, label = { Text("Tag name") }, singleLine = true,
                        enabled = !saving, modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = {
                        knownTags = available + name
                        select(name, ToggleableState.On)
                        name = ""
                    }, enabled = !saving && name.isNotBlank()) { Text("Add tag") }
                    LazyColumn(Modifier.heightIn(max = 220.dp)) {
                        items(available.sorted(), key = { it }) { tag ->
                            val state = changes[tag] ?: original(tag)
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).triStateToggleable(
                                state = state, enabled = !saving, role = Role.Checkbox, onClick = {
                                    val next = when (state) {
                                        ToggleableState.On -> ToggleableState.Off
                                        ToggleableState.Off -> if (original(tag) == ToggleableState.Indeterminate)
                                            ToggleableState.Indeterminate else ToggleableState.On
                                        ToggleableState.Indeterminate -> ToggleableState.On
                                    }
                                    select(tag, next)
                                }), verticalAlignment = Alignment.CenterVertically) {
                                TriStateCheckbox(state, onClick = null, enabled = !saving)
                                Text(tag, Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                    Text("Moving items outside Luna may lose tags.", style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") } },
        confirmButton = {
            TextButton(enabled = changes.isNotEmpty() && !saving, onClick = {
                val add = changes.filterValues { it == ToggleableState.On }.keys
                val remove = changes.filterValues { it == ToggleableState.Off }.keys
                saving = true
                error = null
                scope.launch {
                    try {
                        store.changeTags(refs, add, remove)
                        onDismiss()
                    } catch (_: Exception) {
                        ensureActive()
                        error = "Could not save file tags"
                    } finally {
                        saving = false
                    }
                }
            }) { Text("Save") }
        },
    )
}
