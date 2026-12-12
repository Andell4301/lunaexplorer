package com.lunaexplorer.app.ui

import android.graphics.Matrix
import android.util.Size
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

internal data class PhotoBrush(
    val color: Int = -1,
    val width: Float = .025f,
    val erase: Boolean = false,
    val eraseWidth: Float = .06f,
) {
    val activeWidth: Float get() = if (erase) eraseWidth else width
}

private val brushColors = listOf(
    "White" to -1, "Black" to 0xff000000.toInt(), "Red" to 0xffff0000.toInt(),
    "Yellow" to 0xffffd600.toInt(), "Green" to 0xff00bd64.toInt(), "Blue" to 0xff297bff.toInt(),
)

@Composable
internal fun PhotoDrawTools(brush: PhotoBrush, shortSide: Int, hasDrawing: Boolean,
    onBrush: (PhotoBrush) -> Unit, onClear: () -> Unit) {
    val diameter = (brush.activeWidth * shortSide).coerceAtLeast(1f)
    val widthLabel = if (brush.erase) "Eraser size" else "Brush size"
    val maxWidth = if (brush.erase) .25f else .1f
    val sizeLabel = "${diameter.roundToInt()} px"
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = !brush.erase, onClick = { onBrush(brush.copy(erase = false)) }, label = { Text("Brush") })
            FilterChip(selected = brush.erase, onClick = { onBrush(brush.copy(erase = true)) }, label = { Text("Eraser") })
            TextButton(onClick = onClear, enabled = hasDrawing) { Text("Clear drawing") }
        }
        if (!brush.erase) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                verticalAlignment = Alignment.CenterVertically) {
                for ((name, value) in brushColors) {
                    val selected = brush.color == value
                    val outline = MaterialTheme.colorScheme.run { if (selected) primary else outlineVariant }
                    Box(Modifier.size(48.dp).selectable(selected = selected, role = Role.RadioButton,
                        onClick = { onBrush(brush.copy(color = value)) })
                        .semantics { contentDescription = name }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(32.dp).border(if (selected) 2.dp else 1.dp, outline, CircleShape)
                            .padding(4.dp).background(Color(value), CircleShape))
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(widthLabel, style = MaterialTheme.typography.labelMedium)
            Slider(ln(diameter), {
                val width = exp(it) / shortSide
                onBrush(if (brush.erase) brush.copy(eraseWidth = width) else brush.copy(width = width))
            }, modifier = Modifier.weight(1f).semantics {
                contentDescription = widthLabel
                stateDescription = sizeLabel
            }, valueRange = 0f..ln(maxOf(2f, shortSide * maxWidth)))
            Text(sizeLabel, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun PhotoDrawingLayer(viewport: ZoomImageViewport, sourceSize: Size, displaySize: IntSize,
    edits: PhotoEdits, strokes: List<PhotoStroke>, brush: PhotoBrush?, onStroke: (PhotoStroke) -> Unit,
    texts: List<PhotoText> = emptyList(), textToMove: PhotoText? = null, onMoveText: (Offset) -> Unit = {}) {
    val bounds = viewport.image
    val position = remember(sourceSize, displaySize, edits.turns, edits.mirrored, edits.crop, bounds) {
        photoDrawingTransform(sourceSize, edits).apply {
            postScale(bounds.width / displaySize.width, bounds.height / displaySize.height)
            postTranslate(bounds.left, bounds.top)
        }
    }
    val livePoints = remember { mutableStateListOf<Offset>() }
    var liveBrush by remember { mutableStateOf<PhotoBrush?>(null) }
    var liveTextPosition by remember { mutableStateOf<Offset?>(null) }
    val currentBounds by rememberUpdatedState(bounds)
    val currentPosition by rememberUpdatedState(position)
    val currentBrush by rememberUpdatedState(brush)
    val currentText by rememberUpdatedState(textToMove)
    val hasInk by rememberUpdatedState(strokes.any { !it.erase })
    val commit by rememberUpdatedState(onStroke)
    val moveText by rememberUpdatedState(onMoveText)

    val drawInput = if (brush == null && textToMove == null) Modifier else Modifier.pointerInput(
        sourceSize, edits.turns, edits.mirrored, edits.crop, brush != null, textToMove?.id,
    ) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val window = currentBounds
            val tool = currentBrush
            val moving = currentText.takeIf { tool == null }
            if (tool == null && moving == null) return@awaitEachGesture
            if (tool?.erase == true && !hasInk) return@awaitEachGesture
            if (window.isEmpty || !window.contains(down.position)) return@awaitEachGesture
            val inverse = Matrix()
            val transform = currentPosition
            if (!transform.invert(inverse)) return@awaitEachGesture
            val point = FloatArray(2)
            fun map(position: Offset): Offset {
                point[0] = position.x.coerceIn(window.left, window.right)
                point[1] = position.y.coerceIn(window.top, window.bottom)
                inverse.mapPoints(point)
                return Offset((point[0] / sourceSize.width).coerceIn(0f, 1f),
                    (point[1] / sourceSize.height).coerceIn(0f, 1f))
            }
            down.consume()
            liveBrush = tool
            val anchor = moving?.let { transform.photoPoint(sourceSize, it.position) }
            val touchSlop = viewConfiguration.touchSlop
            var draggingText = false
            if (moving == null) livePoints.add(map(down.position))
            var last = down.position
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.id != down.id && it.pressed }) break
                    val change = event.changes.find { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    change.consume()
                    if (!change.pressed || (change.position - last).getDistanceSquared() >= 1f) {
                        if (moving != null && anchor != null) {
                            val delta = change.position - down.position
                            draggingText = draggingText || delta.getDistanceSquared() >= touchSlop * touchSlop
                            liveTextPosition = when {
                                draggingText -> map(anchor + delta)
                                change.pressed -> null
                                (change.position - anchor).getDistanceSquared() < 1f -> moving.position
                                else -> map(change.position)
                            }
                        } else {
                            val next = map(change.position)
                            if (next != livePoints.last()) livePoints.add(next)
                        }
                        last = change.position
                    }
                    if (!change.pressed) {
                        if (tool != null) {
                            commit(tool.stroke(livePoints.toList(), sourceSize))
                        } else {
                            liveTextPosition?.let(moveText)
                        }
                        break
                    }
                }
            } finally {
                livePoints.clear()
                liveBrush = null
                liveTextPosition = null
            }
        }
    }

    Canvas(Modifier.fillMaxSize().then(drawInput)) {
        if (bounds.isEmpty) return@Canvas
        clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom) {
            val activePosition = liveTextPosition
            val movingId = textToMove?.id
            val visibleTexts = if (activePosition == null || movingId == null) texts
                else texts.map { if (it.id == movingId) it.copy(position = activePosition) else it }
            drawIntoCanvas { canvas ->
                val liveStroke = liveBrush?.takeIf { livePoints.isNotEmpty() }?.stroke(livePoints, sourceSize)
                drawPhotoStrokes(canvas.nativeCanvas, sourceSize, position, if (liveStroke == null) strokes else strokes + liveStroke)
                drawPhotoText(canvas.nativeCanvas, sourceSize, position, visibleTexts)
            }
            if (textToMove != null) {
                val anchor = position.photoPoint(sourceSize, activePosition ?: textToMove.position)
                val radius = 7.dp.toPx()
                drawCircle(Color.Black, radius, anchor, style = Stroke(3.dp.toPx()))
                drawCircle(Color.White, radius, anchor, style = Stroke(1.dp.toPx()))
            }
        }
    }
}

private fun PhotoBrush.stroke(points: List<Offset>, sourceSize: Size): PhotoStroke =
    PhotoStroke(points, activeWidth.coerceAtLeast(1f / minOf(sourceSize.width, sourceSize.height)), color, erase)

private fun Matrix.photoPoint(size: Size, point: Offset): Offset {
    val coordinates = floatArrayOf(point.x * size.width, point.y * size.height)
    mapPoints(coordinates)
    return Offset(coordinates[0], coordinates[1])
}
