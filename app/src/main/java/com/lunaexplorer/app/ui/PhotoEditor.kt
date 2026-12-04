package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.RotateLeft
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class PhotoAdjustment(val label: String, val range: ClosedFloatingPointRange<Float>) {
    BRIGHTNESS("Brightness", -0.5f..0.5f),
    CONTRAST("Contrast", 0.5f..1.5f),
    SATURATION("Saturation", 0f..2f);

    fun value(edits: PhotoEdits): Float = when (this) {
        BRIGHTNESS -> edits.brightness
        CONTRAST -> edits.contrast
        SATURATION -> edits.saturation
    }

    fun withValue(edits: PhotoEdits, value: Float): PhotoEdits = when (this) {
        BRIGHTNESS -> edits.copy(brightness = value)
        CONTRAST -> edits.copy(contrast = value)
        SATURATION -> edits.copy(saturation = value)
    }
}

private enum class PhotoTool(val label: String) {
    TRANSFORM("Transform"), ADJUST("Adjust"), DRAW("Draw"),
}

private data class PhotoSave(val operationId: String, val edits: PhotoEdits)
private data class PhotoPreviewFrame(val edits: PhotoEdits, val bitmap: Bitmap)

@Composable
internal fun PhotoEditor(entry: Entry, viewModel: BrowserViewModel, onClose: () -> Unit) {
    val initial = remember { PhotoEdits() }
    var history by remember { mutableStateOf(listOf(initial)) }
    var cursor by remember { mutableIntStateOf(0) }
    val edits = history[cursor]
    var saved by remember { mutableStateOf(initial) }
    var trial by remember { mutableStateOf<PhotoEdits?>(null) }
    var crop by remember { mutableStateOf<PhotoCrop?>(null) }
    var tool by remember { mutableStateOf(PhotoTool.TRANSFORM) }
    var adjustment by remember { mutableStateOf(PhotoAdjustment.BRIGHTNESS) }
    var brush by remember { mutableStateOf(PhotoBrush()) }
    var source by remember { mutableStateOf<PhotoSource?>(null) }
    var loadFailure by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var showFormats by remember { mutableStateOf(false) }
    var format by remember { mutableStateOf<PhotoFormat?>(null) }
    var saving by remember { mutableStateOf<PhotoSave?>(null) }
    val browser by viewModel.state.collectAsState()
    val saveStatus = saving?.let { copy -> browser.operations.firstOrNull { it.id == copy.operationId }?.status }
    LaunchedEffect(saveStatus) {
        if (saveStatus == "SUCCEEDED") saved = saving?.edits ?: saved
        if (saveStatus != null && saveStatus !in setOf("QUEUED", "RUNNING")) saving = null
    }
    val vaultId = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val vaults by viewModel.unlockedFileVaults.collectAsState()
    val locked = vaultId != null && vaultId !in vaults
    LaunchedEffect(locked) { if (locked) onClose() }
    if (locked) return

    fun apply(next: PhotoEdits) {
        trial = null
        if (next == edits) return
        history = (history.take(cursor + 1) + next).takeLast(40)
        cursor = history.lastIndex
    }

    val close = {
        when {
            crop != null -> crop = null
            (trial ?: edits) != saved -> discard = true
            else -> onClose()
        }
    }
    BackHandler(onBack = close)
    LaunchedEffect(entry.ref) {
        var staged: File? = null
        var opened: PhotoSource? = null
        try {
            if (vaultId != null) {
                val bytes = viewModel.files.readBytes(entry, MAX_PHOTO_BYTES, budgetNetwork = true).getOrThrow()
                try { withContext(Dispatchers.Default) { opened = openPhotoSource(bytes, retainDetail = true) } }
                finally { if (opened?.holdsEncodedBytes != true) bytes.fill(0) }
            } else {
                val file = viewModel.files.stagePhotoForEditor(entry).getOrThrow()
                staged = file
                withContext(Dispatchers.IO) { opened = openPhotoSource(file) }
            }
            source = opened
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            loadFailure = failure.message ?: "This image could not be decoded"
        } catch (_: OutOfMemoryError) {
            loadFailure = "This image is too large to edit"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { opened?.close() } finally { staged?.delete() }
            }
        }
    }

    val photo = source
    val cropSelection = crop
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
        val displaySize = photo?.displaySize(edits)
        ViewerBar("Edit photo", close, subtitle = displaySize?.let { "${it.width} × ${it.height}" }) {
            if (photo != null && cropSelection == null) {
                ToolIcon(Icons.AutoMirrored.Outlined.Undo, "Undo", enabled = cursor > 0) { trial = null; cursor-- }
                ToolIcon(Icons.AutoMirrored.Outlined.Redo, "Redo", enabled = cursor < history.lastIndex) { trial = null; cursor++ }
                Box {
                    ToolIcon(Icons.Outlined.Save, "Save a copy", enabled = edits != saved && trial == null && saving == null) { showFormats = true }
                    FastDropdownMenu(expanded = showFormats, onDismissRequest = { showFormats = false }) {
                        for (choice in PhotoFormat.entries) {
                            val export = photo.exportSize(edits, choice)
                            val label = if (photo.reduced) "${choice.name} · ${export.width} × ${export.height}" else choice.name
                            DropdownMenuItem(text = { Text(label) }, onClick = { showFormats = false; format = choice })
                        }
                    }
                }
            }
        }
        val previewArea = Modifier.fillMaxWidth().weight(1f).background(Color.Black)
        when {
            photo != null -> PhotoPreview(photo, trial ?: edits, cropSelection, previewArea,
                brush = brush.takeIf { tool == PhotoTool.DRAW && cropSelection == null },
                onStroke = { apply(edits.copy(strokes = edits.strokes + it)) }) { crop = it }
            else -> Box(previewArea, contentAlignment = Alignment.Center) {
                val failure = loadFailure
                if (failure == null) CircularProgressIndicator()
                else Text(failure, Modifier.padding(24.dp), color = Color.White)
            }
        }
        if (photo != null) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column {
                    if (cropSelection != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            TextButton(onClick = { crop = null }) { Text("Cancel") }
                            TextButton(onClick = { crop = PhotoCrop.Full }) { Text("Reset crop") }
                            TextButton(onClick = { apply(edits.copy(crop = cropSelection)); crop = null }) { Text("Apply") }
                        }
                    } else {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                            PhotoTool.entries.forEachIndexed { index, option ->
                                SegmentedButton(selected = tool == option, onClick = { trial = null; tool = option },
                                    shape = SegmentedButtonDefaults.itemShape(index, PhotoTool.entries.size),
                                    label = { Text(option.label) })
                            }
                        }
                        when (tool) {
                            PhotoTool.TRANSFORM -> Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                ToolIcon(Icons.Outlined.Crop, "Crop") { trial = null; crop = edits.crop }
                                ToolIcon(Icons.AutoMirrored.Outlined.RotateLeft, "Rotate left") { apply(edits.rotate(false)) }
                                ToolIcon(Icons.AutoMirrored.Outlined.RotateRight, "Rotate right") { apply(edits.rotate()) }
                                TextButton(onClick = { apply(edits.flipHorizontal()) }) { Text("Flip horizontal") }
                                TextButton(onClick = { apply(edits.flipVertical()) }) { Text("Flip vertical") }
                                TextButton(onClick = { apply(initial) }, enabled = edits != initial) { Text("Reset") }
                            }
                            PhotoTool.ADJUST -> {
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (option in PhotoAdjustment.entries) {
                                        FilterChip(adjustment == option, onClick = { trial = null; adjustment = option },
                                            label = { Text(option.label) })
                                    }
                                }
                                val selected = adjustment
                                val value = selected.value(trial ?: edits)
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Slider(value, onValueChange = { trial = selected.withValue(edits, it) },
                                        valueRange = selected.range, modifier = Modifier.weight(1f),
                                        onValueChangeFinished = { trial?.let(::apply) })
                                    TextButton(onClick = { apply(selected.withValue(edits, selected.value(initial))) }) {
                                        Text("${(value * 100).roundToInt()}%")
                                    }
                                }
                            }
                            PhotoTool.DRAW -> PhotoDrawTools(brush, minOf(photo.size.width, photo.size.height), edits.strokes.isNotEmpty(),
                                onBrush = { brush = it }, onClear = { apply(edits.copy(strokes = emptyList())) })
                        }
                    }
                }
            }
        }
    }
    if (discard) {
        AlertDialog(onDismissRequest = { discard = false },
            properties = DialogProperties(securePolicy = LocalVaultScreenshots.current.dialog(vaultId)),
            title = { Text("Discard edits?") },
            confirmButton = { TextButton(onClick = onClose) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("Keep editing") } },
        )
    }
    val output = format
    if (output != null && photo != null) {
        val name = entry.name.substringBeforeLast('.') + "-edited." + output.extension
        SaveToFolderDialog(viewModel, name, browser.preferences.showHidden, browser.session.skipVaultTransferWarning,
            onDismiss = { format = null }, failureMessage = "This image could not be saved",
            sourceVault = vaultId) { folder, chosen, confirmed ->
            val operationId = try {
                viewModel.files.saveEditedPhoto(entry, folder, chosen, output.mimeType, confirmed) { stream, checkCancelled ->
                    photo.encode(edits, output, stream, checkCancelled)
                }
            } catch (_: OutOfMemoryError) {
                currentCoroutineContext().ensureActive()
                throw IOException("This image is too large to save")
            }
            saving = PhotoSave(operationId, edits)
            operationId
        }
    }
}

