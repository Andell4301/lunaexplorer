package com.lunaexplorer.app.ui

import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import java.util.Locale

@Composable
internal fun PdfTextComposer(value: String, onValue: (String) -> Unit, label: String, onCancel: () -> Unit,
    onApply: () -> Unit, allowBlank: Boolean, modifier: Modifier = Modifier, singleLine: Boolean = false, error: String? = null,
    onPickDate: (() -> Unit)? = null, maxLength: Int = if (singleLine) 1_000 else 12_000, canClear: Boolean = false,
    leadingAction: (@Composable () -> Unit)? = null) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    Surface(modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 10.dp) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            OutlinedTextField(value, { if (it.length <= maxLength && (!singleLine || it.none(Char::isISOControl))) onValue(it) },
                Modifier.fillMaxWidth().focusRequester(focus), label = { Text(label, maxLines = 1) },
                singleLine = singleLine, maxLines = if (singleLine) 1 else 4, isError = error != null,
                supportingText = error?.let { message -> { Text(message) } }, trailingIcon = when {
                    onPickDate != null -> ({ IconButton(onClick = onPickDate) { Icon(Icons.Outlined.CalendarToday, "Choose date") } })
                    canClear && value.isNotEmpty() -> ({ IconButton(onClick = { onValue("") }) { Icon(Icons.Outlined.Clear, "Clear text") } })
                    else -> null
                })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (leadingAction != null) {
                    leadingAction()
                    Spacer(Modifier.weight(1f))
                }
                TextButton(onCancel) { Text("Cancel") }
                TextButton(onApply, enabled = error == null && (allowBlank || value.isNotBlank())) { Text("Apply") }
            }
        }
    }
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
}

@Composable
internal fun PdfInkColorButton(color: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled) {
        PdfInkColorIcon(color.takeIf { enabled }, label)
    }
}

@Composable
internal fun PdfInkColorIcon(color: Int?, label: String? = null) {
    Icon(Icons.Outlined.Palette, label, tint = color?.let { Color(it) } ?: LocalContentColor.current)
}

