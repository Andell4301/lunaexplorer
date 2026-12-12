package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditReader
import com.lunaexplorer.app.storage.PdfEditField
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditMarkChanges
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPoint
import com.lunaexplorer.app.storage.PdfEditTextSelection
import com.lunaexplorer.app.storage.PDF_REPLACEMENT_MAX_LINES
import com.lunaexplorer.app.storage.editPageInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private val fullPdfPage = PdfEditBounds(0f, 0f, 1f, 1f)

internal data class PdfEditorBrush(val kind: PdfEditKind, val color: Int, val width: Float,
    val markupMode: PdfMarkupMode = PdfMarkupMode.TEXT)

internal data class PdfPageEdits(val removeAnnotations: Set<PdfEditItemKey>, val annotationText: Map<PdfEditItemKey, String>,
    val fields: Map<PdfEditItemKey, String>, val annotationProperties: Map<PdfEditItemKey, PdfEditMarkChanges>) {
    val modified get() = removeAnnotations.isNotEmpty() || annotationText.isNotEmpty() || fields.isNotEmpty() || annotationProperties.isNotEmpty()
}

private data class PdfRegionFrame(val bounds: PdfEditBounds, val image: ImageBitmap)

internal data class PdfMarkInteraction(
    val targets: List<PdfMarkTarget>,
    val selected: Set<PdfMarkRef>,
    val multi: Boolean,
    val onSelect: (PdfMarkRef?) -> Unit,
    val onMove: (Set<PdfMarkRef>, PdfEditPoint) -> Unit,
    val allowDrag: Boolean = true,
)

internal data class PdfPageInteraction(
    val fields: List<PdfEditField>,
    val onTap: (PdfEditPoint, Float, Float) -> Boolean,
)

private data class PdfMarkDrag(val marks: Set<PdfMarkRef>, val delta: PdfEditPoint)

private data class PdfMarkupRequest(val generation: Int, val start: PdfEditPoint, val end: PdfEditPoint, val word: Boolean)

private class PdfMarkupSession {
    var selection by mutableStateOf<PdfEditTextSelection?>(null)
    var completed by mutableStateOf<PdfMarkupRequest?>(null)
    var unavailable by mutableStateOf(false)
    var active by mutableStateOf(false)
    var awaitingSelection by mutableStateOf(false)
    val requests = MutableStateFlow<PdfMarkupRequest?>(null)
    private var generation = 0

    fun select(start: PdfEditPoint, end: PdfEditPoint, word: Boolean) {
        if (word) clear()
        val next = PdfMarkupRequest(generation, start, end, word)
        if (requests.value == next) return
        active = true
        awaitingSelection = true
        requests.value = next
    }

    fun clear() {
        generation++
        requests.value = null
        selection = null
        completed = null
        unavailable = false
        active = false
        awaitingSelection = false
    }

    fun apply(page: Int, pageHeight: Float, brush: PdfEditorBrush): PdfEditAnnotation? {
        if (completed != requests.value) return null
        val selected = selection ?: return null
        val quads = selected.quads
        val replacement = brush.kind == PdfEditKind.REPLACE_TEXT
        val original = selected.replacementText
        if (replacement && original == null) return null
        val bounds = PdfEditBounds(quads.minOf { it.left }, quads.minOf { it.top }, quads.maxOf { it.right }, quads.maxOf { it.bottom })
        clear()
        val sized = if (replacement) {
            brush.copy(width = (quads.minOf { it.bottom - it.top } * pageHeight * .8f).coerceIn(4f, 42f))
        } else brush
        return sized.mark(page, bounds, quads = quads).copy(text = original.orEmpty())
    }
}

internal fun pdfEditorPageSize(file: PdfEditReader, page: PdfEditPage): IntSize {
    val info = file.editPageInfo(page)
    return if (page.quarterTurns % 2 == 0) IntSize(info.width.roundToInt().coerceAtLeast(1), info.height.roundToInt().coerceAtLeast(1))
    else IntSize(info.height.roundToInt().coerceAtLeast(1), info.width.roundToInt().coerceAtLeast(1))
}

internal val blankPdfPagePreview by lazy {
    Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }.asImageBitmap()
}

