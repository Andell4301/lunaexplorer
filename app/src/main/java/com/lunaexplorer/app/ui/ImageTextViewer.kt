package com.lunaexplorer.app.ui

import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.ImageOcrRegion
import com.lunaexplorer.app.storage.recognizeImageText
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ImageTextViewer(entry: Entry, bitmap: Bitmap, detail: PhotoSource?, viewModel: BrowserViewModel, onClose: () -> Unit) {
    val vaults by viewModel.unlockedFileVaults.collectAsState()
    val locked = entry.ref.isVaultEntry && entry.ref.provider !in vaults
    LaunchedEffect(locked) { if (locked) onClose() }
    if (locked) return

    val context = LocalContext.current.applicationContext
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val picture = remember(bitmap) { BitmapPainter(bitmap.asImageBitmap()) }
    val dimensions = remember(bitmap) { IntSize(bitmap.width, bitmap.height) }
    var selection by remember(bitmap) { mutableStateOf<PhotoCrop?>(null) }
    var result by remember(bitmap) { mutableStateOf<TextDocument?>(null) }
    var message by remember(bitmap) { mutableStateOf<String?>(null) }
    var recognition by remember(bitmap) { mutableStateOf<Job?>(null) }

    fun editSelection() { result = null; message = null }
    val close = { if (result != null) editSelection() else onClose() }
    BackHandler(onBack = close)

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
            ViewerBar("Copy text", close)
            val text = result
            if (text != null) {
                SelectionContainer(Modifier.weight(1f)) {
                    FastLazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                        items(text.rowCount) { index -> Text(text.row(index), style = MaterialTheme.typography.bodyLarge) }
                    }
                }
                message?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::editSelection) { Text("Select area") }
                    Button(onClick = {
                        scope.launch {
                            try {
                                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Image text", text.text)))
                                message = "Copied"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                ensureActive()
                                message = "Could not copy text"
                            }
                        }
                    }) { Text("Copy text") }
                }
            } else {
                val busy = recognition != null
                val crop = selection
                ZoomableImage(picture, entry.name, bitmap, Modifier.weight(1f).background(Color.Black),
                    panWithOneFinger = false, overlay = { viewport ->
                        val changed: (PhotoCrop) -> Unit = { selection = it; message = null }
                        if (crop == null) DrawTextRegion(viewport, !busy, changed)
                        else Box(Modifier.fillMaxSize().testTag("image-text-region")) {
                            CropHandles(crop, viewport, dimensions, changed, enabled = !busy)
                        }
                    })
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val notice = message
                Text(notice ?: if (busy) "Recognizing text…" else if (crop == null) "Drag to select an area" else "Selected area",
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp), style = MaterialTheme.typography.bodySmall,
                    color = if (notice == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically) {
                    if (busy) TextButton(onClick = { recognition?.cancel() }) { Text("Cancel") }
                    else {
                        if (crop != null) TextButton(onClick = { selection = null; message = null }) { Text("Reset") }
                        Button(onClick = {
                            if (recognition != null) return@Button
                            message = null
                            recognition = scope.launch(start = CoroutineStart.LAZY) {
                                try {
                                    val area = crop?.let { ImageOcrRegion(it.left, it.top, it.right, it.bottom) } ?: ImageOcrRegion()
                                    val recognized = recognizeSelection(context, bitmap, detail.takeIf { crop != null }, area)
                                    val document = if (recognized.isBlank()) null else withContext(Dispatchers.Default) {
                                        TextDocument.prepare(recognized) { ensureActive() }
                                    }
                                    ensureActive()
                                    if (entry.ref.isVaultEntry && entry.ref.provider !in viewModel.unlockedFileVaults.value) return@launch
                                    if (document == null) message = "No text recognized" else result = document
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    ensureActive()
                                    message = "Could not recognize text"
                                } catch (_: LinkageError) {
                                    ensureActive()
                                    message = "The OCR engine could not start"
                                } catch (_: OutOfMemoryError) {
                                    ensureActive()
                                    message = "This image is too large to recognize"
                                } finally { recognition = null }
                            }
                            recognition?.start()
                        }) { Text(if (crop == null) "Recognize image" else "Recognize selection") }
                    }
                }
            }
        }
    }
}

private suspend fun recognizeSelection(context: Context, preview: Bitmap, detail: PhotoSource?, area: ImageOcrRegion): String {
    if (detail == null) return recognizeImageText(context, preview, area)
    return withContext(Dispatchers.IO) {
        val bounds = area.pixelBounds(detail.size.width, detail.size.height)
        var sample = 1
        while (((bounds.width() - 1) / sample + 1L) * ((bounds.height() - 1) / sample + 1L) > MAX_PHOTO_TILE_PIXELS) sample *= 2
        val selected = detail.renderRegion(PhotoEdits(), bounds, sample) { ensureActive() }
        try { recognizeImageText(context, selected, ImageOcrRegion()) }
        finally { selected.recycle() }
    }
}

@Composable
private fun DrawTextRegion(viewport: ZoomImageViewport, enabled: Boolean, onSelection: (PhotoCrop) -> Unit) {
    val image by rememberUpdatedState(viewport.image)
    val select by rememberUpdatedState(onSelection)
    var draft by remember { mutableStateOf<Rect?>(null) }
    Canvas(Modifier.fillMaxSize().testTag("image-text-region").pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val bounds = image
            val start = down.position
            if (bounds.isEmpty || start !in bounds) return@awaitEachGesture
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.id != down.id && it.pressed }) break
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    val end = Offset(change.position.x.coerceIn(bounds.left, bounds.right),
                        change.position.y.coerceIn(bounds.top, bounds.bottom))
                    if (draft != null || (end - start).getDistance() >= viewConfiguration.touchSlop) {
                        val box = Rect(minOf(start.x, end.x), minOf(start.y, end.y), maxOf(start.x, end.x), maxOf(start.y, end.y))
                        if (!change.pressed) {
                            if (!box.isEmpty) select(PhotoCrop((box.left - bounds.left) / bounds.width,
                                (box.top - bounds.top) / bounds.height, (box.right - bounds.left) / bounds.width,
                                (box.bottom - bounds.top) / bounds.height))
                            break
                        }
                        draft = box
                        change.consume()
                    } else if (!change.pressed) break
                }
            } finally { draft = null }
        }
    }) {
        draft?.let { drawRect(Color.White, it.topLeft, it.size, style = Stroke(1.dp.toPx())) }
    }
}
