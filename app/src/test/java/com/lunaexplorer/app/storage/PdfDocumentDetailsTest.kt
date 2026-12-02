package com.lunaexplorer.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PdfDocumentDetailsTest {
    @Test fun `moving a bookmark carries its nested branch and removing it removes only that branch`() {
        val first = PdfDocumentBookmark(1, "First", 0)
        val child = PdfDocumentBookmark(4, "Child", 1, parent = first.id)
        val second = PdfDocumentBookmark(7, "Second", 1)
        val bookmarks = listOf(first, child, second)

        val moved = bookmarks.moveBookmark(first.id, 1)

        assertEquals(listOf(second, first, child), moved.bookmarkRows().map(PdfBookmarkRow::bookmark))
        assertEquals(listOf(0, 0, 1), moved.bookmarkRows().map(PdfBookmarkRow::depth))
        assertEquals(listOf(second), moved.removeBookmark(first.id))
    }

    @Test fun `cycles and orphan branches cannot be written as a bookmark tree`() {
        val first = PdfDocumentBookmark(1, "First", 0, parent = 2)
        val second = PdfDocumentBookmark(2, "Second", 0, parent = 1)

        assertThrows(IllegalArgumentException::class.java) { listOf(first, second).bookmarkRows() }
        assertThrows(IllegalArgumentException::class.java) { listOf(first).bookmarkRows() }
    }
}