@Composable
internal fun PdfEditorPreview(
    file: PdfEditReader,
    page: PdfEditPage,
    number: Int,
    viewport: PdfViewportState,
    annotations: Map<PdfMarkRef.Added, PdfEditAnnotation>,
    edits: PdfPageEdits,
    brush: PdfEditorBrush?,
    fieldBounds: PdfEditBounds?,
    modifier: Modifier,
    onMark: (PdfEditAnnotation) -> Unit,
    marks: PdfMarkInteraction? = null,
    pageInteraction: PdfPageInteraction? = null,
) {
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var image by remember(file, page.sourceIndex) { mutableStateOf(if (page.blank != null) blankPdfPagePreview else null) }
    val replacedText = remember(annotations) { annotations.values.filter { it.kind == PdfEditKind.REPLACE_TEXT } }
    var detail by remember(file, page, edits, replacedText) { mutableStateOf<PdfRegionFrame?>(null) }
    var failure by remember(file, page.sourceIndex) { mutableStateOf<String?>(null) }
    val textTool = brush?.takeIf { page.blank == null && marks == null && it.kind in pdfTextMarkup &&
        (it.markupMode == PdfMarkupMode.TEXT || it.kind == PdfEditKind.REPLACE_TEXT) }
    val textSelection = remember(file, page, textTool?.kind) { PdfMarkupSession() }.takeIf { textTool != null }
    val haptics = LocalHapticFeedback.current
    BackHandler(enabled = textSelection?.active == true) { textSelection?.clear() }
    LaunchedEffect(file, page, textSelection) {
        val session = textSelection ?: return@LaunchedEffect
        session.requests.collect { range ->
            if (range == null) return@collect
            val selected = try {
                withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    file.selectMarkupText(page.sourceIndex, range.start, range.end, range.word,
                        replacement = textTool?.kind == PdfEditKind.REPLACE_TEXT) { context.ensureActive() }
                }
            } catch (_: Exception) {
                ensureActive()
                null
            }
            if (session.requests.value?.generation == range.generation) {
                val previous = session.selection
                if (selected != null) {
                    session.selection = selected
                    if (previous == null) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    else if (previous.quads != selected.quads) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                session.completed = range.takeIf { selected != null }
                if (session.requests.value == range) {
                    session.awaitingSelection = false
                    session.unavailable = selected == null && previous == null
                }
            }
        }
    }
    LaunchedEffect(file, page.sourceIndex, edits, replacedText) {
        if (page.blank != null) return@LaunchedEffect
        failure = null
        if (replacedText.isNotEmpty()) delay(160)
        try {
            image = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                val bitmap = if (edits.modified || replacedText.isNotEmpty()) file.renderPreview(page.sourceIndex, 1650,
                    removeAnnotations = edits.removeAnnotations, annotationText = edits.annotationText, fields = edits.fields,
                    replacedText = replacedText, annotationProperties = edits.annotationProperties) {
                    context.ensureActive()
                } else file.render(page.sourceIndex, 1650) { context.ensureActive() }
                bitmap.asImageBitmap()
            }
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "This page could not be rendered"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "This page is too large to render"
        }
    }
    val pageBounds = viewport.bounds(0)
    val detailRequest = pdfDetailRequest(pageBounds, viewportSize, viewport.zoom, page.quarterTurns)
    LaunchedEffect(file, page.sourceIndex, edits, replacedText, detailRequest) {
        if (detailRequest == null || page.blank != null) {
            detail = null
            return@LaunchedEffect
        }
        delay(if (replacedText.isEmpty()) 110 else 250)
        try {
            val (bounds, pixels) = detailRequest
            detail = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                val bitmap = if (edits.modified || replacedText.isNotEmpty()) file.renderPreview(page.sourceIndex, pixels,
                    removeAnnotations = edits.removeAnnotations, annotationText = edits.annotationText, fields = edits.fields,
                    region = bounds, replacedText = replacedText, annotationProperties = edits.annotationProperties) {
                    context.ensureActive()
                } else file.renderRegion(page.sourceIndex, bounds, pixels) { context.ensureActive() }
                PdfRegionFrame(bounds, bitmap.asImageBitmap())
            }
        } catch (_: Exception) {
            ensureActive()
        } catch (_: OutOfMemoryError) {
            ensureActive()
        }
    }
    Box(modifier) {
        PdfViewport(viewport, tapToTurn = false, swipeToTurn = false,
            modifier = Modifier.fillMaxSize().background(Color(0xff33363b)).onSizeChanged { viewportSize = it }) {
            val frame = image
            if (frame == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val message = failure
                if (message == null) CircularProgressIndicator()
                else Text(message, Modifier.padding(24.dp), color = Color.White)
            } else Box(Modifier.fillMaxSize()) {
                PdfEditorPageImage(frame, page, number, file.editPageInfo(page).width, detail, annotations,
                    brush, fieldBounds, Modifier.fillMaxSize(), marks, textSelection, viewport.zoom, pageInteraction, onMark)
                failure?.let { message ->
                    Text(message, Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(alpha = .78f)).padding(8.dp),
                        color = Color.White)
                }
            }
        }
        if (textSelection != null && textTool != null && (textSelection.selection != null || textSelection.unavailable)) {
            val selected = textSelection.selection
            val isValidReplacement = textTool.kind != PdfEditKind.REPLACE_TEXT || selected?.replacementText != null
            val handle = selected?.endHandle?.rotatePdfPoint(page.quarterTurns)
            val nearBottom = handle != null && pageBounds.top + handle.y * pageBounds.height > viewportSize.height * .7f
            Surface(Modifier.align(if (nearBottom) Alignment.TopCenter else Alignment.BottomCenter).padding(8.dp),
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 6.dp) {
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (textSelection.unavailable) Text("No text here", Modifier.padding(horizontal = 8.dp))
                    TextButton(textSelection::clear) { Text("Clear selection") }
                    if (selected != null && !isValidReplacement) Text(
                        if (selected.quads.size > PDF_REPLACEMENT_MAX_LINES) "Select fewer lines" else "Select horizontal text in one column",
                        Modifier.padding(horizontal = 8.dp))
                    if (selected != null && isValidReplacement) TextButton(
                        onClick = { textSelection.apply(page.sourceIndex, file.editPageInfo(page).height, textTool)?.let(onMark) },
                        enabled = textSelection.completed != null && !textSelection.awaitingSelection,
                    ) { Text(textTool.kind.label) }
                }
            }
        }
    }
}

