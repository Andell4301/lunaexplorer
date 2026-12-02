package com.lunaexplorer.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

private data class PdfDraggedHandle(val startsSelection: Boolean, val pagePoint: Offset, val fixed: Offset?)

/** Plain drags are left to the enclosing scroll container; only a long press or a handle claims the pointer. */
@Composable
internal fun PdfSelectablePage(
    image: ImageBitmap,
    pageNumber: Int,
    widthPoints: Int,
    heightPoints: Int,
    textSelectable: Boolean,
    selection: PdfTextSelection?,
    onSelect: (PdfTextBoundary, PdfTextBoundary, Boolean) -> Unit,
    displayScale: Float = 1f,
    modifier: Modifier = Modifier,
    findMatches: List<PdfFindMatch> = emptyList(),
    currentMatch: PdfFindMatch? = null,
    drawStartHandle: Boolean = true,
    drawEndHandle: Boolean = true,
    imageContent: (@Composable () -> Unit)? = null,
    selectionPending: Boolean = false,
    onSelectionGestureEnd: () -> Unit = {},
) {
    var drawnSize by remember(image) { mutableStateOf(IntSize.Zero) }
    var dragging by remember(image) { mutableStateOf(false) }
    var draggedHandle by remember(image) { mutableStateOf<PdfDraggedHandle?>(null) }
    LaunchedEffect(dragging, selectionPending, textSelectable) {
        if (!textSelectable || !dragging && !selectionPending) draggedHandle = null
    }
    val coordinates = PdfPageCoordinates(widthPoints, heightPoints, drawnSize)
    val currentCoordinates by rememberUpdatedState(coordinates)
    val currentSelection by rememberUpdatedState(selection)
    val currentSelect by rememberUpdatedState(onSelect)
    val currentGestureEnd by rememberUpdatedState(onSelectionGestureEnd)
    val haptic by rememberUpdatedState(LocalHapticFeedback.current)
    val currentScale by rememberUpdatedState(displayScale.coerceAtLeast(1f))
    val handleRadius = with(LocalDensity.current) { 9.dp.toPx() }
    val handleStem = with(LocalDensity.current) { 9.dp.toPx() }
    val handleTouchRadius = with(LocalDensity.current) { 24.dp.toPx() }
    val handleColor = Color(0xFF1454B1)
    val highlight = Color(0x594276DE)

    Box(modifier.onSizeChanged { drawnSize = it }.then(if (!textSelectable) Modifier else Modifier.pointerInput(image) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = true)
            val selected = currentSelection
            fun handlePosition(start: Boolean): Offset? = selected?.handleAnchor(start)?.let {
                currentCoordinates.toScreen(it) + Offset(0f, handleStem / currentScale)
            }
            val handle = nearestPdfHandle(down.position, handlePosition(true), handlePosition(false), handleTouchRadius / currentScale)
            if (selected != null && handle != null) {
                val fixed = if (handle) selected.end else selected.start
                val boundaryPoint = selected.handleDragOrigin(handle) ?: return@awaitEachGesture
                val anchor = currentCoordinates.toScreen(selected.handleAnchor(handle) ?: boundaryPoint)
                val origin = currentCoordinates.toScreen(boundaryPoint)
                down.consume()
                dragging = true
                var moved = false
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1) break
                        val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!pointer.pressed) break
                        if (pointer.position != pointer.previousPosition) {
                            val delta = pointer.position - down.position
                            val boundary = PdfTextBoundary(point = currentCoordinates.toPage(origin + delta))
                            if (!moved) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            moved = true
                            draggedHandle = PdfDraggedHandle(handle, currentCoordinates.toPage(anchor + delta), selected.handleAnchor(!handle))
                            if (handle) currentSelect(boundary, fixed, false) else currentSelect(fixed, boundary, false)
                        }
                        pointer.consume()
                    }
                } finally {
                    dragging = false
                }
            } else {
                val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                val anchor = PdfTextBoundary(point = currentCoordinates.toPage(press.position))
                draggedHandle = null
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                currentSelect(anchor, anchor, true)
                press.consume()
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.count { it.pressed } > 1) break
                    val pointer = event.changes.firstOrNull { it.id == press.id } ?: break
                    if (!pointer.pressed) break
                    if (pointer.position != pointer.previousPosition) {
                        currentSelect(anchor, PdfTextBoundary(point = currentCoordinates.toPage(pointer.position)), false)
                    }
                    pointer.consume()
                }
            }
            currentGestureEnd()
        }
    })) {
        if (imageContent != null) imageContent()
        else Image(image, "Page $pageNumber", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        Canvas(Modifier.matchParentSize()) {
            for (match in findMatches) {
                val color = if (match === currentMatch) Color(0xAAFF9400) else Color(0x77FFEA00)
                for (bounds in match.bounds) {
                    val rect = coordinates.toScreen(bounds)
                    drawRect(color, rect.topLeft, rect.size)
                }
            }
            selection?.let { selected ->
                val scale = currentScale
                val outline = 1.5.dp.toPx() / scale
                selected.bounds.forEach { bounds ->
                    val rect = coordinates.toScreen(bounds)
                    drawRect(highlight, rect.topLeft, rect.size)
                    drawRect(handleColor.copy(alpha = .6f), rect.topLeft, rect.size, style = Stroke(1.dp.toPx() / scale))
                }
                fun drawHandle(point: Offset?) {
                    if (point == null) return
                    val anchor = coordinates.toScreen(point)
                    val circle = anchor + Offset(0f, handleStem / scale)
                    drawLine(Color.White, anchor, circle, strokeWidth = 3.dp.toPx() / scale + outline, cap = StrokeCap.Round)
                    drawLine(handleColor, anchor, circle, strokeWidth = 3.dp.toPx() / scale, cap = StrokeCap.Round)
                    drawCircle(Color.White, handleRadius / scale + outline, circle)
                    drawCircle(handleColor, handleRadius / scale, circle)
                }
                val currentDrag = draggedHandle.takeIf { textSelectable }
                fun anchor(start: Boolean): Offset? = when {
                    currentDrag == null -> selected.handleAnchor(start)
                    currentDrag.startsSelection == start -> currentDrag.pagePoint
                    else -> currentDrag.fixed
                }
                if (drawStartHandle) drawHandle(anchor(true))
                if (drawEndHandle) drawHandle(anchor(false))
            }
        }
    }
}
