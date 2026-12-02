package com.lunaexplorer.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPoint

internal class PdfHandwrittenSignature(private val strokes: List<List<Offset>>) {
    private val minX = strokes.minOf { stroke -> stroke.minOf { it.x } }
    private val minY = strokes.minOf { stroke -> stroke.minOf { it.y } }
    private val inkWidth = (strokes.maxOf { stroke -> stroke.maxOf { it.x } } - minX).coerceAtLeast(1f)
    private val inkHeight = (strokes.maxOf { stroke -> stroke.maxOf { it.y } } - minY).coerceAtLeast(1f)

    fun place(page: PdfEditPage, at: PdfEditPoint, display: IntSize, color: Int): List<PdfEditAnnotation> {
        val anchor = at.rotatePdfPoint(page.quarterTurns)
        val fit = minOf(display.width * .27f / inkWidth, display.height * .20f / inkHeight)
        val left = anchor.x.coerceAtMost(1f - inkWidth * fit / display.width)
        val top = anchor.y.coerceAtMost(1f - inkHeight * fit / display.height)
        return strokes.map { line ->
            val points = line.map { position ->
                PdfEditPoint(left + (position.x - minX) * fit / display.width,
                    top + (position.y - minY) * fit / display.height).rotatePdfPoint(-page.quarterTurns)
            }
            val bounds = PdfEditBounds(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
            PdfEditAnnotation(page.sourceIndex, PdfEditKind.INK, bounds, color = color,
                width = 2f, text = "Handwritten signature", points = points)
        }
    }
}

@Composable
internal fun PdfSignaturePad(color: Int, onPickColor: () -> Unit, onCancel: () -> Unit, onReady: (PdfHandwrittenSignature) -> Unit) {
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    val current = remember { mutableStateListOf<Offset>() }
    val ink = Color(color)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Handwritten signature", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                PdfInkColorButton(color, "Signature color", onClick = onPickColor)
                TextButton(onClick = { strokes.clear() }, enabled = strokes.isNotEmpty()) { Text("Clear") }
            }
            Canvas(Modifier.fillMaxWidth().height(135.dp).clip(RoundedCornerShape(10.dp)).background(Color.White)
                .semantics { contentDescription = "Signature pad" }.pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (strokes.size >= 40) return@awaitEachGesture
                        down.consume()
                        current.add(down.position)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.changes.count { it.pressed } > 1) break
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                change.consume()
                                val point = Offset(change.position.x.coerceIn(0f, size.width.toFloat()),
                                    change.position.y.coerceIn(0f, size.height.toFloat()))
                                if ((point - current.last()).getDistanceSquared() >= 2f && current.size < 1600) current.add(point)
                                if (!change.pressed) {
                                    if (current.size > 1) strokes.add(current.toList())
                                    break
                                }
                            }
                        } finally { current.clear() }
                    }
                }) {
                val y = size.height * .73f
                drawLine(Color(0xffc4c7ce), Offset(12.dp.toPx(), y), Offset(size.width - 12.dp.toPx(), y), 1.dp.toPx())
                fun drawLineInk(points: List<Offset>) {
                    if (points.isEmpty()) return
                    val path = Path().apply {
                        moveTo(points.first().x, points.first().y)
                        points.drop(1).forEach { lineTo(it.x, it.y) }
                    }
                    drawPath(path, ink, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                strokes.forEach(::drawLineInk)
                drawLineInk(current)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onCancel) { Text("Cancel") }
                TextButton(onClick = { onReady(PdfHandwrittenSignature(strokes.toList())) },
                    enabled = strokes.isNotEmpty()) { Text("Use signature") }
            }
        }
    }
}
