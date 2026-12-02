package com.lunaexplorer.app.ui

import com.lunaexplorer.app.storage.PdfBlankPageSize
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditPage
import com.lunaexplorer.app.storage.PdfEditPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfPageOperationsTest {
    @Test fun `page ranges use displayed numbers and remove repeated pages`() {
        assertEquals(setOf(0, 1, 2, 5, 6, 7), parsePdfPageRange("1–3, 3, 6 - 8", 8))
        assertNull(parsePdfPageRange("1, 5-3", 8))
        assertNull(parsePdfPageRange("0, 4", 8))
        assertNull(parsePdfPageRange("2, 9", 8))
        assertNull(parsePdfPageRange("2,", 8))
    }

    @Test fun `drop moves the selected block in display order without moving other pages`() {
        val pages = listOf(PdfEditPage(2), PdfEditPage(0, 1), PdfEditPage(-1, blank = PdfBlankPageSize(400f, 600f)), PdfEditPage(1))
        assertEquals(listOf(pages[0], pages[2], pages[1], pages[3]), movePdfPageBlock(pages, setOf(0, 1), 3))
        assertEquals(listOf(pages[1], pages[3], pages[0], pages[2]), movePdfPageBlock(pages, setOf(0, 1), 0))
    }

    @Test fun `inserting a page does not revive annotations from a removed blank page`() {
        val original = PdfEditPage(0)
        val removedMark = PdfEditAnnotation(-1, PdfEditKind.NOTE, PdfEditBounds(.2f, .2f, .25f, .25f), text = "Removed")
        val plan = PdfEditPlan(listOf(original), annotations = listOf(removedMark))
        val blank = PdfBlankPageSize(400f, 600f)
        assertEquals(listOf(PdfEditPage(-2, blank = blank), original), plan.withBlankPdfPage(0, blank))
    }
}
