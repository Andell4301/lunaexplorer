package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.core.PsdBlendMode
import com.lunaexplorer.core.PsdDocument
import com.lunaexplorer.core.PsdLayer
import kotlin.math.roundToInt

internal class PsdLayersPanelState(document: PsdDocument) {
    val scroll = LazyListState()
    val searchScroll = LazyListState()
    val thumbnails = PsdLayerThumbnails(document)
    var selection by mutableStateOf<Int?>(null)
    var openFolders by mutableStateOf(document.layers.filter { it.folderInitiallyOpen == true }.map { it.id }.toSet())
    var searchOpen by mutableStateOf(false)
    var query by mutableStateOf("")
    var collapsedSearchFolders by mutableStateOf(emptySet<Int>())

    fun closeSearch() {
        searchOpen = false
        query = ""
        collapsedSearchFolders = emptySet()
    }
}

@Composable
internal fun rememberPsdLayersPanelState(document: PsdDocument): PsdLayersPanelState =
    remember(document) { PsdLayersPanelState(document) }

private data class LayerRow(val layer: PsdLayer, val name: String, val depth: Int, val parentVisible: Boolean)

private fun layerName(layer: PsdLayer, index: Int): String = layer.name.ifEmpty {
    if (layer.folderInitiallyOpen != null) "Folder ${index + 1}" else "Layer ${index + 1}"
}

private fun layerRows(layers: List<PsdLayer>, openFolders: Set<Int>, query: String, overrides: Map<Int, Boolean>): List<LayerRow> {
    val matching = if (query.isEmpty()) emptySet() else layers.mapIndexedNotNullTo(mutableSetOf()) { index, layer ->
        layer.id.takeIf { layerName(layer, index).contains(query, ignoreCase = true) }
    }
    val paths = matching.toMutableSet()
    if (query.isNotEmpty()) {
        for (layer in layers.asReversed()) {
            if (layer.id in paths) layer.parentId?.let(paths::add)
        }
    }
    val shown = mutableMapOf<Int, LayerRow>()
    val matchedBranches = mutableSetOf<Int>()
    return layers.mapIndexedNotNull { index, layer ->
        val parent = layer.parentId?.let { shown[it] ?: return@mapIndexedNotNull null }
        val matchingParent = parent != null && parent.layer.id in matchedBranches
        if (query.isNotEmpty() && layer.id !in paths && !matchingParent) return@mapIndexedNotNull null
        if (layer.id in matching || matchingParent) matchedBranches += layer.id
        val row = LayerRow(layer, layerName(layer, index), parent?.let { it.depth + 1 } ?: 0,
            parent == null || parent.parentVisible && (overrides[parent.layer.id] ?: parent.layer.visible))
        if (layer.id in openFolders) shown[layer.id] = row
        row
    }
}