private fun pdfDetailRequest(bounds: Rect, viewport: IntSize, zoom: Float, turns: Int): Pair<PdfEditBounds, Int>? {
    if (zoom <= 1.25f || bounds.isEmpty || viewport.width == 0 || viewport.height == 0) return null
    val visible = bounds.intersect(Rect(0f, 0f, viewport.width.toFloat(), viewport.height.toFloat()))
    if (visible.isEmpty) return null
    fun lower(value: Float): Float = (floor(value * 32f - 1f) / 32f).coerceIn(0f, 1f)
    fun upper(value: Float): Float = (ceil(value * 32f + 1f) / 32f).coerceIn(0f, 1f)
    val display = PdfEditBounds(
        lower((visible.left - bounds.left) / bounds.width), lower((visible.top - bounds.top) / bounds.height),
        upper((visible.right - bounds.left) / bounds.width), upper((visible.bottom - bounds.top) / bounds.height),
    )
    val maxPixels = maxOf((display.right - display.left) * bounds.width, (display.bottom - display.top) * bounds.height)
    val side = (ceil(maxPixels / 160f).toInt() * 160).coerceIn(480, 2600)
    return display.rotatePdfBounds(-turns) to side
}

@Composable
internal fun PdfPageThumbnail(
    file: PdfEditReader,
    page: PdfEditPage,
    number: Int,
    modifier: Modifier = Modifier,
) {
    var image by remember(file, page.sourceIndex) { mutableStateOf(if (page.blank != null) blankPdfPagePreview else null) }
    LaunchedEffect(file, page.sourceIndex) {
        if (page.blank != null) return@LaunchedEffect
        try {
            image = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                file.render(page.sourceIndex, 250) { context.ensureActive() }.asImageBitmap()
            }
        } catch (_: Exception) {
            ensureActive()
        } catch (_: OutOfMemoryError) {
            ensureActive()
        }
    }
    val frame = image
    if (frame == null) Box(modifier.background(Color.White.copy(alpha = .18f)))
    else PdfEditorPageImage(frame, page, number, file.editPageInfo(page).width, null, emptyMap(), null, null, modifier) {}
}

