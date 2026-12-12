package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.model.SortOrder
import com.lunaexplorer.app.model.VirtualFolder
import com.lunaexplorer.app.model.VirtualFolderRule
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.model.VirtualRuleField
import com.lunaexplorer.app.model.VirtualRuleMode
import com.lunaexplorer.app.model.VirtualRuleOperator
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageRoot
import com.lunaexplorer.core.isVaultEntry
import java.math.BigDecimal

@Composable
internal fun VirtualFolderEditor(
    original: VirtualFolder,
    state: BrowserState,
    viewModel: BrowserViewModel,
    unlockedVaults: Set<String>,
    onProtectVault: (Boolean) -> Unit,
    onBackChanged: ((() -> Unit)?) -> Unit,
    onClose: () -> Unit,
) {
    val config = remember(state.virtualFolders, unlockedVaults) {
        state.virtualFolders.withoutVaultDefinitions { it.isVaultEntry && it.provider !in unlockedVaults }
    }
    var draft by remember { mutableStateOf(original) }
    var usedVaultRefs by remember { mutableStateOf(original.vaultRefs.toSet()) }
    var sourceChanges by remember { mutableStateOf(emptyMap<NodeRef, VirtualFolderSource>()) }
    var picker by remember { mutableStateOf<VirtualFolderPicker?>(null) }
    var editingSource by remember { mutableStateOf<NodeRef?>(null) }
    var rulePath by remember { mutableStateOf(emptyList<Int>()) }
    var failure by remember { mutableStateOf<String?>(null) }
    if (usedVaultRefs.any { it.provider !in unlockedVaults }) {
        SideEffect { onBackChanged(null); onClose() }
        return
    }
    val sources = (config.sources.associateBy { it.ref } + sourceChanges).values.toList()
    val availableSources = sources.filter { !it.ref.isVaultEntry || it.ref.provider in unlockedVaults }
    val shownSource = availableSources.firstOrNull { it.ref == editingSource }
    val selectedSources = availableSources.filter { it.ref in draft.roots }
    val exclusionLabels = draft.exclusions.mapIndexed { i, ref ->
        draft.exclusionLabels.getOrNull(i) ?: sources.firstOrNull { it.ref == ref }?.title ?: "Folder"
    }
    SideEffect {
        onProtectVault(availableSources.any { it.ref.isVaultEntry } || usedVaultRefs.isNotEmpty())
        onBackChanged(when {
            shownSource != null -> { { editingSource = null } }
            rulePath.isNotEmpty() -> { { rulePath = rulePath.dropLast(1) } }
            else -> onClose
        })
    }
    fun noteVaults(refs: List<NodeRef>) {
        val vaults = refs.filter { it.isVaultEntry }
        if (vaults.isNotEmpty()) {
            onProtectVault(true)
            usedVaultRefs = usedVaultRefs + vaults
        }
    }
    fun change(updated: VirtualFolder) {
        noteVaults(updated.roots + updated.exclusions)
        draft = updated
        failure = null
    }
    fun setSource(source: VirtualFolderSource) {
        noteVaults(listOf(source.ref))
        sourceChanges = sourceChanges + (source.ref to source)
    }
    if (shownSource != null) {
        VirtualSettingsPageStart(shownSource.ref)
        Text(shownSource.title, style = MaterialTheme.typography.titleMedium)
        VirtualSourceOptions(shownSource, viewModel, ::setSource)
        TextButton(onClick = { editingSource = null }) { Text("Done") }
        return
    }
    if (rulePath.isNotEmpty()) {
        VirtualSettingsPageStart(rulePath)
        Text("Rule group", style = MaterialTheme.typography.titleLarge)
        val group = rulePath.fold(draft.rule) { parent, index -> parent.rules[index] as VirtualFolderRule.Group }
        VirtualRuleGroup(group, rulePath.size, onOpen = { rulePath = rulePath + it }) {
            change(draft.copy(rule = draft.rule.replaceGroup(rulePath, it)))
        }
        TextButton(onClick = { rulePath = rulePath.dropLast(1) }) { Text("Done") }
        return
    }
    VirtualSettingsPageStart(original.id)
    Text(if (original.title.isEmpty()) "New virtual folder" else "Edit virtual folder", style = MaterialTheme.typography.titleLarge)
    if (usedVaultRefs.isNotEmpty()) Text("Until vault locks", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(draft.title, { change(draft.copy(title = it)) }, label = { Text("Name") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("virtual-folder-name"))

    SettingsSectionHeading("Sources")
    availableSources.forEach { source ->
        key(source.ref) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val checked = source.ref in draft.roots
                Row(Modifier.weight(1f).heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) { enabled ->
                    change(draft.copy(roots = if (enabled) draft.roots + source.ref else draft.roots - source.ref))
                }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked, onCheckedChange = null)
                    Text(source.title, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
                }
                if (!viewModel.isVirtualSourceNetwork(source.ref)) {
                    ToolIcon(Icons.Outlined.Settings, "Options for ${source.title}", onClick = { editingSource = source.ref })
                }
            }
        }
    }
    OutlinedButton(onClick = { picker = VirtualFolderPicker.SOURCE }) { Text("Add source") }
    if (draft.rule.usesContents() && selectedSources.any { !it.fullText }) {
        val scope = if (selectedSources.any { it.fullText }) "some sources" else "these sources"
        Text("Contents indexing is off for $scope", style = MaterialTheme.typography.bodySmall)
    }

    SettingsSectionHeading("Excluded folders")
    draft.exclusions.forEachIndexed { index, ref ->
        key(ref) {
            val label = exclusionLabels[index]
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                ToolIcon(Icons.Outlined.Close, "Remove exclusion $label", onClick = {
                    change(draft.copy(exclusions = draft.exclusions - ref,
                        exclusionLabels = exclusionLabels.filterIndexed { position, _ -> index != position }))
                })
            }
        }
    }
    OutlinedButton(enabled = selectedSources.isNotEmpty(), onClick = { picker = VirtualFolderPicker.EXCLUSION }) {
        Text("Exclude folder")
    }

    SettingsSectionHeading("Rules")
    VirtualRuleGroup(draft.rule, 0, onOpen = { rulePath = listOf(it) }) { change(draft.copy(rule = it)) }

    SettingsSectionHeading("Display")
    VirtualChoice("Sort", draft.sort, SortOrder.entries, SortOrder::label) { change(draft.copy(sort = it)) }
    SwitchRow("Descending", draft.descending) { change(draft.copy(descending = it)) }
    SwitchRow("Group by sort", draft.sections) { change(draft.copy(sections = it)) }
    SwitchRow("Pin to Home", draft.pinHome) { change(draft.copy(pinHome = it)) }
    SwitchRow("Pin to Sidebar", draft.pinSidebar) { change(draft.copy(pinSidebar = it)) }

    failure?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = draft.title.isNotEmpty() && draft.roots.isNotEmpty(), onClick = {
            if (usedVaultRefs.any { it.provider !in viewModel.unlockedFileVaults.value }) {
                onClose()
                return@Button
            }
            val saved = draft.copy(vaultDependencies = usedVaultRefs)
            val existing = config.folders.any { it.id == saved.id }
            val folders = if (existing) config.folders.map { if (it.id == saved.id) saved else it } else config.folders + saved
            val savedRefs = config.sources.mapTo(HashSet()) { it.ref }
            val next = config.copy(folders = folders, sources = availableSources.filter { it.ref in savedRefs || it.ref in draft.roots })
            try {
                next.validate()
                viewModel.setVirtualFolders(next)
                onClose()
            } catch (error: IllegalArgumentException) {
                failure = error.message ?: "Invalid virtual folder"
            }
        }) { Text("Save") }
        TextButton(onClick = onClose) { Text("Cancel") }
    }
    Spacer(Modifier.height(24.dp))

    picker?.let { mode ->
        val roots = if (mode == VirtualFolderPicker.EXCLUSION) selectedSources.map { StorageRoot(it.ref, it.title) } else null
        ReadableFolderChooser(viewModel, showHidden = true, onDismiss = { picker = null }, roots = roots) { ref, title ->
            picker = null
            when (mode) {
                VirtualFolderPicker.SOURCE -> {
                    if (availableSources.none { it.ref == ref }) setSource(newVirtualSource(ref, title, viewModel))
                    if (ref !in draft.roots) change(draft.copy(roots = draft.roots + ref))
                }
                VirtualFolderPicker.EXCLUSION -> if (ref !in draft.exclusions) {
                    change(draft.copy(exclusions = draft.exclusions + ref, exclusionLabels = exclusionLabels + title))
                }
            }
        }
    }
}