@Composable
internal fun KeepPdfPageSizeWhileTyping(active: Boolean) {
    val view = LocalView.current
    val window = remember(view) { (view.parent as? DialogWindowProvider)?.window }
    DisposableEffect(window, active) {
        if (active && Build.VERSION.SDK_INT >= 30 && window != null) {
            val previous = window.attributes.softInputMode
            window.setSoftInputMode((previous and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            onDispose { window.setSoftInputMode(previous) }
        } else onDispose {}
    }
}

internal fun parsePdfAnnotationHex(typed: String): Int? {
    val digits = typed.trim().removePrefix("#")
    val rgb = when (digits.length) {
        3 -> digits.map { "$it$it" }.joinToString("")
        6 -> digits
        else -> return null
    }
    if (rgb.any { it.digitToIntOrNull(16) == null }) return null
    return rgb.toInt(16) or (0xff shl 24)
}

private fun Int.pdfColorHex(): String = String.format(Locale.ROOT, "#%06X", this and 0xffffff)

private fun Int.pdfColorRgb(): List<String> = listOf(AndroidColor.red(this), AndroidColor.green(this), AndroidColor.blue(this))
    .map(Int::toString)

@Composable
internal fun PdfColorPicker(initial: Int, title: String, onApply: (Int) -> Unit, onDismiss: () -> Unit) {
    val shape = MaterialTheme.shapes.medium
    val initialHsv = remember(initial) { FloatArray(3).also { AndroidColor.colorToHSV(initial, it) } }
    var hue by remember(initial) { mutableFloatStateOf(initialHsv[0]) }
    var saturation by remember(initial) { mutableFloatStateOf(initialHsv[1]) }
    var brightness by remember(initial) { mutableFloatStateOf(initialHsv[2]) }
    var color by remember(initial) { mutableIntStateOf(initial) }
    var hex by remember(initial) { mutableStateOf(initial.pdfColorHex()) }
    var rgb by remember(initial) { mutableStateOf(initial.pdfColorRgb()) }
    var rgbMode by remember { mutableStateOf(false) }

    fun pick(value: Int, fromInput: Boolean = false) {
        color = value
        if (!fromInput || rgbMode) hex = value.pdfColorHex()
        if (!fromInput || !rgbMode) rgb = value.pdfColorRgb()
        if (fromInput) {
            val hsv = FloatArray(3).also { AndroidColor.colorToHSV(value, it) }
            hue = hsv[0]
            saturation = hsv[1]
            brightness = hsv[2]
        }
    }
    fun fromPlane(point: Offset) {
        saturation = point.x
        brightness = 1f - point.y
        pick(AndroidColor.HSVToColor(floatArrayOf(hue, saturation, brightness)))
    }
    val rgbBytes = rgb.map { it.toIntOrNull()?.takeIf { value -> value in 0..255 } }
    val valid = if (rgbMode) rgbBytes.all { it != null } else parsePdfAnnotationHex(hex) != null
    val updatePlane by rememberUpdatedState(::fromPlane)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().clickable(onClick = onDismiss)) {
            Canvas(Modifier.fillMaxSize()) { drawRect(Color.Black.copy(alpha = .4f)) }
        }
        Surface(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
            .padding(10.dp).widthIn(max = 480.dp).fillMaxWidth().heightIn(max = (maxHeight - 20.dp).coerceAtLeast(0.dp)),
            shape = MaterialTheme.shapes.large, shadowElevation = 12.dp, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.fastVerticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(10.dp))
                Canvas(Modifier.fillMaxWidth().height(128.dp).clip(shape).pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        fun select(position: Offset) {
                            if (size.width > 0 && size.height > 0) updatePlane(Offset(
                                (position.x / size.width).coerceIn(0f, 1f), (position.y / size.height).coerceIn(0f, 1f)))
                        }
                        down.consume()
                        select(down.position)
                        do {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            select(change.position)
                            change.consume()
                        } while (change.pressed)
                    }
                }.semantics { contentDescription = "Saturation and brightness" }) {
                    drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f))))
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                    val point = Offset(saturation * size.width, (1f - brightness) * size.height)
                    drawCircle(Color.Black, 8.dp.toPx(), point, style = Stroke(3.dp.toPx()))
                    drawCircle(Color.White, 8.dp.toPx(), point, style = Stroke(1.dp.toPx()))
                }
                Slider(hue, { hue = it; pick(AndroidColor.HSVToColor(floatArrayOf(hue, saturation, brightness))) },
                    Modifier.semantics { contentDescription = "Hue" }, valueRange = 0f..359.99f)
                FlowRow {
                    for ((name, swatch) in pdfAnnotationColors) {
                        IconButton(onClick = { pick(swatch, fromInput = true); hex = swatch.pdfColorHex(); rgb = swatch.pdfColorRgb() }) {
                            Canvas(Modifier.size(26.dp).semantics { contentDescription = "$name annotation color" }) {
                                drawCircle(Color(swatch))
                                drawCircle(Color.Gray, style = Stroke(1.dp.toPx()))
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Canvas(Modifier.size(32.dp).clip(shape)) { drawRect(Color(color)) }
                    FilterChip(!rgbMode, { rgbMode = false; hex = color.pdfColorHex() }, label = { Text("Hex") })
                    FilterChip(rgbMode, { rgbMode = true; rgb = color.pdfColorRgb() }, label = { Text("RGB") })
                }
                if (!rgbMode) OutlinedTextField(hex, { value ->
                    if (value.length <= 12) {
                        hex = value
                        parsePdfAnnotationHex(value)?.let { pick(it, fromInput = true) }
                    }
                }, Modifier.fillMaxWidth(), label = { Text("Hex color") }, singleLine = true, isError = !valid)
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Red", "Green", "Blue").forEachIndexed { index, label ->
                        OutlinedTextField(rgb[index], { value ->
                            if (value.length <= 3 && value.all(Char::isDigit)) {
                                rgb = rgb.toMutableList().apply { set(index, value) }
                                val numbers = rgb.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
                                if (numbers.all { it != null }) pick(AndroidColor.rgb(numbers[0]!!, numbers[1]!!, numbers[2]!!), fromInput = true)
                            }
                        }, Modifier.weight(1f), label = { Text(label) }, singleLine = true, isError = rgbBytes[index] == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onDismiss) { Text("Cancel") }
                    TextButton(onClick = { onApply(color) }, enabled = valid) { Text("Apply") }
                }
            }
        }
    }
}