@Composable
private fun PdfEditorPageImage(
    image: ImageBitmap,
    page: PdfEditPage,
    number: Int,
    pageWidth: Float,
    detail: PdfRegionFrame?,
    annotations: Map<PdfMarkRef.Added, PdfEditAnnotation>,
    brush: PdfEditorBrush?,
    fieldBounds: PdfEditBounds?,
    modifier: Modifier,
    marks: PdfMarkInteraction? = null,
    textSelection: PdfMarkupSession? = null,
    zoom: Float = 1f,
    pageInteraction: PdfPageInteraction? = null,
    onMark: (PdfEditAnnotation) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val currentBrush by rememberUpdatedState(brush)
    val commit by rememberUpdatedState(onMark)
    val interaction by rememberUpdatedState(marks)
    val currentPageInteraction by rememberUpdatedState(pageInteraction)
    val currentZoom by rememberUpdatedState(zoom)
    var live by remember(page, brush?.kind, brush?.markupMode) { mutableStateOf<PdfEditAnnotation?>(null) }
    var moving by remember(page, marks != null) { mutableStateOf<PdfMarkDrag?>(null) }
    val density = LocalDensity.current
    val handleRadius = with(density) { 7.dp.toPx() }
    val handleStem = with(density) { 10.dp.toPx() }
    val handleTouchRadius = with(density) { 27.dp.toPx() }
    val turns = Math.floorMod(page.quarterTurns, 4)
    val drawing = when {
        textSelection != null -> Modifier.pointerInput(page, textSelection, handleStem, handleTouchRadius) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                if (size.width == 0 || size.height == 0) return@awaitEachGesture
                val selection = textSelection.selection
                fun screen(point: PdfEditPoint): Offset = point.rotatePdfPoint(turns)
                    .toPdfCanvas(size.width.toFloat(), size.height.toFloat())
                val stem = Offset(0f, handleStem / currentZoom)
                val handle = nearestPdfHandle(down.position, selection?.let { screen(it.startHandle) + stem },
                    selection?.let { screen(it.endHandle) + stem }, handleTouchRadius / currentZoom)
                val pointer = if (handle != null) down else awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                pointer.consume()
                val pressed = pointer.position.toOriginalPdfPoint(size, turns)
                if (handle == null) textSelection.select(pressed, pressed, word = true)
                val movingOrigin = selection?.let { screen(if (handle == true) it.start else it.end) }
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.count { it.pressed } > 1) break
                    val change = event.changes.firstOrNull { it.id == pointer.id } ?: break
                    if (change.isConsumed) break
                    if (change.position != change.previousPosition) {
                        if (handle != null && selection != null && movingOrigin != null) {
                            val point = (movingOrigin + change.position - pointer.position).toOriginalPdfPoint(size, turns)
                            if (handle) textSelection.select(point, selection.end, word = false)
                            else textSelection.select(selection.start, point, word = false)
                        } else {
                            val point = change.position.toOriginalPdfPoint(size, turns)
                            textSelection.select(pressed, point, word = false)
                        }
                    }
                    change.consume()
                    if (!change.pressed) break
                }
            }
        }
        marks != null -> Modifier.pointerInput(page, handleTouchRadius) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                if (size.width == 0 || size.height == 0) return@awaitEachGesture
                val state = interaction ?: return@awaitEachGesture
                val start = down.position.toOriginalPdfPoint(size, turns)
                val slop = viewConfiguration.touchSlop / currentZoom
                val toleranceX = handleTouchRadius / 2f / currentZoom / size.width
                val toleranceY = handleTouchRadius / 2f / currentZoom / size.height
                val touch = start.rotatePdfPoint(turns)
                val mark = state.targets.lastOrNull { mark ->
                    mark.hitRegions.any { region ->
                        val displayed = region.rotatePdfBounds(turns)
                        touch.x >= displayed.left - toleranceX && touch.x <= displayed.right + toleranceX &&
                            touch.y >= displayed.top - toleranceY && touch.y <= displayed.bottom + toleranceY
                    }
                }
                val selection = mark?.let { pdfMarkGroup(state.targets, it.id) }.orEmpty()
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1 || interaction?.targets != state.targets) break
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        val delta = change.position - down.position
                        val dragged = moving != null || delta.getDistance() >= slop
                        if (dragged && mark != null && state.allowDrag && !state.multi &&
                            state.targets.none { it.id in selection && (it.locked || !it.movable) }) {
                            val now = change.position.toOriginalPdfPoint(size, turns)
                            val moved = pdfMarkDelta(state.targets, selection, PdfEditPoint(now.x - start.x, now.y - start.y))
                            change.consume()
                            moving = PdfMarkDrag(selection, moved)
                            if (!change.pressed) state.onMove(selection, moved)
                        } else if (!change.pressed && !dragged) {
                            if (mark != null || state.allowDrag) {
                                change.consume()
                                state.onSelect(mark?.id)
                            }
                        }
                        if (!change.pressed) break
                    }
                } finally { moving = null }
            }
        }
        brush == null && pageInteraction != null -> Modifier.pointerInput(page, handleTouchRadius) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                if (size.width == 0 || size.height == 0) return@awaitEachGesture
                val slop = viewConfiguration.touchSlop / currentZoom
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.count { it.pressed } > 1) break
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || (change.position - down.position).getDistance() > slop) break
                    if (!change.pressed) {
                        val hitRadius = handleTouchRadius / 2 / currentZoom
                        val normalWidth = if (turns % 2 == 0) size.width else size.height
                        val normalHeight = if (turns % 2 == 0) size.height else size.width
                        if (currentPageInteraction?.onTap?.invoke(down.position.toOriginalPdfPoint(size, turns),
                                (hitRadius / normalWidth).coerceAtMost(.035f), (hitRadius / normalHeight).coerceAtMost(.035f)) == true) {
                            change.consume()
                        }
                        break
                    }
                }
            }
        }
        brush == null -> Modifier
        else -> Modifier.pointerInput(page, brush.kind, brush.markupMode) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                val tool = currentBrush ?: return@awaitEachGesture
                if (size.width == 0 || size.height == 0) return@awaitEachGesture
                fun point(offset: Offset) = offset.toOriginalPdfPoint(size, turns)
                val start = point(down.position)
                val points = ArrayList<PdfEditPoint>()
                if (tool.kind == PdfEditKind.INK) points += start
                var last = down.position
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1) break
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        if (change.pressed && (change.position - last).getDistanceSquared() < 2f) continue
                        last = change.position
                        change.consume()
                        val end = point(change.position)
                        if (tool.kind == PdfEditKind.INK && points.size < 3072 && end != points.lastOrNull()) points += end
                        val bounds = when (tool.kind) {
                            PdfEditKind.NOTE -> anchoredPdfBounds(start, .045f, .04f)
                            PdfEditKind.FREE_TEXT -> if ((change.position - down.position).getDistance() <= viewConfiguration.touchSlop ||
                                kotlin.math.abs(start.x - end.x) < .015f || kotlin.math.abs(start.y - end.y) < .015f
                            ) anchoredPdfBounds(start, .42f, .17f) else pdfEditBounds(start, end)
                            PdfEditKind.INK -> PdfEditBounds(points.minOf { it.x }, points.minOf { it.y },
                                points.maxOf { it.x }, points.maxOf { it.y })
                            else -> pdfEditBounds(start, end)
                        }
                        val mark = tool.mark(page.sourceIndex, bounds,
                            points = when (tool.kind) {
                                PdfEditKind.LINE, PdfEditKind.ARROW -> listOf(start, end)
                                PdfEditKind.INK -> if (points.size == 1)
                                    listOf(start, start.copy(x = if (start.x <= .999f) start.x + .001f else start.x - .001f))
                                else points.toList()
                                else -> emptyList()
                            })
                        if (!change.pressed) {
                            val tapTool = tool.kind in setOf(PdfEditKind.INK, PdfEditKind.NOTE, PdfEditKind.FREE_TEXT)
                            val areaTool = tool.kind == PdfEditKind.RECTANGLE || tool.kind == PdfEditKind.ELLIPSE || tool.kind in pdfTextMarkup
                            val validArea = !areaTool || bounds.right - bounds.left > .001f && bounds.bottom - bounds.top > .001f
                            if (validArea && (tapTool || (change.position - down.position).getDistance() > viewConfiguration.touchSlop)) {
                                commit(mark)
                            }
                            break
                        } else live = mark
                    }
                } finally {
                    live = null
                }
            }
        }
    }
    Canvas(modifier.semantics { contentDescription = "Page $number" }.then(drawing)) {
        val original = if (turns % 2 == 0) size else Size(size.height, size.width)
        val left = (size.width - original.width) / 2f
        val top = (size.height - original.height) / 2f
        rotate(turns * 90f, center) {
            clipRect(left, top, left + original.width, top + original.height) {
                fun drawRegion(bitmap: ImageBitmap, bounds: PdfEditBounds) {
                    val rect = bounds.toPdfCanvas(original.width, original.height).translate(Offset(left, top))
                    drawImage(bitmap, dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                        dstSize = IntSize(rect.width.roundToInt().coerceAtLeast(1), rect.height.roundToInt().coerceAtLeast(1)))
                }
                drawRegion(image, fullPdfPage)
                detail?.let { drawRegion(it.image, it.bounds) }
                val origin = Offset(left, top)
                val scale = original.width / pageWidth.coerceAtLeast(1f)
                val dragged = moving
                for ((id, mark) in annotations) {
                    val next = if (dragged != null && id in dragged.marks) mark.moveOnPdf(dragged.delta.x, dragged.delta.y) else mark
                    drawPdfMark(next, original, origin, scale, measurer)
                }
                live?.let { drawPdfMark(it, original, origin, scale, measurer) }
                val selected = dragged?.marks ?: marks?.selected.orEmpty()
                val outlined = marks?.targets.orEmpty().filter { it.id in selected }
                for (target in outlined) {
                    val area = dragged?.let { target.bounds.translated(it.delta) } ?: target.bounds
                    val bounds = area.withMinimumSize(.007f, .007f)
                    val rect = bounds.toPdfCanvas(original.width, original.height).translate(origin)
                    drawRect(Color.White, rect.topLeft, rect.size, style = Stroke(4.dp.toPx() / zoom))
                    drawRect(if (target.locked) Color(0xff586478) else Color(0xff1765d1), rect.topLeft, rect.size,
                        style = Stroke(2.dp.toPx() / zoom))
                }
                textSelection?.selection?.quads?.forEach { bounds ->
                    val rect = bounds.toPdfCanvas(original.width, original.height).translate(origin)
                    drawRect(Color(0xff1667cc).copy(alpha = .36f), rect.topLeft, rect.size)
                    drawRect(Color(0xff0b54bd), rect.topLeft, rect.size, style = Stroke(1.dp.toPx() / zoom))
                }
                pageInteraction?.fields?.forEach { field ->
                    val rect = field.bounds.toPdfCanvas(original.width, original.height).translate(origin)
                    drawRect(Color(0xff267bec).copy(alpha = .12f), rect.topLeft, rect.size)
                    drawRect(Color(0xff1558a7).copy(alpha = .65f), rect.topLeft, rect.size, style = Stroke(1.dp.toPx() / zoom))
                }
                fieldBounds?.let {
                    val rect = it.toPdfCanvas(original.width, original.height).translate(origin)
                    drawRect(Color(0xff328eff).copy(alpha = .20f), rect.topLeft, rect.size)
                    drawRect(Color(0xff328eff), rect.topLeft, rect.size, style = Stroke(2.dp.toPx()))
                }
            }
        }
        textSelection?.selection?.let { selection ->
            for (boundary in listOf(selection.startHandle, selection.endHandle)) {
                val point = boundary.rotatePdfPoint(turns).toPdfCanvas(size.width, size.height)
                val handle = point + Offset(0f, handleStem / zoom)
                drawLine(Color(0xff0b54bd), point, handle, 2.dp.toPx() / zoom)
                drawCircle(Color.White, handleRadius / zoom + 1.5.dp.toPx() / zoom, handle)
                drawCircle(Color(0xff0b54bd), handleRadius / zoom, handle)
            }
        }
    }
}

