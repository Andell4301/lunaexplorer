package com.lunaexplorer.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal data class ReadingBoundary(val page: Int, val point: Offset)
internal data class ReadingRange(val start: ReadingBoundary, val end: ReadingBoundary, val word: Boolean = false) {
    val first get() = if (start.page <= end.page) start else end
    val last get() = if (start.page <= end.page) end else start

    fun points(page: Int, size: IntSize): Pair<Offset, Offset> {
        val from = if (page == first.page) first.point else Offset(-1f, -1f)
        val to = if (page == last.page) last.point else Offset(size.width + 1f, size.height + 1f)
        return from to to
    }
}

internal fun Modifier.readingSelection(
    viewport: PdfViewportState,
    selection: () -> ReadingRange?, highlights: (Int) -> PdfTextSelection?,
    onChange: (ReadingRange) -> Unit,
): Modifier = pointerInput(viewport) {
    val edge = 40.dp.toPx()
    val stem = 9.dp.toPx()
    val handleRadius = 24.dp.toPx()
    fun at(position: Offset): ReadingBoundary? {
        val page = viewport.visiblePages().minByOrNull { index ->
            val bounds = viewport.bounds(index)
            maxOf(0f, bounds.top - position.y, position.y - bounds.bottom)
        } ?: return null
        val box = viewport.bounds(page)
        val pageSize = viewport.sourceSize(page)
        if (box.width <= 0 || box.height <= 0) return null
        return ReadingBoundary(page, Offset(
            ((position.x - box.left) * pageSize.width / box.width).coerceIn(0f, pageSize.width.toFloat()),
            ((position.y - box.top) * pageSize.height / box.height).coerceIn(0f, pageSize.height.toFloat()),
        ))
    }
    fun handleCenter(boundary: ReadingBoundary, first: Boolean): Offset? {
        val anchor = highlights(boundary.page)?.handleAnchor(first) ?: return null
        val box = viewport.bounds(boundary.page)
        val pageSize = viewport.sourceSize(boundary.page)
        return Offset(box.left + anchor.x * box.width / pageSize.width,
            box.top + anchor.y * box.height / pageSize.height + stem)
    }
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Initial)
        val range = selection()
        val handle = if (range == null) null else nearestPdfHandle(down.position, handleCenter(range.first, true),
            handleCenter(range.last, false), handleRadius)
        val anchor: ReadingBoundary
        var offset = Offset.Zero
        if (handle != null && range != null) {
            down.consume()
            val moving = if (handle) range.first else range.last
            anchor = if (handle) range.last else range.first
            val box = viewport.bounds(moving.page)
            val pageSize = viewport.sourceSize(moving.page)
            offset = Offset(box.left + moving.point.x * box.width / pageSize.width,
                box.top + moving.point.y * box.height / pageSize.height) - down.position
        } else {
            val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            anchor = at(press.position) ?: return@awaitEachGesture
            onChange(ReadingRange(anchor, anchor, word = true))
            press.consume()
        }
        var lastFinger = down.position
        var dragging = handle != null
        while (true) {
            val edgeDelta = when {
                !dragging -> 0f
                lastFinger.y < edge -> ((edge - lastFinger.y) * .4f).coerceAtMost(edge)
                lastFinger.y > size.height - edge -> -((lastFinger.y - size.height + edge) * .4f).coerceAtMost(edge)
                else -> 0f
            }
            val event = if (edgeDelta == 0f) awaitPointerEvent(PointerEventPass.Initial)
                else withTimeoutOrNull(24L) { awaitPointerEvent(PointerEventPass.Initial) }
            if (event == null) {
                if (viewport.panBy(Offset(0f, edgeDelta), true) == Offset.Zero) {
                    // At the document edge, wait for the finger before trying to scroll again.
                    val next = awaitPointerEvent(PointerEventPass.Initial)
                    val pointer = next.changes.firstOrNull { it.id == down.id && it.pressed } ?: break
                    lastFinger = pointer.position
                    pointer.consume()
                }
            } else {
                if (event.changes.count { it.pressed } > 1) break
                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!pointer.pressed) { pointer.consume(); break }
                if (pointer.position != lastFinger) dragging = true
                lastFinger = pointer.position
                pointer.consume()
            }
            if (dragging) at(lastFinger + offset)?.let { moving ->
                onChange(if (handle == true) ReadingRange(moving, anchor) else ReadingRange(anchor, moving))
            }
        }
    }
}