@Composable
internal fun PsdLayersPanel(
    draft: PsdDraft,
    state: PsdLayersPanelState,
    soloLayer: Int?,
    canSolo: (Int) -> Boolean,
    onSolo: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val document = draft.document
    val layers = draft.layers
    val overrides = draft.visibilityOverrides
    val focus = LocalFocusManager.current
    val folderIds = remember(layers) { layers.mapNotNullTo(mutableSetOf()) { it.parentId } }
    val siblings = remember(layers) { layers.groupBy(PsdLayer::parentId) }
    val searching = state.query.isNotEmpty()
    val openFolders = if (searching) folderIds - state.collapsedSearchFolders else state.openFolders
    val rows = remember(layers, openFolders, state.query, overrides) { layerRows(layers, openFolders, state.query, overrides) }
    val scroll = if (state.searchOpen) state.searchScroll else state.scroll
    Column(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        LayerPanelHeader(state, layers.size, folderIds)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("psdLayers"), state = scroll) {
            if (rows.isEmpty()) {
                item {
                    Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                        Text(if (searching) "No matching layers" else "No layers", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            items(rows, key = { it.layer.id }) { row ->
                val layer = row.layer
                val selected = layer.id == state.selection
                val folder = layer.folderInitiallyOpen != null
                val expanded = layer.id in openFolders
                val visible = overrides[layer.id] ?: layer.visible
                val colors = MaterialTheme.colorScheme
                val guide = colors.outlineVariant
                val highlight = colors.primary
                val tint = if (selected) colors.onSecondaryContainer else colors.onSurface
                Column(
                    Modifier.fillMaxWidth().background(if (selected) colors.secondaryContainer else Color.Transparent),
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).drawBehind {
                            if (selected) drawRect(highlight, size = Size(3.dp.toPx(), size.height))
                            repeat(row.depth.coerceAtMost(6)) { level ->
                                val x = (13 + level * 10).dp.toPx()
                                drawLine(guide, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                            }
                        }.selectable(selected, onClick = {
                            focus.clearFocus()
                            draft.finishRename()
                            state.selection = layer.id.takeUnless { selected }
                        }).padding(start = (12 + row.depth.coerceAtMost(6) * 10).dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LayerThumbnail(state.thumbnails, layer, expanded, tint)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(row.name, color = tint.copy(alpha = if (row.parentVisible) 1f else .64f),
                                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val blend = layer.blendMode?.takeUnless { it == PsdBlendMode.NORMAL || it == PsdBlendMode.PASS_THROUGH }
                            val opacity = (draft.opacityOverrides[layer.id] ?: layer.opacity).takeUnless { it == 255 }
                            if (blend != null || opacity != null) {
                                val properties = listOfNotNull(blend?.label, opacity?.let { "${(it * 100f / 255).roundToInt()}%" })
                                Text(properties.joinToString(" · "), color = tint.copy(alpha = .72f),
                                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (folder && layer.id in folderIds) {
                            ToolIcon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                if (expanded) "Collapse ${row.name}" else "Expand ${row.name}") {
                                focus.clearFocus()
                                draft.finishRename()
                                if (searching) {
                                    state.collapsedSearchFolders = if (expanded) state.collapsedSearchFolders + layer.id
                                        else state.collapsedSearchFolders - layer.id
                                } else {
                                    state.openFolders = if (expanded) state.openFolders - layer.id else state.openFolders + layer.id
                                }
                            }
                        }
                        val eye = if (visible) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff
                        val eyeColor = tint.copy(alpha = if (row.parentVisible) 1f else .45f)
                        if (document.editable || layer.id in document.visibilityPreviewIds) {
                            IconButton(onClick = {
                                focus.clearFocus()
                                draft.toggleVisibility(layer.id)
                            }) {
                                Icon(eye, if (visible) "Hide ${row.name}" else "Show ${row.name}", tint = eyeColor)
                            }
                        } else {
                            Icon(eye, if (visible) "Visible" else "Hidden", Modifier.padding(12.dp), tint = eyeColor)
                        }
                    }
                    if (selected) {
                        LayerInspector(draft, layer, row.name, siblings.getValue(layer.parentId), layer.id == soloLayer,
                            canSolo(layer.id), { onSolo(layer.id.takeUnless { it == soloLayer }) })
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
            }
        }
    }
}

@Composable
private fun LayerPanelHeader(state: PsdLayersPanelState, layerCount: Int, folders: Set<Int>) {
    val focus = LocalFocusManager.current
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        if (state.searchOpen) {
            val requester = remember { FocusRequester() }
            LaunchedEffect(requester) { requester.requestFocus() }
            TextField(state.query, {
                state.query = it
                state.collapsedSearchFolders = emptySet()
                state.searchScroll.requestScrollToItem(0)
            }, modifier = Modifier.fillMaxWidth().focusRequester(requester).testTag("psdLayerSearch"),
                placeholder = { Text("Search layers") }, singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = {
                    ToolIcon(Icons.Outlined.Close, "Close layer search") {
                        focus.clearFocus()
                        state.closeSearch()
                    }
                }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }))
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (layerCount == 1) "1 layer" else "$layerCount layers", Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge)
                ToolIcon(Icons.Outlined.Search, "Search layers") {
                    focus.clearFocus()
                    state.searchOpen = true
                }
                if (folders.isNotEmpty()) {
                    var menuOpen by remember { mutableStateOf(false) }
                    Box {
                        ToolIcon(Icons.Outlined.UnfoldMore, "Layer folders") { menuOpen = true }
                        DropdownMenu(menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("Expand all") }, enabled = !state.openFolders.containsAll(folders),
                                onClick = {
                                    state.openFolders = folders
                                    menuOpen = false
                                })
                            DropdownMenuItem(text = { Text("Collapse all") }, enabled = state.openFolders.isNotEmpty(), onClick = {
                                state.openFolders = emptySet()
                                menuOpen = false
                            })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LayerThumbnail(thumbnails: PsdLayerThumbnails, layer: PsdLayer, expanded: Boolean, tint: Color) {
    val shape = MaterialTheme.shapes.extraSmall
    Box(Modifier.size(32.dp).clip(shape).background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
        if (layer.folderInitiallyOpen != null) {
            Icon(if (expanded) Icons.Outlined.FolderOpen else Icons.Outlined.Folder, null, Modifier.size(19.dp), tint = tint)
        } else {
            PsdLayerThumbnail(thumbnails, layer.id, Modifier.fillMaxSize(), fallback = {
                Icon(Icons.Outlined.Image, null, Modifier.size(17.dp), tint = tint.copy(alpha = .72f))
            })
        }
    }
}

@Composable
private fun LayerInspector(draft: PsdDraft, layer: PsdLayer, name: String, siblings: List<PsdLayer>,
    solo: Boolean, canSolo: Boolean, onSolo: () -> Unit) {
    val focus = LocalFocusManager.current
    val document = draft.document
    val previewOnly = !document.editable && layer.id in document.opacityPreviewIds
    val modes = remember(document, layer.id) { document.blendModesFor(layer.id) }
    val position = siblings.indexOfFirst { it.id == layer.id }
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
        if (draft.canRename) {
            OutlinedTextField(layer.name, { if (it.length <= PsdDocument.MAX_LAYER_NAME_LENGTH) draft.rename(layer.id, it) },
                modifier = Modifier.fillMaxWidth().testTag("psdLayerName").onFocusChanged {
                    if (!it.isFocused) draft.finishRename(layer.id)
                }, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }), label = { Text("Layer name") })
        }
        val appliedOpacity = draft.opacityOverrides[layer.id] ?: layer.opacity
        var opacity by remember(layer.id, appliedOpacity) { mutableFloatStateOf(appliedOpacity.toFloat()) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Opacity ${(opacity * 100f / 255).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.weight(1f))
            if (previewOnly) Text("Preview only", style = MaterialTheme.typography.labelSmall)
            if (canSolo || solo) {
                IconToggleButton(checked = solo, onCheckedChange = {
                    focus.clearFocus()
                    draft.finishRename()
                    onSolo()
                }) {
                    Icon(Icons.Outlined.CenterFocusStrong, if (solo) "Exit solo" else "Solo $name")
                }
            }
            if (document.canReorderLayers) {
                ToolIcon(Icons.Outlined.ArrowUpward, "Move layer up", enabled = position > 0) {
                    focus.clearFocus()
                    draft.moveLayer(layer.id, -1)
                }
                ToolIcon(Icons.Outlined.ArrowDownward, "Move layer down", enabled = position in 0 until siblings.lastIndex) {
                    focus.clearFocus()
                    draft.moveLayer(layer.id, 1)
                }
            }
        }
        if (document.editable || previewOnly) {
            Slider(opacity, { opacity = it }, modifier = Modifier.semantics { contentDescription = "Opacity" },
                valueRange = 0f..255f, onValueChangeFinished = { draft.setOpacity(layer.id, opacity.roundToInt()) })
        }
        if (modes.isNotEmpty()) {
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = {
                    focus.clearFocus()
                    draft.finishRename()
                    menuOpen = true
                }, modifier = Modifier.semantics { contentDescription = "Blend mode" }) {
                    Text(layer.blendMode?.label ?: "Blend mode")
                    Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
                }
                DropdownMenu(menuOpen, onDismissRequest = { menuOpen = false }) {
                    for (mode in modes) {
                        DropdownMenuItem(
                            text = { Text(mode.label) },
                            onClick = {
                                draft.setBlendMode(layer.id, mode)
                                menuOpen = false
                            },
                            trailingIcon = if (mode == layer.blendMode) {
                                { Icon(Icons.Outlined.Check, null) }
                            } else null,
                        )
                    }
                }
            }
        } else {
            layer.blendMode?.let { Text(it.label, style = MaterialTheme.typography.labelMedium) }
        }
    }
}