private fun Offset.toOriginalPdfPoint(size: IntSize, turns: Int): PdfEditPoint = PdfEditPoint(
    (x / size.width).coerceIn(0f, 1f), (y / size.height).coerceIn(0f, 1f),
).rotatePdfPoint(-turns)

private fun PdfEditorBrush.mark(page: Int, bounds: PdfEditBounds, points: List<PdfEditPoint> = emptyList(),
    quads: List<PdfEditBounds> = emptyList()) = PdfEditAnnotation(page, kind, bounds, color,
    opacity = if (kind == PdfEditKind.HIGHLIGHT) .38f else 1f, width = width, points = points, quads = quads)

private fun anchoredPdfBounds(point: PdfEditPoint, width: Float, height: Float): PdfEditBounds {
    val left = point.x.coerceAtMost(1f - width)
    val top = point.y.coerceAtMost(1f - height)
    return PdfEditBounds(left, top, left + width, top + height)
}

private fun DrawScope.drawPdfMark(mark: PdfEditAnnotation, page: Size, origin: Offset, scale: Float, measurer: TextMeasurer) {
    val rect = mark.bounds.toPdfCanvas(page.width, page.height).translate(origin)
    val color = Color(mark.color).copy(alpha = mark.opacity)
    val stroke = (mark.width * scale).coerceAtLeast(1f)
    fun screen(point: PdfEditPoint) = point.toPdfCanvas(page.width, page.height) + origin
    when (mark.kind) {
        PdfEditKind.INK -> {
            val path = Path()
            mark.points.forEachIndexed { index, point ->
                val p = screen(point)
                if (index == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        PdfEditKind.LINE, PdfEditKind.ARROW -> {
            val start = mark.points.firstOrNull()?.let(::screen) ?: return
            val end = mark.points.lastOrNull()?.let(::screen) ?: return
            drawLine(color, start, end, stroke, StrokeCap.Round)
            val length = (end - start).getDistance()
            if (mark.kind == PdfEditKind.ARROW && length > 1f) {
                val axis = (end - start) / length * minOf(length / 3f, stroke * 5f)
                val wing = Offset(-axis.y / 2f, axis.x / 2f)
                drawLine(color, end - axis + wing, end, stroke)
                drawLine(color, end - axis - wing, end, stroke)
            }
        }
        PdfEditKind.RECTANGLE -> drawRect(color, rect.topLeft, rect.size, style = Stroke(stroke))
        PdfEditKind.ELLIPSE -> drawOval(color, rect.topLeft, rect.size, style = Stroke(stroke))
        PdfEditKind.REDACTION -> for (quad in mark.quads.ifEmpty { listOf(mark.bounds) }) {
            val target = quad.toPdfCanvas(page.width, page.height).translate(origin)
            drawRect(Color.Black, target.topLeft, target.size)
        }
        PdfEditKind.NOTE -> {
            drawRoundRect(color, rect.topLeft, rect.size, cornerRadius = androidx.compose.ui.geometry.CornerRadius(stroke))
            val inner = rect.width * .22f
            for (fraction in listOf(.38f, .62f)) {
                val y = rect.top + rect.height * fraction
                drawLine(Color.Black.copy(alpha = .7f * mark.opacity), Offset(rect.left + inner, y), Offset(rect.right - inner, y), 1f)
            }
        }
        PdfEditKind.FREE_TEXT -> if (mark.text.isNotEmpty() && rect.width > 1f && rect.height > 1f) {
            drawText(measurer, mark.text, topLeft = rect.topLeft, size = rect.size,
                style = TextStyle(color = color, fontSize = stroke.toSp()))
        }
        PdfEditKind.REPLACE_TEXT -> Unit
        else -> for (quad in mark.quads.ifEmpty { listOf(mark.bounds) }) {
            val target = quad.toPdfCanvas(page.width, page.height).translate(origin)
            when (mark.kind) {
                PdfEditKind.HIGHLIGHT -> drawRect(color, target.topLeft, target.size)
                PdfEditKind.STRIKEOUT -> drawLine(color, Offset(target.left, target.center.y), Offset(target.right, target.center.y), stroke)
                PdfEditKind.UNDERLINE -> drawLine(color, target.bottomLeft, target.bottomRight, stroke)
                PdfEditKind.SQUIGGLY -> {
                    val path = Path().apply { moveTo(target.left, target.bottom) }
                    val steps = (target.width / (stroke * 2)).roundToInt().coerceIn(1, 1600)
                    repeat(steps) { i ->
                        path.lineTo(target.left + target.width * (i + 1) / steps, target.bottom - (i % 2) * stroke)
                    }
                    drawPath(path, color, style = Stroke(stroke))
                }
                else -> Unit
            }
        }
    }
}
