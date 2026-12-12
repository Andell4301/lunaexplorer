package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateLeft
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DragIndicator
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfBlankPageSize
import com.lunaexplorer.app.storage.PdfEditReader
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.editPageInfo
import kotlin.math.roundToInt

private enum class PageOrganizerDialog { RANGE, MOVE, INSERT, DELETE }

private data class PdfPageDrag(val ids: Set<Int>, val pointer: Offset)
private data class PdfPageDrop(val id: Int, val position: Int, val after: Boolean)

private class PdfPageGridCoordinates {
    var viewport: LayoutCoordinates? = null
    val cards = mutableMapOf<Int, LayoutCoordinates>()
    val handles = mutableMapOf<Int, LayoutCoordinates>()

    fun bounds(coordinates: LayoutCoordinates?): Rect? {
        val parent = viewport?.takeIf { it.isAttached } ?: return null
        return coordinates?.takeIf { it.isAttached }?.let { parent.localBoundingBoxOf(it, clipBounds = false) }
    }
}

@Composable
internal fun PdfPageOrganizer(
    file: PdfEditReader,
    plan: PdfEditPlan,
    current: Int,
    editable: Boolean,
    modifier: Modifier,
    onOpen: (Int) -> Unit,
    onChange: (List<PdfEditPage>, Int) -> Unit,
    onExtract: (List<PdfEditPage>) -> Unit,
) {
    val pages = plan.pages
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = current)
    val layout = remember { PdfPageGridCoordinates() }
    var selected by remember(file) { mutableStateOf(emptySet<Int>()) }
    var drag by remember(file, pages, editable) { mutableStateOf<PdfPageDrag?>(null) }
    var dialog by remember(file) { mutableStateOf<PageOrganizerDialog?>(null) }
    var choosing by remember(file) { mutableStateOf(false) }
    val indices = pages.indices.filterTo(linkedSetOf()) { pages[it].sourceIndex in selected }
    val selectedPages = indices.map(pages::get)
    val selection = selectedPages.mapTo(hashSetOf(), PdfEditPage::sourceIndex)
    val haptics = LocalHapticFeedback.current
    val direction = LocalLayoutDirection.current
    val density = LocalDensity.current

    fun update(next: List<PdfEditPage>) {
        if (next == pages) return
        val focus = next.indexOfFirst { it.sourceIndex == pages[current].sourceIndex }
        onChange(next, if (focus >= 0) focus else current.coerceAtMost(next.lastIndex))
    }
    fun choosePages(indices: Iterable<Int>) {
        selected = indices.mapTo(hashSetOf()) { pages[it].sourceIndex }
    }
    fun toggle(id: Int) {
        selected = if (id in selected) selected - id else selected + id
    }
    fun rotate(steps: Int) {
        update(pages.map { page ->
            if (page.sourceIndex in selection) page.copy(quarterTurns = Math.floorMod(page.quarterTurns + steps, 4)) else page
        })
    }
    fun closestDrop(pointer: Offset): PdfPageDrop? {
        val visible = grid.layoutInfo.visibleItemsInfo.mapNotNull { item ->
            val id = pages.getOrNull(item.index)?.sourceIndex ?: return@mapNotNull null
            layout.bounds(layout.cards[id])?.let { Triple(item.index, id, it) }
        }
        val (index, id, rect) = visible.minByOrNull { (_, _, bounds) ->
            val dx = pointer.x - pointer.x.coerceIn(bounds.left, bounds.right)
            val dy = pointer.y - pointer.y.coerceIn(bounds.top, bounds.bottom)
            dx * dx + dy * dy
        } ?: return null
        val after = when {
            pointer.y < rect.top -> false
            pointer.y > rect.bottom -> true
            direction == LayoutDirection.Ltr -> pointer.x >= rect.center.x
            else -> pointer.x <= rect.center.x
        }
        return PdfPageDrop(id, index + if (after) 1 else 0, after)
    }
    val latestDrop by rememberUpdatedState(::closestDrop)
    val dragSelection by rememberUpdatedState(selection)
    val dropPages by rememberUpdatedState<(PdfPageDrag) -> Unit> { active ->
        latestDrop(active.pointer)?.let { update(movePdfPageBlock(pages, active.ids, it.position)) }
    }
    val clearSelection = indices.isNotEmpty() && editable
    BackHandler(enabled = clearSelection) { selected = emptySet() }

    LaunchedEffect(drag != null, grid) {
        if (drag == null) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val active = drag ?: break
            val height = layout.viewport?.size?.height?.toFloat() ?: 0f
            val edge = with(density) { minOf(58.dp.toPx(), height / 3f) }
            val pitch = if (edge <= 0f) 0f else when {
                active.pointer.y < edge -> (active.pointer.y - edge) / edge
                active.pointer.y > height - edge -> (active.pointer.y - height + edge) / edge
                else -> 0f
            }.coerceIn(-1f, 1f)
            val elapsed = ((now - previous) / 1_000_000_000f).coerceAtMost(.05f)
            if (pitch != 0f) grid.scrollBy(with(density) { 900.dp.toPx() } * pitch * elapsed)
            previous = now
        }
    }

    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (indices.isEmpty()) "Pages · ${pages.size}" else "${indices.size} selected",
                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (editable) {
                    Box {
                        TextButton(onClick = { choosing = true }) {
                            Text("Select")
                            Icon(Icons.Outlined.ArrowDropDown, null)
                        }
                        FastDropdownMenu(choosing, onDismissRequest = { choosing = false }) {
                            DropdownMenuItem(text = { Text("Select range") }, onClick = {
                                choosing = false
                                dialog = PageOrganizerDialog.RANGE
                            })
                            DropdownMenuItem(text = { Text("Select odd pages") }, onClick = {
                                choosing = false
                                choosePages(pages.indices.filter { it % 2 == 0 })
                            })
                            DropdownMenuItem(text = { Text("Select even pages") }, enabled = pages.size > 1, onClick = {
                                choosing = false
                                choosePages(pages.indices.filter { it % 2 == 1 })
                            })
                            DropdownMenuItem(text = { Text("Select all") }, onClick = {
                                choosing = false
                                choosePages(pages.indices)
                            })
                        }
                    }
                    if (clearSelection) ToolIcon(Icons.Outlined.Close, "Clear page selection") { selected = emptySet() }
                    ToolIcon(Icons.Outlined.Add, "Insert blank page") { dialog = PageOrganizerDialog.INSERT }
                }
            }
        }
        if (clearSelection) Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 7.dp), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                ToolIcon(Icons.AutoMirrored.Outlined.RotateLeft, "Rotate pages left") { rotate(-1) }
                ToolIcon(Icons.AutoMirrored.Outlined.RotateRight, "Rotate pages right") { rotate(1) }
                ToolIcon(Icons.Outlined.SwapVert, "Move pages to position", enabled = indices.size < pages.size) {
                    dialog = PageOrganizerDialog.MOVE
                }
                ToolIcon(Icons.Outlined.FileDownload, "Extract selected pages") { onExtract(selectedPages) }
                ToolIcon(Icons.Outlined.DeleteOutline, "Delete selected pages", enabled = indices.size < pages.size) {
                    dialog = PageOrganizerDialog.DELETE
                }
            }
        }

        val reorder = if (editable) Modifier.pointerInput(file, pages, grid) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val pageId = layout.handles.entries.firstOrNull { (_, handle) ->
                    layout.bounds(handle)?.contains(down.position) == true
                }?.key ?: return@awaitEachGesture
                val ids = dragSelection.takeIf { pageId in it } ?: setOf(pageId)
                if (ids.size == pages.size) return@awaitEachGesture
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } > 1) break
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        if (drag != null || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            if (drag == null) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            val active = PdfPageDrag(ids, change.position)
                            change.consume()
                            drag = if (change.pressed) active else null
                            if (!change.pressed) dropPages(active)
                        }
                        if (!change.pressed) break
                    }
                } finally { drag = null }
            }
        } else Modifier
        Box(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { layout.viewport = it }.then(reorder)) {
            val active = drag
            val target = active?.let { closestDrop(it.pointer) }
            FastLazyVerticalGrid(GridCells.Adaptive(136.dp), Modifier.fillMaxSize(), state = grid,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                itemsIndexed(pages, key = { _, page -> page.sourceIndex }) { index, page ->
                    val id = page.sourceIndex
                    DisposableEffect(id) {
                        onDispose {
                            layout.cards.remove(id)
                            layout.handles.remove(id)
                        }
                    }
                    val checked = id in selection
                    Box(Modifier.onGloballyPositioned { layout.cards[id] = it }) {
                        PdfPageTile(file, page, index, index == current, checked, clearSelection, editable, canDrag = pages.size > 1,
                            modifier = Modifier.alpha(if (active != null && id in active.ids) .53f else 1f),
                            onOpen = { onOpen(index) }, onToggle = { toggle(id) }, onHandle = { layout.handles[id] = it },
                            onMove = {
                                if (!checked) selected = setOf(id)
                                dialog = PageOrganizerDialog.MOVE
                            })
                        if (target?.id == id) Box(Modifier.matchParentSize()) {
                            Box(Modifier.align(if (target.after) Alignment.CenterEnd else Alignment.CenterStart)
                                .fillMaxHeight().width(3.dp).background(MaterialTheme.colorScheme.primary))
                        }
                    }
                }
            }
        }
    }

    val dismiss = { dialog = null }
    when (dialog) {
        PageOrganizerDialog.RANGE -> PdfPageRangeDialog(pages.size, dismiss) { parsed ->
            choosePages(parsed)
            dismiss()
        }
        PageOrganizerDialog.MOVE -> if (selection.isNotEmpty()) PdfMovePagesDialog(
            pages.size - selection.size + 1, indices.first() + 1, dismiss,
        ) { position ->
            val rest = pages.filterNot { it.sourceIndex in selection }
            update(rest.take(position) + selectedPages + rest.drop(position))
            dismiss()
        }
        PageOrganizerDialog.INSERT -> {
            val focused = pages[current]
            val original = file.editPageInfo(focused)
            val size = if (focused.quarterTurns % 2 == 0) PdfBlankPageSize(original.width, original.height)
                else PdfBlankPageSize(original.height, original.width)
            PdfInsertBlankDialog(pages.size + 1, (indices.lastOrNull() ?: current) + 2, size, dismiss) { position, chosen ->
                selected = emptySet()
                onChange(plan.withBlankPdfPage(position, chosen), position)
                grid.requestScrollToItem(position)
                dismiss()
            }
        }
        PageOrganizerDialog.DELETE -> if (selection.isNotEmpty()) AlertDialog(onDismissRequest = dismiss,
            properties = vaultDialogProperties(),
            title = { Text(if (indices.size == 1) "Delete page ${indices.first() + 1}?" else "Delete ${indices.size} pages?") },
            confirmButton = { TextButton(onClick = {
                update(pages.filterNot { it.sourceIndex in selection })
                selected = emptySet()
                dismiss()
            }) { Text("Delete") } }, dismissButton = { TextButton(dismiss) { Text("Cancel") } })
        null -> Unit
    }
}