@Composable
private fun PhotoPreview(source: PhotoSource, edits: PhotoEdits, crop: PhotoCrop?, modifier: Modifier,
    brush: PhotoBrush?, onStroke: (PhotoStroke) -> Unit, onCrop: (PhotoCrop) -> Unit) {
    val displayedEdits = edits.copy(crop = if (crop == null) edits.crop else PhotoCrop.Full, strokes = emptyList())
    var preview by remember(source) { mutableStateOf<PhotoPreviewFrame?>(null) }
    var failed by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source, displayedEdits) {
        try {
            val bitmap = withContext(Dispatchers.Default) { renderPhoto(source.preview, displayedEdits, maxSide = 1200) }
            preview = PhotoPreviewFrame(displayedEdits, bitmap)
            failed = false
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failed = true
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val frame = preview
        if (failed) {
            Text("This image is too large to preview", color = Color.White)
        } else if (frame != null) {
            val picture = remember(frame.bitmap) { BitmapPainter(frame.bitmap.asImageBitmap()) }
            val detail = remember(source, frame.edits) {
                val size = source.displaySize(frame.edits)
                ZoomImageDetail(IntSize(size.width, size.height)) { area, sample ->
                    withContext(Dispatchers.IO) {
                        val context = currentCoroutineContext()
                        source.renderRegion(frame.edits, Rect(area.left, area.top, area.right, area.bottom),
                            sample, context::ensureActive).asImageBitmap()
                    }
                }
            }
            val subject = remember(source, frame.edits.turns, frame.edits.mirrored, frame.edits.crop, crop != null) { Any() }
            ZoomableImage(picture, "Photo preview", subject, detail = detail, panWithOneFinger = crop == null && brush == null,
                showZoomControls = crop == null,
                overlay = if (frame.edits == displayedEdits && (crop != null || brush != null || edits.strokes.isNotEmpty())) { viewport ->
                    if (brush != null || edits.strokes.isNotEmpty()) {
                        PhotoDrawingLayer(viewport, source.size, detail.size, displayedEdits, edits.strokes, brush, onStroke)
                    }
                    if (crop != null) CropHandles(crop, viewport, detail.size, onCrop)
                } else null)
        }
    }
}

