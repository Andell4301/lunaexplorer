package com.lunaexplorer.app.ui

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.JsonTreeDocument
import com.lunaexplorer.core.JsonTreeKind
import com.lunaexplorer.core.JsonTreeMatch
import com.lunaexplorer.core.JsonTreeNode
import com.lunaexplorer.core.JsonTreeSearch
import com.lunaexplorer.core.JsonValueEdit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToInt

private val jsonRowHeight = 44.dp
private const val JSON_TEXT_LIMIT = 64 * 1024
private const val JSON_PAGE_ROWS = 48
private const val JSON_CACHED_PAGES = 24
private const val JSON_PREORDER_PAGE_ROWS = 24
private const val JSON_PREORDER_CACHED_PAGES = 8
private const val JSON_SEARCH_PAGE = 100

private enum class JsonLookupMode { FIND, POINTER }

@Composable
internal fun JsonViewer(entry: Entry, viewModel: BrowserViewModel, onDismiss: () -> Unit,
    onShowSource: (Entry, ViewerKind) -> Unit) {
    var liveEntry by remember(entry.ref) { mutableStateOf(entry) }
    var generation by remember(entry.ref) { mutableIntStateOf(0) }
    var revealIndex by remember(entry.ref) { mutableStateOf<Int?>(null) }
    var session by remember(entry.ref, generation) { mutableStateOf<JsonViewerSession?>(null) }
    var failure by remember(entry.ref, generation) { mutableStateOf<String?>(null) }
    var editing by remember(entry.ref, generation) { mutableStateOf<JsonTreeNode?>(null) }
    var format by remember(entry.ref) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(entry.ref, generation) {
        try {
            viewModel.files.withJsonDocument(liveEntry) { document, editTarget ->
                session = JsonViewerSession(document, editTarget)
                viewModel.awaitViewerClose(entry.ref)
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failure = error.message ?: "This JSON file could not be opened."
        } finally {
            session = null
        }
    }
    val current = session
    val sourceViews: @Composable (() -> Unit) -> Unit = { dismiss ->
        if (fitsTextViewer(liveEntry)) {
            DropdownMenuItem(text = { Text("Code view") }, onClick = {
                dismiss()
                onShowSource(liveEntry, ViewerKind.CODE)
            })
            DropdownMenuItem(text = { Text("Text view") }, onClick = {
                dismiss()
                onShowSource(liveEntry, ViewerKind.TEXT)
            })
        }
    }
    val editTarget = current?.editTarget
    val onEditValue: ((JsonTreeNode) -> Unit)? = if (editTarget == null) null else { node -> editing = node }
    Column(Modifier.fillMaxSize().imePadding().windowInsetsPadding(WindowInsets.safeDrawing.only(
        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
        if (current == null) {
            ViewerBar(liveEntry.name, onDismiss, liveEntry, viewModel, subtitle = "JSON",
                closeOnRename = true, menuItems = sourceViews)
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) } ?: CircularProgressIndicator()
            }
        } else {
            JsonContent(liveEntry, viewModel, current, onDismiss, sourceViews, onEditValue,
                onFormat = { format = it }, revealIndex = revealIndex, onRevealed = { revealIndex = null })
        }
    }
    format?.let { pretty -> JsonFormatSaveDialog(liveEntry, pretty, viewModel, onDismiss = { format = null }) }
    val edited = editing
    if (current != null && editTarget != null && edited != null) {
        JsonEditValueDialog(viewModel, editTarget, edited, readValue = { current.valueForEdit(edited) },
            onDismiss = { editing = null }, onSaved = { updated ->
                editing = null
                liveEntry = updated
                revealIndex = edited.preorderIndex
                generation++
            })
    }
}