@Composable
private fun PdfPageTile(file: PdfEditReader, page: PdfEditPage, index: Int, current: Boolean, checked: Boolean,
    selecting: Boolean, editable: Boolean, canDrag: Boolean, modifier: Modifier, onOpen: () -> Unit,
    onToggle: () -> Unit, onHandle: (LayoutCoordinates) -> Unit, onMove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ElevatedCard(modifier, colors = CardDefaults.elevatedCardColors(containerColor = when {
        checked -> colors.primaryContainer
        current -> colors.secondaryContainer
        else -> colors.surfaceContainer
    })) {
        val display = pdfEditorPageSize(file, page)
        val tileClick = if (selecting) onToggle else onOpen
        Box(Modifier.fillMaxWidth().height(132.dp).combinedClickable(role = Role.Button,
            onClickLabel = if (selecting) "Select page ${index + 1}" else "Open page ${index + 1}",
            onLongClickLabel = "Select page ${index + 1}", onLongClick = onToggle.takeIf { editable },
            onClick = tileClick).padding(8.dp), contentAlignment = Alignment.Center) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val aspect = display.width.toFloat() / display.height
                val w = minOf(maxWidth, maxHeight * aspect)
                val h = minOf(maxHeight, maxWidth / aspect)
                PdfPageThumbnail(file, page, index + 1, Modifier.size(w, h))
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text((index + 1).toString(), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1)
            if (editable) {
                Checkbox(checked, { onToggle() }, Modifier.semantics { contentDescription = "Select page ${index + 1}" })
                Box(Modifier.onGloballyPositioned(onHandle)) { ToolIcon(Icons.Outlined.DragIndicator, "Reorder page ${index + 1}",
                    enabled = canDrag, onClick = onMove) }
            }
        }
    }
}