@Composable
internal fun CropHandles(crop: PhotoCrop, viewport: ZoomImageViewport, photoSize: IntSize,
    onChange: (PhotoCrop) -> Unit, enabled: Boolean = true) {
    val current by rememberUpdatedState(crop)
    val image by rememberUpdatedState(viewport.image)
    val changed by rememberUpdatedState(onChange)
    Canvas(Modifier.fillMaxSize().pointerInput(photoSize, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val bounds = image
            if (bounds.isEmpty) return@awaitEachGesture
            var drag = current
            val x = (down.position.x - bounds.left) / bounds.width
            val y = (down.position.y - bounds.top) / bounds.height
            val touch = 24.dp.toPx()
            val xRadius = minOf(touch / bounds.width, (drag.right - drag.left) / 3)
            val yRadius = minOf(touch / bounds.height, (drag.bottom - drag.top) / 3)
            val active = x in (drag.left - xRadius)..(drag.right + xRadius) &&
                y in (drag.top - yRadius)..(drag.bottom + yRadius)
            if (!active) return@awaitEachGesture
            val xEdge = cropEdge(x, drag.left, drag.right, xRadius)
            val yEdge = cropEdge(y, drag.top, drag.bottom, yRadius)
            var accumulated = Offset.Zero
            var dragging = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull { it.pressed } ?: break
                if (change.id != down.id || change.isConsumed) break
                var amount = change.positionChange()
                if (!dragging) {
                    accumulated += amount
                    if (accumulated.getDistance() <= viewConfiguration.touchSlop) continue
                    dragging = true
                    amount = accumulated
                }
                change.consume()
                val (left, right) = cropAxis(drag.left, drag.right, amount.x / bounds.width, xEdge, yEdge == 0, 1f / photoSize.width)
                val (top, bottom) = cropAxis(drag.top, drag.bottom, amount.y / bounds.height, yEdge, xEdge == 0, 1f / photoSize.height)
                drag = PhotoCrop(left, top, right, bottom)
                changed(drag)
            }
        }
    }) {
        val bounds = viewport.image
        if (bounds.isEmpty) return@Canvas
        val left = bounds.left + crop.left * bounds.width
        val top = bounds.top + crop.top * bounds.height
        val right = bounds.left + crop.right * bounds.width
        val bottom = bounds.top + crop.bottom * bounds.height
        val width = right - left
        val height = bottom - top
        val shade = Color.Black.copy(alpha = 0.65f)
        drawRect(shade, topLeft = bounds.topLeft, size = Size(bounds.width, top - bounds.top))
        drawRect(shade, topLeft = Offset(bounds.left, bottom), size = Size(bounds.width, bounds.bottom - bottom))
        drawRect(shade, topLeft = Offset(bounds.left, top), size = Size(left - bounds.left, height))
        drawRect(shade, topLeft = Offset(right, top), size = Size(bounds.right - right, height))
        drawRect(Color.White, Offset(left, top), Size(width, height), style = Stroke(1.dp.toPx()))
        for (fraction in listOf(1f / 3, 2f / 3)) {
            val x = left + width * fraction
            val y = top + height * fraction
            drawLine(Color.White.copy(alpha = 0.5f), Offset(x, top), Offset(x, bottom), 1.dp.toPx())
            drawLine(Color.White.copy(alpha = 0.5f), Offset(left, y), Offset(right, y), 1.dp.toPx())
        }
        for (x in listOf(left, right)) for (y in listOf(top, bottom)) {
            drawCircle(Color.White, 4.dp.toPx(), Offset(x, y))
        }
    }
}

private fun cropEdge(position: Float, start: Float, end: Float, radius: Float): Int = when {
    abs(position - start) <= radius -> -1
    abs(position - end) <= radius -> 1
    else -> 0
}

private fun cropAxis(start: Float, end: Float, delta: Float, edge: Int, move: Boolean, minimum: Float): Pair<Float, Float> = when {
    edge < 0 -> (start + delta).coerceIn(0f, (end - minimum).coerceAtLeast(0f)) to end
    edge > 0 -> start to (end + delta).coerceIn((start + minimum).coerceAtMost(1f), 1f)
    move -> delta.coerceIn(-start, 1f - end).let { start + it to end + it }
    else -> start to end
}