@Composable
private fun ColumnScope.JsonContent(entry: Entry, viewModel: BrowserViewModel, session: JsonViewerSession,
    onDismiss: () -> Unit, sourceViews: @Composable (() -> Unit) -> Unit, onEditValue: ((JsonTreeNode) -> Unit)?, onFormat: (Boolean) -> Unit,
    revealIndex: Int?, onRevealed: () -> Unit) {
    val root = remember(session) { JsonLocation(session.root, null) }
    var disclosures by remember(root) {
        mutableStateOf<Map<Int, JsonDisclosure>>(if (root.node.childCount == 0) emptyMap() else
            mapOf(root.node.preorderIndex to JsonDisclosure(root, open = true)))
    }
    var inspecting by remember(root) { mutableStateOf<JsonLocation?>(null) }
    var lookup by remember(root) { mutableStateOf<JsonLookupMode?>(null) }
    var selected by remember(root) { mutableStateOf<Long?>(null) }
    var jump by remember(root) { mutableStateOf<JsonLocation?>(null) }
    var showColors by remember(root) { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    val rows = remember(root, disclosures) { JsonVisibleRows(root, disclosures) }
    val rootChoice = disclosures[root.node.preorderIndex]
    val allExpanded = disclosures.size == 1 && rootChoice?.subtree == true && rootChoice.open != false
    fun resetTree(expandAll: Boolean) {
        disclosures = if (expandAll) mapOf(root.node.preorderIndex to JsonDisclosure(root, subtree = true)) else emptyMap()
        selected = null
        jump = null
        inspecting = null
        lookup = null
        scroll.requestScrollToItem(0)
    }
    fun toggle(location: JsonLocation) {
        val index = location.node.preorderIndex
        val choice = disclosures[index] ?: JsonDisclosure(location)
        val recursive = disclosures.defaultOpen(location)
        val next = !(choice.open ?: recursive)
        val updated = choice.copy(open = next.takeIf { it != recursive })
        disclosures = if (updated.open == null && updated.subtree == null) disclosures - index
            else disclosures + (index to updated)
    }
    fun toggleSubtree(location: JsonLocation, open: Boolean) {
        val node = location.node
        val first = node.preorderIndex
        val end = first + node.subtreeCount
        val updated = disclosures.filterKeys { it !in first until end }.toMutableMap()
        if (open != updated.defaultOpen(location.parent)) {
            updated[first] = JsonDisclosure(location, subtree = open)
        }
        disclosures = updated
        inspecting = null
        jump = location
    }
    fun reveal(target: JsonLocation) {
        val ancestors = ArrayList<JsonLocation>()
        var ancestor = target.parent
        while (ancestor != null) {
            ancestors += ancestor
            ancestor = ancestor.parent
        }
        var recursive = false
        val updated = disclosures.toMutableMap()
        for (location in ancestors.asReversed()) {
            val index = location.node.preorderIndex
            val choice = updated[index] ?: JsonDisclosure(location)
            recursive = choice.subtree ?: recursive
            if (!(choice.open ?: recursive)) {
                val opened = choice.copy(open = true.takeUnless { recursive })
                if (opened.open == null && opened.subtree == null) updated.remove(index) else updated[index] = opened
            }
        }
        disclosures = updated
        selected = target.node.offset
        jump = target
        lookup = null
        inspecting = null
    }
    LaunchedEffect(session, revealIndex) {
        val index = revealIndex ?: return@LaunchedEffect
        if (index < root.node.subtreeCount) {
            try {
                reveal(session.preorder(index))
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
        onRevealed()
    }
    fun back() {
        when {
            inspecting != null -> inspecting = null
            lookup != null -> lookup = null
            else -> onDismiss()
        }
    }
    BackHandler(inspecting != null || lookup != null, onBack = ::back)
    ViewerBar(entry.name, ::back, entry, viewModel, subtitle = "Valid JSON", closeOnRename = true,
        menuItems = { dismiss ->
            sourceViews(dismiss)
            DropdownMenuItem(text = { Text("Go to pointer") }, onClick = {
                dismiss()
                inspecting = null
                lookup = JsonLookupMode.POINTER
            })
            DropdownMenuItem(text = { Text("Expand all") }, enabled = root.node.childCount > 0 && !allExpanded, onClick = {
                dismiss()
                resetTree(expandAll = true)
            })
            DropdownMenuItem(text = { Text("Collapse all") }, enabled = disclosures.isNotEmpty(), onClick = {
                dismiss()
                resetTree(expandAll = false)
            })
            DropdownMenuItem(text = { Text("Code colors") }, onClick = { dismiss(); showColors = true })
            DropdownMenuItem(text = { Text("Pretty-print copy") }, onClick = { dismiss(); onFormat(true) })
            DropdownMenuItem(text = { Text("Minify copy") }, onClick = { dismiss(); onFormat(false) })
        }) {
        IconButton(onClick = {
            inspecting = null
            lookup = if (lookup == JsonLookupMode.FIND) null else JsonLookupMode.FIND
        }) { Icon(Icons.Outlined.Search, "Find in JSON") }
    }
    val tool = lookup
    val detail = inspecting
    when {
        detail != null -> JsonInspector(session, detail, onSubtree = { toggleSubtree(detail, it) }, onEditValue = onEditValue,
            modifier = Modifier.weight(1f).fillMaxWidth())
        tool != null -> JsonLookup(session, tool, onReveal = { reveal(it.location()) }, onClose = { lookup = null },
            modifier = Modifier.weight(1f).fillMaxWidth())
        else -> {
            LaunchedEffect(jump) {
                val target = jump ?: return@LaunchedEffect
                rows.indexOf(target)?.let { scroll.requestScrollToItem(it) }
                jump = null
            }
            JsonRows(session, rows, selected, scroll, onToggle = ::toggle, onEditValue = onEditValue,
                onInspect = { inspecting = it }, modifier = Modifier.weight(1f).fillMaxWidth())
        }
    }
    if (showColors) {
        SyntaxSchemeDialog(LocalSyntaxScheme.current,
            onChange = { viewModel.setPreferences(viewModel.state.value.preferences.copy(syntaxScheme = it)) },
            onDismiss = { showColors = false })
    }
}

private class JsonLocation(val node: JsonTreeNode, val parent: JsonLocation?) {
    val depth: Int = (parent?.depth ?: -1) + 1

    fun ancestorsAndNode(): List<JsonTreeNode> = buildList {
        var location: JsonLocation? = this@JsonLocation
        while (location != null) {
            add(location.node)
            location = location.parent
        }
    }.asReversed()
}

private fun JsonTreeMatch.location(): JsonLocation {
    var parent: JsonLocation? = null
    for (ancestor in ancestors) parent = JsonLocation(ancestor, parent)
    return JsonLocation(node, parent)
}

private data class JsonDisclosure(val location: JsonLocation, val open: Boolean? = null, val subtree: Boolean? = null)

private fun Map<Int, JsonDisclosure>.defaultOpen(location: JsonLocation?): Boolean {
    var current = location
    while (current != null) {
        get(current.node.preorderIndex)?.subtree?.let { return it }
        current = current.parent
    }
    return false
}

private sealed interface JsonRowRange {
    val start: Int
    val first: Int
    val count: Int
}

private data class JsonSiblingRows(override val start: Int, override val first: Int, override val count: Int,
    val parent: JsonLocation) : JsonRowRange
private data class JsonPreorderRows(override val start: Int, override val first: Int, override val count: Int) : JsonRowRange

private sealed interface JsonRowsCursor
private class JsonSiblingCursor(val parent: JsonLocation, val choices: Iterator<JsonDisclosure>, var next: Int = 0) : JsonRowsCursor
private class JsonPreorderCursor(var next: Int, val end: Int) : JsonRowsCursor

// Keep sibling runs for ordinary disclosure and preorder runs for recursively expanded subtrees.
private class JsonVisibleRows(val root: JsonLocation, private val disclosures: Map<Int, JsonDisclosure>) {
    private val ranges = ArrayList<JsonRowRange>()
    val size: Int

    init {
        var row = 1
        val sorted = disclosures.values.sortedBy { it.location.node.preorderIndex }
        val byParent = sorted.groupBy { it.location.parent?.node?.preorderIndex }
        val cursors = ArrayDeque<JsonRowsCursor>()
        fun addChildren(location: JsonLocation, inherited: Boolean) {
            val node = location.node
            val choice = disclosures[node.preorderIndex]
            val recursive = choice?.subtree ?: inherited
            if (node.childCount == 0 || !(choice?.open ?: recursive)) return
            if (recursive) {
                cursors.addLast(JsonPreorderCursor(node.preorderIndex + 1, node.preorderIndex + node.subtreeCount))
            } else {
                cursors.addLast(JsonSiblingCursor(location, byParent[node.preorderIndex].orEmpty().iterator()))
            }
        }
        addChildren(root, inherited = false)
        while (cursors.isNotEmpty()) {
            when (val cursor = cursors.last()) {
                is JsonSiblingCursor -> {
                    val child = if (cursor.choices.hasNext()) cursor.choices.next().location else null
                    val end = child?.let { it.node.index + 1 } ?: cursor.parent.node.childCount
                    val count = end - cursor.next
                    if (count > 0) {
                        ranges += JsonSiblingRows(row, cursor.next, count, cursor.parent)
                        row += count
                    }
                    cursor.next = end
                    if (child == null) cursors.removeLast() else addChildren(child, inherited = false)
                }
                is JsonPreorderCursor -> {
                    val found = sorted.binarySearchBy(cursor.next) { it.location.node.preorderIndex }
                    val child = sorted.getOrNull(if (found >= 0) found else -found - 1)?.location
                        ?.takeIf { it.node.preorderIndex < cursor.end }
                    val end = child?.let { it.node.preorderIndex + 1 } ?: cursor.end
                    val count = end - cursor.next
                    if (count > 0) {
                        ranges += JsonPreorderRows(row, cursor.next, count)
                        row += count
                    }
                    if (child == null) {
                        cursors.removeLast()
                    } else {
                        cursor.next = child.node.preorderIndex + child.node.subtreeCount
                        addChildren(child, inherited = true)
                    }
                }
            }
        }
        size = row
    }

    private fun rangeAt(row: Int): JsonRowRange {
        val found = ranges.binarySearchBy(row) { it.start }
        return ranges[if (found >= 0) found else -found - 2]
    }

    fun keyAt(row: Int): Any {
        if (row == 0) return "root"
        val range = rangeAt(row)
        val index = range.first + row - range.start
        return when (range) {
            is JsonSiblingRows -> "${range.parent.node.offset}/$index"
            is JsonPreorderRows -> index
        }
    }

    fun indexOf(location: JsonLocation): Int? {
        val parent = location.parent ?: return 0
        val node = location.node
        for (range in ranges) {
            val index = when (range) {
                is JsonSiblingRows -> if (range.parent.node.offset == parent.node.offset) node.index else continue
                is JsonPreorderRows -> node.preorderIndex
            }
            if (index >= range.first && index - range.first < range.count) return range.start + index - range.first
        }
        return null
    }

    fun isOpen(location: JsonLocation): Boolean =
        disclosures[location.node.preorderIndex]?.open ?: disclosures.defaultOpen(location)

    suspend fun locationAt(session: JsonViewerSession, row: Int): JsonLocation {
        val range = rangeAt(row)
        val index = range.first + row - range.start
        return when (range) {
            is JsonSiblingRows -> JsonLocation(session.child(range.parent.node, index), range.parent)
            is JsonPreorderRows -> session.preorder(index)
        }
    }
}

private data class JsonPageKey(val offset: Long, val first: Int)
private data class JsonDetails(val pointer: String?, val value: TextDocument?)

private class JsonViewerSession(private val document: JsonTreeDocument, val editTarget: JsonEditTarget?) {
    val root = document.root
    private val channel = Mutex()
    private val pages = LinkedHashMap<JsonPageKey, List<JsonTreeNode>>(JSON_CACHED_PAGES, .75f, true)
    private val preorderPages = LinkedHashMap<Int, List<JsonTreeMatch>>(JSON_PREORDER_CACHED_PAGES, .75f, true)

    private suspend fun <T> read(block: (() -> Unit) -> T): T = withContext(Dispatchers.IO) {
        channel.withLock { block(currentCoroutineContext()::ensureActive) }
    }

    suspend fun child(parent: JsonTreeNode, index: Int): JsonTreeNode = read { active ->
        val first = index / JSON_PAGE_ROWS * JSON_PAGE_ROWS
        val key = JsonPageKey(parent.offset, first)
        val page = pages[key] ?: document.children(parent, first, JSON_PAGE_ROWS, active).also {
            pages[key] = it
            if (pages.size > JSON_CACHED_PAGES) pages.remove(pages.keys.first())
        }
        page[index - first]
    }

    suspend fun preorder(index: Int): JsonLocation = read { active ->
        val first = index / JSON_PREORDER_PAGE_ROWS * JSON_PREORDER_PAGE_ROWS
        val page = preorderPages[first] ?: document.preorder(first, JSON_PREORDER_PAGE_ROWS, active).also {
            preorderPages[first] = it
            if (preorderPages.size > JSON_PREORDER_CACHED_PAGES) preorderPages.remove(preorderPages.keys.first())
        }
        page[index - first].location()
    }

    suspend fun inspect(location: JsonLocation): JsonDetails = read { active ->
        val pointer = document.pointer(location.ancestorsAndNode(), active)
        val value = document.value(location.node, JSON_TEXT_LIMIT, active)?.let { TextDocument.prepare(it, active) }
        JsonDetails(pointer, value)
    }

    suspend fun valueForEdit(node: JsonTreeNode): String? = read { active ->
        document.value(node, JsonValueEdit.MAX_VALUE_BYTES, active)
    }

    suspend fun find(query: String, after: Long): JsonTreeSearch = read { active ->
        document.find(query, limit = JSON_SEARCH_PAGE, afterOffset = after, checkActive = active)
    }

    suspend fun resolve(pointer: String): JsonTreeMatch? = read { active -> document.resolve(pointer, active) }
}

@Composable
private fun JsonRows(session: JsonViewerSession, rows: JsonVisibleRows,
    selected: Long?, scroll: LazyListState, onToggle: (JsonLocation) -> Unit,
    onInspect: (JsonLocation) -> Unit, onEditValue: ((JsonTreeNode) -> Unit)?, modifier: Modifier) {
    val rowPixels = with(LocalDensity.current) { jsonRowHeight.roundToPx() }
    LazyColumn(state = scroll, modifier = modifier.fastScrollbar(metrics = {
        if (rowPixels == 0) FastScrollMetrics(0f, 0f, 0f) else FastScrollMetrics(
            scroll.firstVisibleItemIndex + scroll.firstVisibleItemScrollOffset.toFloat() / rowPixels,
            scroll.layoutInfo.viewportSize.height.toFloat() / rowPixels, rows.size.toFloat())
    }, onScrollToFraction = { fraction ->
        val viewportRows = scroll.layoutInfo.viewportSize.height.toDouble() / rowPixels.coerceAtLeast(1)
        val row = if (fraction >= 1f) rows.size - 1 else
            (fraction * (rows.size - viewportRows).coerceAtLeast(0.0)).roundToInt()
        scroll.requestScrollToItem(row)
    }).testTag("jsonTree"), contentPadding = PaddingValues(end = 12.dp)) {
        items(rows.size, key = rows::keyAt) { row ->
            if (row == 0) {
                JsonNodeRow(rows.root, rows.isOpen(rows.root), selected, onToggle, onInspect, onEditValue)
            } else {
                JsonDeferredRow(session, rows, row, selected, onToggle, onInspect, onEditValue)
            }
        }
    }
}

@Composable
private fun JsonDeferredRow(session: JsonViewerSession, rows: JsonVisibleRows, row: Int, selected: Long?,
    onToggle: (JsonLocation) -> Unit, onInspect: (JsonLocation) -> Unit, onEditValue: ((JsonTreeNode) -> Unit)?) {
    val key = rows.keyAt(row)
    var location by remember(session, key) { mutableStateOf<JsonLocation?>(null) }
    var failure by remember(session, key) { mutableStateOf<String?>(null) }
    LaunchedEffect(session, key) {
        try {
            location = rows.locationAt(session, row)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failure = error.message ?: "This node could not be read."
        }
    }
    val current = location
    if (current == null) {
        Box(Modifier.fillMaxWidth().height(jsonRowHeight).padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart) {
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    } else {
        JsonNodeRow(current, rows.isOpen(current), selected, onToggle, onInspect, onEditValue)
    }
}

@Composable
private fun JsonNodeRow(location: JsonLocation, open: Boolean, selected: Long?, onToggle: (JsonLocation) -> Unit,
    onInspect: (JsonLocation) -> Unit, onEditValue: ((JsonTreeNode) -> Unit)?) {
    val node = location.node
    val colors = MaterialTheme.colorScheme
    val scheme = LocalSyntaxScheme.current
    val dark = colors.surface.luminance() < .5f
    val syntax = remember(scheme, dark) { scheme.theme(dark) }
    val indicated = node.offset == selected
    val expandable = node.childCount > 0
    val modifier = Modifier.fillMaxWidth().height(jsonRowHeight)
        .then(if (indicated) Modifier.background(colors.secondaryContainer) else Modifier)
        .semantics {
            if (expandable) stateDescription = if (open) "Expanded" else "Collapsed"
        }.testTag("jsonNode")
        .combinedClickable(onClickLabel = if (expandable) if (open) "Collapse node" else "Expand node" else "Inspect node",
            onLongClickLabel = "Inspect node", onLongClick = { onInspect(location) },
            onClick = { if (expandable) onToggle(location) else onInspect(location) })
        .padding(start = (8 + location.depth.coerceAtMost(10) * 12).dp, end = 4.dp)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(28.dp), contentAlignment = Alignment.CenterStart) {
            if (expandable) Icon(
                if (open) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null, modifier = Modifier.size(20.dp), tint = colors.onSurfaceVariant,
            )
        }
        val label = nodeLabel(node, location.parent == null)
        val value = nodeSummary(node)
        val labelColor = if (node.key != null) syntax.string else syntax.mark
        val valueColor = when (node.kind) {
            JsonTreeKind.STRING -> syntax.string
            JsonTreeKind.NUMBER -> syntax.literal
            JsonTreeKind.BOOLEAN, JsonTreeKind.NULL -> syntax.keyword
            else -> syntax.mark
        }
        val rich = buildAnnotatedString {
            withStyle(SpanStyle(color = if (indicated) colors.onSecondaryContainer else Color(labelColor or 0xff000000.toInt()))) {
                append(label)
            }
            append("  ")
            withStyle(SpanStyle(color = if (indicated) colors.onSecondaryContainer else Color(valueColor or 0xff000000.toInt()))) {
                append(value)
            }
        }
        Text(rich, Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        val name = node.key ?: if (location.parent == null) "root" else "[${node.index}]"
        if (onEditValue != null && node.valueBytes <= JsonValueEdit.MAX_VALUE_BYTES) {
            IconButton(onClick = { onEditValue(node) }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Outlined.Edit, "Edit $name", Modifier.size(18.dp))
            }
        }
        if (expandable) {
            IconButton(onClick = { onInspect(location) }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Outlined.Info, "Inspect $name", Modifier.size(18.dp))
            }
        }
    }
}

private fun nodeLabel(node: JsonTreeNode, root: Boolean): String = when {
    root -> "Root"
    node.key != null -> "${JsonPrimitive(node.key)}${if (node.keyTruncated) "…" else ""}:"
    else -> "[${node.index}]"
}

private fun nodeSummary(node: JsonTreeNode): String = when (node.kind) {
    JsonTreeKind.OBJECT -> if (node.childCount == 0) "{}" else "{…}  ${node.childCount}"
    JsonTreeKind.ARRAY -> if (node.childCount == 0) "[]" else "[…]  ${node.childCount}"
    else -> node.preview
}

private data class JsonLookupRequest(val query: String, val page: Int, val after: Long, val revision: Int)
private data class JsonMatchPage(val page: Int, val results: JsonTreeSearch)

@Composable
private fun JsonLookup(session: JsonViewerSession, mode: JsonLookupMode, onReveal: (JsonTreeMatch) -> Unit,
    onClose: () -> Unit, modifier: Modifier) {
    val focus = remember(mode) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val cursors = remember(mode) { mutableListOf(-1L) }
    var query by remember(mode) { mutableStateOf("") }
    var submitted by remember(mode) { mutableStateOf<JsonLookupRequest?>(null) }
    var revision by remember(mode) { mutableIntStateOf(0) }
    var result by remember(mode) { mutableStateOf<JsonMatchPage?>(null) }
    var failure by remember(mode) { mutableStateOf<String?>(null) }
    var busy by remember(mode) { mutableStateOf(false) }
    val finding = mode == JsonLookupMode.FIND
    LaunchedEffect(focus) { focus.requestFocus() }
    LaunchedEffect(mode, submitted) {
        val request = submitted ?: return@LaunchedEffect
        try {
            if (finding) {
                val matches = session.find(request.query, request.after)
                if (submitted != request) return@LaunchedEffect
                if (matches.hasMore && cursors.size == request.page + 1) cursors += matches.matches.last().node.offset
                result = JsonMatchPage(request.page, matches)
            } else {
                val match = session.resolve(request.query)
                if (submitted != request) return@LaunchedEffect
                if (match != null) onReveal(match) else failure = "Pointer not found."
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (submitted == request) failure = error.message ?: "This JSON file could not be searched."
        } finally {
            if (submitted == request) busy = false
        }
    }
    fun goToPage(page: Int) {
        failure = null
        busy = true
        submitted = JsonLookupRequest(query, page, cursors[page], ++revision)
    }
    fun submit() {
        if (!finding || query.isNotEmpty()) {
            keyboard?.hide()
            cursors.clear()
            cursors += -1L
            result = null
            goToPage(0)
        }
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { input ->
                if (input.length > JSON_TEXT_LIMIT) {
                    failure = if (finding) "Search text is too long." else "Pointer is too long."
                } else {
                    query = input
                    submitted = null
                    busy = false
                    result = null
                    failure = null
                }
            }, Modifier.weight(1f).focusRequester(focus).testTag(if (finding) "jsonFind" else "jsonPointer"),
                label = { Text(if (finding) "Find keys and values" else "JSON Pointer") }, singleLine = true,
                isError = failure != null, keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                    imeAction = if (finding) ImeAction.Search else ImeAction.Go),
                keyboardActions = KeyboardActions(onSearch = { submit() }, onGo = { submit() }))
            TextButton(onClick = ::submit, enabled = !busy && (!finding || query.isNotEmpty())) {
                Text(if (finding) "Find" else "Go")
            }
            IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, if (finding) "Close find" else "Close pointer") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        val matches = result
        if (matches != null) JsonSearchMatches(matches, !busy, ::goToPage, onReveal, Modifier.weight(1f))
    }
}

