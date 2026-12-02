package com.lunaexplorer.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditField
import com.lunaexplorer.app.storage.PdfEditFieldKind
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfEditorStateTest {
    @Test fun `tapping a small checkbox inside a field selects the checkbox`() {
        val text = PdfEditField(PdfEditItemKey(0, 0), PdfEditFieldKind.TEXT, PdfEditBounds(.1f, .1f, .8f, .3f),
            "Name", "", emptyList(), false)
        val checkbox = text.copy(key = PdfEditItemKey(0, 1), kind = PdfEditFieldKind.CHECKBOX, bounds = PdfEditBounds(.2f, .2f, .24f, .24f))

        assertEquals(checkbox, pdfFieldAt(listOf(text, checkbox), PdfEditPoint(.21f, .21f), .02f, .02f))
        assertEquals(text, pdfFieldAt(listOf(text, checkbox), PdfEditPoint(.19f, .21f), .02f, .02f))
        assertEquals(checkbox, pdfFieldAt(listOf(checkbox), PdfEditPoint(.19f, .21f), .02f, .02f))
        assertNull(pdfFieldAt(listOf(text, checkbox), PdfEditPoint(.6f, .7f), .02f, .02f))
    }

    @Test fun `copying marks offsets the set together and assigns a distinct group`() {
        val group = "original"
        val first = PdfEditAnnotation(0, PdfEditKind.RECTANGLE, PdfEditBounds(.375f, .375f, .5f, .5f), groupId = group)
        val second = first.copy(bounds = PdfEditBounds(.5f, .5f, .625f, .625f))
        val copies = copyPdfMarks(listOf(first, second), .125f, .125f, "copy")

        assertEquals(listOf(second.bounds, PdfEditBounds(.625f, .625f, .75f, .75f)), copies.map { it.bounds })
        assertEquals(listOf("copy", "copy"), copies.map { it.groupId })
    }

    @Test fun `PDF annotation hex input accepts precise and shorthand colors`() {
        assertEquals(0xffa9b812.toInt(), parsePdfAnnotationHex("#a9B812"))
        assertEquals(0xffaa33ff.toInt(), parsePdfAnnotationHex("a3f"))
        assertNull(parsePdfAnnotationHex("#126x"))
        assertNull(parsePdfAnnotationHex("#-45123"))
    }

    @Test fun `placing a signature uses the chosen color for every stroke`() {
        val signature = PdfHandwrittenSignature(listOf(
            listOf(Offset(10f, 12f), Offset(20f, 34f)),
            listOf(Offset(22f, 16f), Offset(34f, 24f)),
        ))
        val color = 0xff781fa6.toInt()

        val marks = signature.place(PdfEditPage(0), PdfEditPoint(.25f, .5f), IntSize(400, 600), color)

        assertEquals(listOf(color, color), marks.map { it.color })
    }

    @Test fun `marks on a rotated preview map back to the original PDF page`() {
        val displayed = PdfEditPoint(.25f, .75f)
        assertEquals(PdfEditPoint(.75f, .75f), displayed.rotatePdfPoint(-1))
        val region = PdfEditBounds(.125f, .25f, .625f, .75f)
        assertEquals(PdfEditBounds(.25f, .375f, .75f, .875f), region.rotatePdfBounds(-1))
        assertEquals(region, region.rotatePdfBounds(1).rotatePdfBounds(-1))
    }

    @Test fun `moving selected pages preserves their relative order at the list edges`() {
        val pages = List(6) { PdfEditPage(it, it % 4) }
        assertEquals(listOf(pages[0], pages[1], pages[3], pages[4], pages[2], pages[5]),
            movePdfPages(pages, setOf(0, 3, 4), -1))
        assertEquals(listOf(pages[0], pages[3], pages[1], pages[2], pages[4], pages[5]),
            movePdfPages(pages, setOf(1, 2, 5), 1))
    }

    @Test fun `moving markup clamps the whole selection to the page and preserves its line gaps`() {
        val first = PdfEditBounds(.125f, .25f, .5f, .375f)
        val second = PdfEditBounds(.125f, .5f, .375f, .625f)
        val mark = PdfEditAnnotation(0, PdfEditKind.REDACTION, PdfEditBounds(.125f, .25f, .5f, .625f),
            quads = listOf(first, second))

        val moved = mark.moveOnPdf(.75f, -.125f)

        assertEquals(PdfEditBounds(.625f, .125f, 1f, .5f), moved.bounds)
        assertEquals(listOf(PdfEditBounds(.625f, .125f, 1f, .25f), PdfEditBounds(.625f, .375f, .875f, .5f)), moved.quads)
    }

    @Test fun `moving ink moves every point in one undoable edit`() {
        val points = listOf(PdfEditPoint(.25f, .25f), PdfEditPoint(.375f, .5f))
        val mark = PdfEditAnnotation(0, PdfEditKind.INK, PdfEditBounds(.25f, .25f, .375f, .5f), points = points)
        val history = PdfEditHistory(1)
        val placed = history.current.copy(annotations = listOf(mark))
        history.commit(placed)

        val moved = mark.moveOnPdf(.125f, .25f)
        history.commit(placed.copy(annotations = listOf(moved)))
        assertEquals(listOf(PdfEditPoint(.375f, .5f), PdfEditPoint(.5f, .75f)), history.current.annotations.single().points)
        history.undo()
        assertEquals(placed, history.current)
        history.redo()
        assertEquals(moved, history.current.annotations.single())
    }

    @Test fun `dragging one mark moves its whole group by the same bounded distance`() {
        val left = PdfEditAnnotation(0, PdfEditKind.RECTANGLE, PdfEditBounds(.125f, .25f, .25f, .375f), groupId = "group")
        val right = left.copy(bounds = PdfEditBounds(.625f, .25f, .875f, .375f))
        val plan = PdfEditHistory(1).original.copy(annotations = listOf(left, right))
        val targets = pdfMarksOnPage(plan, 0, emptyList())
        val selected = pdfMarkGroup(targets, PdfMarkRef.Added(0))
        val delta = pdfMarkDelta(targets, selected, PdfEditPoint(.5f, -.125f))
        val moved = plan.movePdfMarks(selected, delta).annotations

        assertEquals(PdfEditBounds(.25f, .125f, .375f, .25f), moved[0].bounds)
        assertEquals(PdfEditBounds(.75f, .125f, 1f, .25f), moved[1].bounds)
        assertEquals(PdfEditPoint(0f, 0f), pdfMarkDelta(targets.map { it.copy(locked = true) }, selected, delta))
    }

    @Test fun `text box fitting trims unused area and keeps the placement when there is room`() {
        val bounds = PdfEditBounds(.25f, .5f, .75f, .875f)
        val fitted = tightPdfTextBounds(bounds, 400f, 600f, 44f, 16f)

        assertEquals(bounds.left, fitted.left)
        assertEquals(bounds.top, fitted.top)
        assertTrue(fitted.right in .36f.. .38f)
        assertTrue(fitted.bottom in .52f.. .54f)
    }

    @Test fun `a new edit after undo replaces the redo branch`() {
        val history = PdfEditHistory(3)
        val original = history.current
        val reordered = original.copy(pages = original.pages.reversed())
        val removed = reordered.copy(pages = reordered.pages.dropLast(1))
        history.commit(reordered)
        history.commit(removed)
        history.undo()
        assertEquals(reordered, history.current)
        val rotated = reordered.copy(pages = reordered.pages.map { it.copy(quarterTurns = 1) })
        history.commit(rotated)
        assertEquals(rotated, history.current)
        assertFalse(history.canRedo)
    }
}
