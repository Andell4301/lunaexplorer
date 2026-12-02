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

internal data class PhotoBrush(val color: Int = -1, val width: Float = .025f)

private val brushColors = listOf(
    "White" to -1, "Black" to 0xff000000.toInt(), "Red" to 0xffff0000.toInt(),
    "Yellow" to 0xffffd600.toInt(), "Green" to 0xff00bd64.toInt(), "Blue" to 0xff297bff.toInt(),
)

@Composable
internal fun PhotoDrawTools(brush: PhotoBrush, shortSide: Int, hasDrawing: Boolean,
    onBrush: (PhotoBrush) -> Unit, onClear: () -> Unit) {
    val diameter = (brush.width * shortSide).coerceAtLeast(1f)
    val sizeLabel = "${diameter.roundToInt()} px"
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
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
            TextButton(onClick = onClear, enabled = hasDrawing) { Text("Clear drawing") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Brush size", style = MaterialTheme.typography.labelMedium)
            Slider(ln(diameter), { onBrush(brush.copy(width = exp(it) / shortSide)) }, modifier = Modifier.weight(1f)
                .semantics {
                    contentDescription = "Brush size"
                    stateDescription = sizeLabel
                }, valueRange = 0f..ln(maxOf(2f, shortSide * .1f)))
            Text(sizeLabel, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun PhotoDrawingLayer(viewport: ZoomImageViewport, sourceSize: Size, displaySize: IntSize,
    edits: PhotoEdits, strokes: List<PhotoStroke>, brush: PhotoBrush?, onStroke: (PhotoStroke) -> Unit) {
    val bounds = viewport.image
    val position = remember(sourceSize, displaySize, edits, bounds) {
        photoDrawingTransform(sourceSize, edits).apply {
            postScale(bounds.width / displaySize.width, bounds.height / displaySize.height)
            postTranslate(bounds.left, bounds.top)
        }
    }
    val livePoints = remember { mutableStateListOf<Offset>() }
    var liveBrush by remember { mutableStateOf<PhotoBrush?>(null) }
    val currentBounds by rememberUpdatedState(bounds)
    val currentPosition by rememberUpdatedState(position)
    val currentBrush by rememberUpdatedState(brush)
    val commit by rememberUpdatedState(onStroke)

    val drawInput = if (brush == null) Modifier else Modifier.pointerInput(sourceSize, edits.turns, edits.mirrored, edits.crop) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val window = currentBounds
            val selected = currentBrush ?: return@awaitEachGesture
            val tool = selected.copy(width = selected.width.coerceAtLeast(1f / minOf(sourceSize.width, sourceSize.height)))
            if (window.isEmpty || !window.contains(down.position)) return@awaitEachGesture
            val inverse = Matrix()
            if (!currentPosition.invert(inverse)) return@awaitEachGesture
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
            livePoints.add(map(down.position))
            var last = down.position
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.id != down.id && it.pressed }) break
                    val change = event.changes.find { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    change.consume()
                    if (!change.pressed || (change.position - last).getDistanceSquared() >= 1f) {
                        val next = map(change.position)
                        if (next != livePoints.last()) livePoints.add(next)
                        last = change.position
                    }
                    if (!change.pressed) {
                        commit(PhotoStroke(livePoints.toList(), tool.width, tool.color))
                        break
                    }
                }
            } finally {
                livePoints.clear()
                liveBrush = null
            }
        }
    }

    Canvas(Modifier.fillMaxSize().then(drawInput)) {
        if (bounds.isEmpty) return@Canvas
        clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom) {
            drawIntoCanvas { canvas ->
                drawPhotoStrokes(canvas.nativeCanvas, sourceSize, position, strokes)
                val tool = liveBrush
                if (tool != null && livePoints.isNotEmpty()) {
                    val stroke = PhotoStroke(livePoints, tool.width, tool.color)
                    drawPhotoStrokes(canvas.nativeCanvas, sourceSize, position, listOf(stroke))
                }
            }
        }
    }
}