@Composable
private fun PdfPageRangeDialog(pageCount: Int, onDismiss: () -> Unit, onApply: (Set<Int>) -> Unit) {
    var value by remember { mutableStateOf("") }
    val range = remember(value, pageCount) { parsePdfPageRange(value, pageCount) }
    AlertDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(), title = { Text("Select page range") },
        text = { OutlinedTextField(value, { value = it.take(256) }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Pages 1–$pageCount") }, placeholder = { Text("1–3, 5, 8–10") },
            isError = value.isNotBlank() && range == null, singleLine = true) },
        confirmButton = { TextButton(onClick = { range?.let(onApply) }, enabled = range != null) { Text("Select") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable
private fun PdfMovePagesDialog(lastPosition: Int, initialPosition: Int, onDismiss: () -> Unit, onMove: (Int) -> Unit) {
    var position by remember { mutableStateOf(initialPosition.coerceAtMost(lastPosition).toString()) }
    val target = position.toIntOrNull()?.takeIf { it in 1..lastPosition }
    AlertDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(), title = { Text("Move pages") },
        text = { PdfPagePosition(position, { position = it }, lastPosition) },
        confirmButton = { TextButton(onClick = { target?.let { onMove(it - 1) } }, enabled = target != null) { Text("Move") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable
private fun PdfInsertBlankDialog(lastPosition: Int, initialPosition: Int, matching: PdfBlankPageSize, onDismiss: () -> Unit,
    onInsert: (Int, PdfBlankPageSize) -> Unit,
) {
    val sizes = listOf("Match page" to matching, "A4" to PdfBlankPageSize(595.28f, 841.89f), "Letter" to PdfBlankPageSize(612f, 792f))
    var size by remember { mutableIntStateOf(0) }
    var position by remember { mutableStateOf(initialPosition.coerceAtMost(lastPosition).toString()) }
    val target = position.toIntOrNull()?.takeIf { it in 1..lastPosition }
    AlertDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(), title = { Text("Insert blank page") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    sizes.forEachIndexed { index, (label, _) ->
                        FilterChip(index == size, { size = index }, label = { Text(label) })
                    }
                }
                PdfPagePosition(position, { position = it }, lastPosition)
            }
        }, confirmButton = { TextButton(onClick = { target?.let { onInsert(it - 1, sizes[size].second) } },
            enabled = target != null) { Text("Insert") } }, dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable
private fun PdfPagePosition(value: String, onValue: (String) -> Unit, lastPosition: Int) {
    OutlinedTextField(value, { if (it.length <= 9 && it.all(Char::isDigit)) onValue(it) }, Modifier.fillMaxWidth(),
        label = { Text("Position 1–$lastPosition") }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}
