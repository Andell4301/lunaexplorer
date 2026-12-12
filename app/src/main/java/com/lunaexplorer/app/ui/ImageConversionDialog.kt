package com.lunaexplorer.app.ui

import android.graphics.Rect
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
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
import java.io.Closeable
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

internal enum class ImageDimension { WIDTH, HEIGHT }

internal data class ImageResizeFields(
    val original: Size,
    val width: String = original.width.toString(),
    val height: String = original.height.toString(),
    val locked: Boolean = true,
    private val lastEdited: ImageDimension = ImageDimension.WIDTH,
) {
    fun edit(dimension: ImageDimension, value: String): ImageResizeFields {
        val updated = when (dimension) {
            ImageDimension.WIDTH -> copy(width = value, lastEdited = dimension)
            ImageDimension.HEIGHT -> copy(height = value, lastEdited = dimension)
        }
        return if (locked) updated.matchAspect() else updated
    }

    fun lock(locked: Boolean): ImageResizeFields {
        val updated = copy(locked = locked)
        return if (locked) updated.matchAspect() else updated
    }

    fun sizeFor(format: ImageConversionFormat): Size? {
        val w = width.toIntOrNull() ?: return null
        val h = height.toIntOrNull() ?: return null
        return if (format.acceptsSize(w, h)) Size(w, h) else null
    }

    private fun matchAspect(): ImageResizeFields = when (lastEdited) {
        ImageDimension.WIDTH -> copy(height = proportionalDimension(width, original.width, original.height))
        ImageDimension.HEIGHT -> copy(width = proportionalDimension(height, original.height, original.width))
    }
}

private fun proportionalDimension(value: String, from: Int, to: Int): String {
    val edited = value.toIntOrNull()?.takeIf { it > 0 } ?: return ""
    return ((edited.toLong() * to + from / 2) / from).coerceAtLeast(1).toString()
}

private data class ImageConversionSession(val source: ImageConversionSource, val verify: suspend () -> Unit)
internal class ImageConversionPreview(val bytes: Long, val source: PhotoSource, private val discard: () -> Unit = {}) : Closeable {
    override fun close() {
        try { source.close() } finally { discard() }
    }
}

