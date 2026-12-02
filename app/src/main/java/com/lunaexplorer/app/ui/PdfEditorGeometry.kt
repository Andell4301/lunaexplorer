package com.lunaexplorer.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPageInfo
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfEditPoint

internal fun PdfEditPoint.rotatePdfPoint(turns: Int): PdfEditPoint = when (Math.floorMod(turns, 4)) {
    1 -> PdfEditPoint(1f - y, x)
    2 -> PdfEditPoint(1f - x, 1f - y)
    3 -> PdfEditPoint(y, 1f - x)
    else -> this
}

internal fun PdfEditBounds.rotatePdfBounds(turns: Int): PdfEditBounds =
    pdfEditBounds(PdfEditPoint(left, top).rotatePdfPoint(turns), PdfEditPoint(right, bottom).rotatePdfPoint(turns))

internal fun pdfEditBounds(start: PdfEditPoint, end: PdfEditPoint): PdfEditBounds =
    PdfEditBounds(minOf(start.x, end.x), minOf(start.y, end.y), maxOf(start.x, end.x), maxOf(start.y, end.y))

internal fun PdfEditPoint.toPdfCanvas(width: Float, height: Float): Offset = Offset(x * width, y * height)

internal fun PdfEditBounds.toPdfCanvas(width: Float, height: Float): Rect =
    Rect(left * width, top * height, right * width, bottom * height)

internal fun PdfEditBounds.withMinimumSize(width: Float, height: Float): PdfEditBounds {
    val x = left.coerceAtMost(1f - width)
    val y = top.coerceAtMost(1f - height)
    return PdfEditBounds(x, y, maxOf(right, x + width), maxOf(bottom, y + height))
}

internal fun tightPdfTextBounds(bounds: PdfEditBounds, pageWidth: Float, pageHeight: Float, textWidth: Float,
    textHeight: Float): PdfEditBounds {
    val width = ((textWidth + 4f) / pageWidth).coerceIn(.001f, 1f)
    val height = ((textHeight + 4f) / pageHeight).coerceIn(.001f, 1f)
    val left = bounds.left.coerceIn(0f, 1f - width)
    val top = bounds.top.coerceIn(0f, 1f - height)
    return PdfEditBounds(left, top, left + width, top + height)
}

internal fun PdfEditAnnotation.fitPdfTextBox(page: PdfEditPageInfo, measurer: TextMeasurer, editing: Boolean): PdfEditAnnotation {
    if (text.isBlank()) return this
    val normalWidth = if (editing) page.width * .42f else 0f
    val wrapWidth = maxOf((bounds.right - bounds.left) * page.width, normalWidth, width * 2f).coerceIn(1f, 32_000f)
    val layout = measurer.measure(text, TextStyle(fontFamily = FontFamily.SansSerif, fontSize = width.sp,
        lineHeight = (width * 1.2f).sp), density = Density(1f),
        constraints = Constraints(maxWidth = (wrapWidth - 4f).toInt().coerceAtLeast(1)))
    val textWidth = (0 until layout.lineCount).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
    return copy(bounds = tightPdfTextBounds(bounds, page.width, page.height, textWidth, layout.size.height.toFloat()))
}

internal fun PdfEditAnnotation.moveOnPdf(dx: Float, dy: Float): PdfEditAnnotation {
    val x = dx.coerceIn(-bounds.left, 1f - bounds.right)
    val y = dy.coerceIn(-bounds.top, 1f - bounds.bottom)
    if (x == 0f && y == 0f) return this
    fun shift(region: PdfEditBounds) = PdfEditBounds(
        (region.left + x).coerceIn(0f, 1f), (region.top + y).coerceIn(0f, 1f),
        (region.right + x).coerceIn(0f, 1f), (region.bottom + y).coerceIn(0f, 1f),
    )
    return copy(bounds = shift(bounds), points = points.map { point ->
        PdfEditPoint((point.x + x).coerceIn(0f, 1f), (point.y + y).coerceIn(0f, 1f))
    }, quads = quads.map(::shift))
}

internal class PdfEditHistory(pageCount: Int) {
    val original = PdfEditPlan(List(pageCount) { PdfEditPage(it) })
    private var states by mutableStateOf(listOf(original))
    private var cursor by mutableIntStateOf(0)
    val current: PdfEditPlan get() = states[cursor]
    val canUndo: Boolean get() = cursor > 0
    val canRedo: Boolean get() = cursor < states.lastIndex

    fun commit(next: PdfEditPlan) {
        if (next == current) return
        states = (states.take(cursor + 1) + next).takeLast(36)
        cursor = states.lastIndex
    }

    fun undo() { if (canUndo) cursor-- }
    fun redo() { if (canRedo) cursor++ }
}

internal fun movePdfPages(pages: List<PdfEditPage>, selected: Set<Int>, step: Int): List<PdfEditPage> {
    require(step == -1 || step == 1)
    val order = pages.toMutableList()
    val selection = selected.toMutableSet()
    val indices = if (step < 0) selected.sorted() else selected.sortedDescending()
    for (index in indices) {
        val target = index + step
        if (target in order.indices && target !in selection) {
            val page = order[index]
            order[index] = order[target]
            order[target] = page
            selection.remove(index)
            selection.add(target)
        }
    }
    return order
}