@Composable
private fun JsonSearchMatches(page: JsonMatchPage, canNavigate: Boolean, onPage: (Int) -> Unit,
    onReveal: (JsonTreeMatch) -> Unit, modifier: Modifier) {
    val matches = page.results.matches
    if (matches.isEmpty()) {
        Text("No matches", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(modifier.fillMaxWidth()) {
        if (page.page > 0 || page.results.hasMore) {
            val first = page.page * JSON_SEARCH_PAGE + 1
            val last = first + matches.lastIndex
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (first == last) "Match $first" else "Matches $first–$last", Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                IconButton(onClick = { onPage(page.page - 1) }, enabled = canNavigate && page.page > 0) {
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Previous matches")
                }
                IconButton(onClick = { onPage(page.page + 1) }, enabled = canNavigate && page.results.hasMore) {
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Next matches")
                }
            }
        }
        key(page.page) {
            FastLazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(end = 12.dp)) {
                items(matches.size, key = { matches[it].node.offset }) { index ->
                    JsonSearchMatchRow(matches[index], onReveal)
                }
            }
        }
    }
}

@Composable
private fun JsonSearchMatchRow(match: JsonTreeMatch, onReveal: (JsonTreeMatch) -> Unit) {
    val description = remember(match) {
        val path = (match.ancestors + match.node).drop(1)
        if (path.isEmpty()) "Root pointer" else path.takeLast(6)
            .joinToString(separator = "/", prefix = if (path.size > 6) "…/" else "/") {
                val part = (it.key ?: it.index.toString()).replace("~", "~0").replace("/", "~1")
                if (part.length > 60 || it.keyTruncated) "${part.take(60)}…" else part
            }
    }
    Column(Modifier.fillMaxWidth().clickable { onReveal(match) }.testTag("jsonMatch")
        .padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("${nodeLabel(match.node, match.ancestors.isEmpty())}  ${nodeSummary(match.node)}",
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(description, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun JsonInspector(session: JsonViewerSession, location: JsonLocation, onSubtree: (Boolean) -> Unit,
    onEditValue: ((JsonTreeNode) -> Unit)?, modifier: Modifier) {
    var details by remember(session, location) { mutableStateOf<JsonDetails?>(null) }
    var failure by remember(session, location) { mutableStateOf<String?>(null) }
    var copied by remember(session, location) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    fun copy(value: String) {
        scope.launch {
            try {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", value)))
                copied = true
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                failure = error.message ?: "Could not copy."
            }
        }
    }
    LaunchedEffect(session, location) {
        try {
            details = session.inspect(location)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failure = error.message ?: "This node could not be read."
        }
    }
    Column(modifier) {
        val info = details
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(nodeLabel(location.node, location.parent == null), Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (onEditValue != null && location.node.valueBytes <= JsonValueEdit.MAX_VALUE_BYTES) {
                TextButton(onClick = { onEditValue(location.node) }) { Text("Edit value") }
            }
        }
        if (location.node.childCount > 0) {
            Row(Modifier.padding(horizontal = 8.dp)) {
                TextButton(onClick = { onSubtree(true) }) { Text("Expand subtree") }
                TextButton(onClick = { onSubtree(false) }) { Text("Collapse subtree") }
            }
        }
        if (info != null) {
            val pointer = info.pointer
            val value = info.value
            if (pointer != null) {
                Text(pointer.ifEmpty { "Root pointer" }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { pointer?.let(::copy) }, enabled = pointer != null) { Text("Copy pointer") }
                TextButton(onClick = { value?.text?.let(::copy) }, enabled = value != null) { Text("Copy value") }
                if (copied) Text("Copied", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
            }
            if (value != null) {
                val annotated = rememberCodeAnnotation(value.text, CodeLanguage.JSON)
                LazyTextRows(value, wrap = true, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.weight(1f).fillMaxWidth(), rowsTag = "jsonValue") { index ->
                    if (annotated == null) value.row(index, null) else value.row(index, annotated)
                }
            } else {
                Text("Value exceeds the inspection limit (${formatBytes(location.node.valueBytes)}).",
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(nodeSummary(location.node), Modifier.padding(horizontal = 16.dp), maxLines = 4,
                    overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace)
            }
        } else if (failure == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
        failure?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
    }
}