private enum class VirtualFolderPicker { SOURCE, EXCLUSION }

@Composable
private fun VirtualRuleGroup(group: VirtualFolderRule.Group, depth: Int, onOpen: (Int) -> Unit, onChange: (VirtualFolderRule.Group) -> Unit) {
    VirtualChoice("Match", group.mode, VirtualRuleMode.entries, VirtualRuleMode::label) { onChange(group.copy(mode = it)) }
    group.rules.forEachIndexed { index, rule ->
        OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.padding(10.dp)) {
                when (rule) {
                    is VirtualFolderRule.Group -> SettingsLink("${rule.mode.label} of ${rule.rules.size}", "") { onOpen(index) }
                    is VirtualFolderRule.Predicate -> VirtualPredicate(rule) { changed ->
                        onChange(group.copy(rules = group.rules.toMutableList().also { it[index] = changed }))
                    }
                }
                TextButton(onClick = { onChange(group.copy(rules = group.rules.filterIndexed { position, _ -> index != position })) }) {
                    Text(if (rule is VirtualFolderRule.Group) "Remove group" else "Remove rule")
                }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = depth < 12, onClick = {
            onChange(group.copy(rules = group.rules + VirtualRuleField.NAME.newPredicate()))
        }) { Text("Add rule") }
        OutlinedButton(enabled = depth < 11, onClick = {
            onChange(group.copy(rules = group.rules + VirtualFolderRule.Group()))
            onOpen(group.rules.size)
        }) { Text("Add group") }
    }
}