@Composable
internal fun ImageConversionDialog(entry: Entry, reduce: Boolean, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val vault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = vault != null && vault !in unlocked
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(locked) { if (locked) dismiss() }
    if (locked) return

    val screenshots = LocalVaultScreenshots.current
    ProtectDialogOverview(vault != null && screenshots.block)
    val properties = DialogProperties(securePolicy = screenshots.dialog(vault))
    val title = if (reduce) "Reduce file size" else "Convert file"
    var loaded by remember(entry.ref) { mutableStateOf<ImageConversionSession?>(null) }
    var failure by remember(entry.ref) { mutableStateOf<String?>(null) }
    LaunchedEffect(entry.ref) {
        try {
            viewModel.files.withImageConversionSource(entry) { source, verify ->
                loaded = ImageConversionSession(source, verify)
                awaitCancellation()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not open image"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "This image is too large to open"
        }
    }
    val session = loaded
    if (session == null) {
        AlertDialog(onDismissRequest = onDismiss, properties = properties, title = { Text(title) },
            text = vaultDialogContent(vault != null) {
                val message = failure
                if (message == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Text(message, color = MaterialTheme.colorScheme.error)
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(if (failure == null) "Cancel" else "Close") } })
        return
    }

    val source = session.source
    val formats = remember(reduce) {
        val available = availableImageConversionFormats()
        if (reduce) available.filter { it != ImageConversionFormat.BMP && it != ImageConversionFormat.TIFF } else available
    }
    val initialFormat = remember(source, reduce) {
        val originalPng = entry.mimeType == "image/png" || entry.name.endsWith(".png", ignoreCase = true)
        val fitting = formats.filter { it.acceptsSize(source.size.width, source.size.height) }
        when {
            reduce -> source.defaultReductionFormat.takeIf { it in fitting } ?: ImageConversionFormat.PNG
            originalPng -> listOf(ImageConversionFormat.WEBP_LOSSLESS, ImageConversionFormat.TIFF)
                .firstOrNull { it in fitting } ?: ImageConversionFormat.PNG
            else -> ImageConversionFormat.PNG
        }
    }
    var format by remember(source, reduce) { mutableStateOf(initialFormat) }
    var resize by remember(source, reduce) { mutableStateOf(false) }
    var dimensions by remember(source, reduce) { mutableStateOf(ImageResizeFields(source.size)) }
    var pngLossy by remember(source, reduce) { mutableStateOf(false) }
    var quality by remember(source, reduce) { mutableIntStateOf(if (reduce) 85 else 100) }
    val adjustQuality = format.adjustableQuality && (format != ImageConversionFormat.PNG || pngLossy)
    val size = if (resize) dimensions.sizeFor(format) else source.size.takeIf { format.acceptsSize(it.width, it.height) }
    val plan = size?.let {
        ImageConversionPlan(format, it.width, it.height, quality.takeIf { adjustQuality && (format != ImageConversionFormat.PNG || it < 100) })
    }
    var savedPlan by remember(source, reduce) { mutableStateOf<ImageConversionPlan?>(null) }
    var previewRequest by remember(source, plan) { mutableStateOf<Any?>(null) }
    var preview by remember(previewRequest) { mutableStateOf<ImageConversionPreview?>(null) }
    var previewFailure by remember(previewRequest) { mutableStateOf<String?>(null) }
    val preparingPreview = previewRequest != null && preview == null && previewFailure == null
    LaunchedEffect(source, plan, previewRequest) {
        if (plan == null || previewRequest == null) return@LaunchedEffect
        var opened: ImageConversionPreview? = null
        try {
            opened = viewModel.files.previewImageConversion(entry, source, plan, session.verify)
            preview = opened
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            previewFailure = error.message ?: "Could not preview the result"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            previewFailure = "This image is too large to preview"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { opened?.close() }
        }
    }

    val output = savedPlan
    if (output != null) {
        val state by viewModel.state.collectAsState()
        var queued by remember(output) { mutableStateOf(false) }
        SaveToFolderDialog(viewModel, convertedName(entry.name, output.format, reduce),
            state.preferences.showHidden, state.session.skipVaultTransferWarning,
            onDismiss = { if (queued) onDismiss() else savedPlan = null },
            failureMessage = "Could not save image", sourceVault = vault, sourceRefs = listOf(entry.ref)) { folder, name, confirmed ->
            try {
                viewModel.files.saveImageConversion(entry, source, output, folder, name, confirmed, session.verify).also { queued = true }
            } catch (_: OutOfMemoryError) {
                coroutineContext.ensureActive()
                throw IOException("This image is too large to save")
            }
        }
        return
    }

    val focus = LocalFocusManager.current
    AlertDialog(onDismissRequest = onDismiss, properties = properties, title = { Text(title) },
        text = vaultDialogContent(vault != null) {
            Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState(), reserveScrollbarSpace = true),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("Original  ${source.size.width} × ${source.size.height}  ·  ${formatBytes(source.originalBytes)}",
                    style = MaterialTheme.typography.bodySmall)
                ImageFormatChooser(formats, format) { format = it }
                if (reduce) {
                    SwitchRow("Resize image", resize) { resize = it }
                    if (resize) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ImageDimensionField("Width", dimensions.width, Modifier.weight(1f)) {
                                dimensions = dimensions.edit(ImageDimension.WIDTH, it)
                            }
                            ImageDimensionField("Height", dimensions.height, Modifier.weight(1f)) {
                                dimensions = dimensions.edit(ImageDimension.HEIGHT, it)
                            }
                        }
                        SwitchRow("Lock aspect ratio", dimensions.locked) { dimensions = dimensions.lock(it) }
                    }
                    if (format == ImageConversionFormat.PNG) SwitchRow("Reduce colors", pngLossy) { pngLossy = it }
                }
                if (adjustQuality) {
                    Text("Quality  $quality%", style = MaterialTheme.typography.labelLarge)
                    Slider(quality.toFloat(), { quality = it.roundToInt() }, valueRange = 1f..100f,
                        modifier = Modifier.semantics { contentDescription = "Quality" })
                }
                if (plan == null) {
                    Text("Dimensions are unsupported for ${format.label}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                } else {
                    for (notice in source.notices(plan)) Text(notice, style = MaterialTheme.typography.bodySmall)
                }
                if (reduce) {
                    TextButton(enabled = plan != null && !preparingPreview, onClick = {
                        focus.clearFocus()
                        previewRequest = Any()
                    }) { Text("Preview") }
                    if (preparingPreview) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (plan != null) preview?.let { ResultingImage(it, plan, source.originalBytes, vault) }
                    previewFailure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TextButton(enabled = plan != null && !preparingPreview, onClick = {
            focus.clearFocus()
            savedPlan = plan
        }) { Text("Save a copy") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun ResultingImage(preview: ImageConversionPreview, plan: ImageConversionPlan, originalBytes: Long, vault: String?) {
    val requester = remember(preview) { BringIntoViewRequester() }
    var placed by remember(preview) { mutableStateOf(false) }
    var expanded by remember(preview) { mutableStateOf(false) }
    LaunchedEffect(requester, placed) { if (placed) requester.bringIntoView() }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(requester).onGloballyPositioned { placed = true },
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Output  ${plan.width} × ${plan.height}  ·  ${formatBytes(preview.bytes)}",
            style = MaterialTheme.typography.bodyMedium)
        val difference = when {
            preview.bytes < originalBytes -> "${formatBytes(originalBytes - preview.bytes)} smaller"
            preview.bytes > originalBytes -> "${formatBytes(preview.bytes - originalBytes)} larger"
            else -> "Same size as original"
        }
        Text(difference, style = MaterialTheme.typography.bodySmall)
        Image(remember(preview) { preview.source.preview.asImageBitmap() }, contentDescription = "Resulting image",
            modifier = Modifier.fillMaxWidth().height(192.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable(role = Role.Button, onClickLabel = "Open full-size preview") { expanded = true },
            contentScale = ContentScale.Fit)
    }
    if (expanded) FullSizeConversionPreview(preview, vault) { expanded = false }
}

@Composable
private fun FullSizeConversionPreview(preview: ImageConversionPreview, vault: String?, dismiss: () -> Unit) {
    val source = preview.source
    val size = source.size
    val painter = remember(source) { BitmapPainter(source.preview.asImageBitmap()) }
    val detail = remember(source) {
        ZoomImageDetail(IntSize(size.width, size.height)) { area, sample ->
            withContext(Dispatchers.IO) {
                val cancel = currentCoroutineContext()::ensureActive
                source.renderRegion(PhotoEdits(), Rect(area.left, area.top, area.right, area.bottom), sample, cancel).asImageBitmap()
            }
        }
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, securePolicy = LocalVaultScreenshots.current.dialog(vault)),
        content = vaultDialogContent(vault != null) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    ViewerBar("Resulting image", dismiss, subtitle = "${size.width} × ${size.height}") {}
                    ZoomableImage(painter, "Full-size result", preview, Modifier.weight(1f).background(MaterialTheme.colorScheme.surface),
                        detail = detail, showZoomControls = true)
                }
            }
        })
}

@Composable
private fun ImageFormatChooser(formats: List<ImageConversionFormat>, selected: ImageConversionFormat,
    choose: (ImageConversionFormat) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text("Format", style = MaterialTheme.typography.labelLarge)
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(selected.label) }
        FastDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (format in formats) DropdownMenuItem(text = { Text(format.label) }, onClick = {
                open = false
                choose(format)
            })
        }
    }
}

@Composable
private fun ImageDimensionField(label: String, value: String, modifier: Modifier, change: (String) -> Unit) {
    OutlinedTextField(value, onValueChange = change, modifier = modifier, label = { Text(label) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = value.isNotEmpty() && value.toIntOrNull()?.let { it > 0 } != true)
}

private fun convertedName(name: String, format: ImageConversionFormat, reduce: Boolean): String {
    val stem = name.substringBeforeLast('.').ifEmpty { name }
    val suffix = when {
        reduce -> "-reduced"
        name.substringAfterLast('.', "").equals(format.extension, ignoreCase = true) -> "-converted"
        else -> ""
    }
    return "$stem$suffix.${format.extension}"
}