private fun VirtualFolderRule.Group.replaceGroup(path: List<Int>, replacement: VirtualFolderRule.Group): VirtualFolderRule.Group {
    if (path.isEmpty()) return replacement
    val index = path.first()
    val group = rules[index] as VirtualFolderRule.Group
    return copy(rules = rules.toMutableList().also { it[index] = group.replaceGroup(path.drop(1), replacement) })
}

private fun VirtualFolderRule.usesContents(): Boolean = when (this) {
    is VirtualFolderRule.Group -> rules.any { it.usesContents() }
    is VirtualFolderRule.Predicate -> field == VirtualRuleField.CONTENT
}

private fun VirtualRuleField.newPredicate() = VirtualFolderRule.Predicate(this, operators.first(), if (this == VirtualRuleField.KIND) "file" else "")

@Composable
private fun VirtualPredicate(rule: VirtualFolderRule.Predicate, onChange: (VirtualFolderRule.Predicate) -> Unit) {
    val field = rule.field
    VirtualChoice("Field", field, VirtualRuleField.entries, VirtualRuleField::label) { onChange(it.newPredicate()) }
    if (field.operators.size > 1) VirtualChoice("Operator", rule.operator, field.operators, VirtualRuleOperator::label) {
        onChange(rule.copy(operator = it))
    }
    when (field) {
        VirtualRuleField.KIND -> VirtualChoice("Kind", rule.value, listOf("file", "folder"), { it.replaceFirstChar(Char::uppercase) }) {
            onChange(rule.copy(value = it))
        }
        VirtualRuleField.SIZE -> VirtualSizeInput(rule.value) { onChange(rule.copy(value = it)) }
        else -> {
            val label = when (field) {
                VirtualRuleField.MODIFIED, VirtualRuleField.CAPTURED -> "Days"
                VirtualRuleField.WIDTH, VirtualRuleField.HEIGHT -> "Pixels"
                VirtualRuleField.DURATION -> "Seconds"
                VirtualRuleField.CONTENT -> "Text"
                VirtualRuleField.TAG -> "Tag"
                VirtualRuleField.MIME_TYPE -> "MIME type"
                else -> "Value"
            }
            val numeric = field in setOf(VirtualRuleField.MODIFIED, VirtualRuleField.CAPTURED, VirtualRuleField.WIDTH,
                VirtualRuleField.HEIGHT, VirtualRuleField.DURATION)
            OutlinedTextField(rule.value, { onChange(rule.copy(value = it)) }, label = { Text(label) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
                modifier = Modifier.fillMaxWidth())
        }
    }
    if (field == VirtualRuleField.MIME_TYPE) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("Images" to "image/", "Video" to "video/", "Audio" to "audio/", "PDF" to "application/pdf").forEach { (label, mime) ->
            val operator = if (mime.endsWith('/')) VirtualRuleOperator.STARTS_WITH else VirtualRuleOperator.EQUALS
            FilterChip(rule.value == mime && rule.operator == operator, onClick = { onChange(rule.copy(operator = operator, value = mime)) },
                label = { Text(label) })
        }
    }
}

@Composable
private fun <T> VirtualChoice(label: String, selected: T, values: List<T>, name: (T) -> String, onChange: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label · ${name(selected)}", Modifier.weight(1f))
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
        }
        FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            values.forEach { option ->
                DropdownMenuItem(text = { Text(name(option)) }, onClick = { expanded = false; onChange(option) })
            }
        }
    }
}

private val virtualSizeUnits = mapOf("" to 1L, "B" to 1L, "KB" to 1_000L, "MB" to 1_000_000L, "GB" to 1_000_000_000L,
    "KIB" to (1L shl 10), "MIB" to (1L shl 20), "GIB" to (1L shl 30), "TIB" to (1L shl 40))
private val virtualSizePattern = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(B|KB|MB|GB|KiB|MiB|GiB|TiB)?", RegexOption.IGNORE_CASE)

private fun virtualSizeBytes(text: String): String {
    val (number, unit) = virtualSizePattern.matchEntire(text.trim())?.destructured ?: return text
    return try {
        (BigDecimal(number) * virtualSizeUnits.getValue(unit.uppercase()).toBigDecimal()).longValueExact().toString()
    } catch (_: ArithmeticException) {
        text
    }
}

@Composable
private fun VirtualSizeInput(bytes: String, onChange: (String) -> Unit) {
    var input by remember { mutableStateOf(bytes) }
    LaunchedEffect(bytes) { if (virtualSizeBytes(input) != bytes) input = bytes }
    OutlinedTextField(input, onValueChange = { input = it; onChange(virtualSizeBytes(it)) }, label = { Text("Size (B, MB, MiB…)") },
        singleLine = true, isError = bytes.isNotEmpty() && bytes.toLongOrNull()?.let { it >= 0 } != true,
        modifier = Modifier.fillMaxWidth())
}
